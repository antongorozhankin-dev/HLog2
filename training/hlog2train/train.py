"""CTC training loop for the callsign recogniser.

The loop is intentionally small: full clips with variable-length padding (or
fixed crops when configured), one CTC loss, AdamW with a warmup + cosine
schedule, and validation by greedy decoding.  Everything needed to reproduce a
run is written next to the checkpoints:

* ``config.json`` — resolved training configuration;
* ``tokens.txt``  — output token order (blank first);
* ``history.jsonl`` — one line per epoch with loss and metrics;
* ``last.pt`` / ``best.pt`` — checkpoints (best one is chosen by validation CER);
* ``predictions.jsonl`` — validation hypotheses of the best checkpoint.
"""

from __future__ import annotations

import json
import math
import random
import time
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import torch
from torch import nn

from .config import (
    TrainConfig,
    config_to_dict,
    save_json,
    train_config_from_dict,
)
from .ctc import (
    character_error_rate,
    exact_match_rate,
    greedy_decode,
    ids_to_text,
)
from .data import (
    ClipDataset,
    hold_out_validation,
    load_split,
    make_loader,
    read_jsonl,
)
from .features import LogMelSpectrogram, normalize_features, spec_augment
from .model import ConformerCTC, subsampled_lengths
from .tokens import load_tokens, token_map


def seed_everything(seed: int) -> None:
    random.seed(seed)
    np.random.seed(seed % (2**32))
    torch.manual_seed(seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(seed)


def pick_device(name: str) -> torch.device:
    if name and name != "auto":
        return torch.device(name)
    if torch.cuda.is_available():
        return torch.device("cuda")
    if getattr(torch.backends, "mps", None) and torch.backends.mps.is_available():
        return torch.device("mps")
    return torch.device("cpu")


def lr_scale(step: int, total: int, warmup: int) -> float:
    """Linear warmup followed by cosine decay to 10% of the base rate."""
    if warmup > 0 and step < warmup:
        return (step + 1) / warmup
    progress = (step - warmup) / max(1, total - warmup)
    progress = min(1.0, max(0.0, progress))
    return 0.1 + 0.45 * (1.0 + math.cos(math.pi * progress))


def build_tokens(dataset: Path) -> list[str]:
    candidates = [dataset / "splits" / "tokens.txt", dataset / "tokens.txt"]
    for candidate in candidates:
        if candidate.exists():
            tokens = load_tokens(candidate)
            token_map(tokens)  # raises when a required token is missing
            return tokens
    tokens = load_tokens(candidates[0])
    token_map(tokens)
    return tokens


def build_model(config: TrainConfig, tokens: list[str]) -> ConformerCTC:
    return ConformerCTC(config.model, num_tokens=len(tokens))


@dataclass
class Evaluation:
    cer: float
    exact: float
    references: list[list[int]]
    hypotheses: list[list[int]]
    rows: list[dict]

    def to_json(self) -> dict:
        return {"cer": self.cer, "exact": self.exact, "clips": len(self.references)}


class Trainer:
    def __init__(self, config: TrainConfig) -> None:
        self.config = config
        self.dataset = Path(config.dataset).expanduser().resolve()
        self.out = Path(config.out).expanduser().resolve()
        self.device = pick_device(config.device)

        self.tokens = build_tokens(self.dataset)
        self.token_to_id = token_map(self.tokens)

        train_split = load_split(
            self.dataset,
            "train",
            self.token_to_id,
            config.feature.sample_rate,
            include_noise=config.include_noise,
        )
        val_split = load_split(
            self.dataset, "val", self.token_to_id, config.feature.sample_rate
        )
        held_out = not val_split.clips
        if held_out:
            train_clips, val_clips = hold_out_validation(
                list(train_split.clips), config.val_fraction
            )
        else:
            train_clips = list(train_split.clips)
            val_clips = list(val_split.clips)
        self.data_report = {
            "train": _split_json(train_split, train_clips),
            "val": _split_json(val_split, val_clips),
        }
        if held_out:
            self.data_report["val"]["held_out_from_train"] = True
        if not train_clips:
            raise ValueError(
                "в сплите train нет размеченных клипов: сначала выполните export "
                "инструментов датасета (см. README, раздел про обучение)"
            )
        if not val_clips:
            raise ValueError(
                "нет клипов для валидации: отметьте больше клипов или задайте "
                "--val-fraction больше нуля"
            )

        from .augment import WaveAugment

        self.train_loader = make_loader(
            ClipDataset(
                train_clips,
                self.token_to_id,
                sample_rate=config.feature.sample_rate,
                clip_seconds=config.clip_seconds,
                training=True,
                augmenter=WaveAugment(config.augment, config.feature.sample_rate),
                seed=config.seed,
            ),
            batch_size=config.batch_size,
            shuffle=True,
            workers=config.workers,
            seed=config.seed,
        )
        self.train_dataset = self.train_loader.dataset
        self.val_loader = make_loader(
            ClipDataset(
                val_clips,
                self.token_to_id,
                sample_rate=config.feature.sample_rate,
                clip_seconds=config.clip_seconds,
                training=False,
                seed=config.seed,
            ),
            batch_size=max(1, config.batch_size // 2),
            shuffle=False,
            workers=0,
            seed=config.seed,
        )

        self.model = build_model(config, self.tokens).to(self.device)
        self.features = LogMelSpectrogram(config.feature).to(self.device)
        self.loss_fn = nn.CTCLoss(blank=0, zero_infinity=True)
        self.loss_fn_none = nn.CTCLoss(
            blank=0, zero_infinity=True, reduction="none"
        )
        self.optimizer = torch.optim.AdamW(
            self.model.parameters(),
            lr=config.lr,
            weight_decay=config.weight_decay,
        )
        self.total_steps = max(1, config.epochs * len(self.train_loader))
        self.warmup_steps = min(config.warmup_steps, self.total_steps // 10)

    # -- features ---------------------------------------------------------

    def batch_features(
        self,
        waveform: torch.Tensor,
        training: bool,
        waveform_lengths: torch.Tensor | None = None,
    ) -> tuple[torch.Tensor, torch.Tensor | None]:
        waveform = waveform.to(self.device)
        features = self.features(waveform)
        feature_lengths: torch.Tensor | None = None
        if waveform_lengths is not None:
            feature_lengths = 1 + waveform_lengths.to(self.device) // self.config.feature.hop_length
            feature_lengths = feature_lengths.clamp(max=features.size(1))
            features = normalize_features(features, feature_lengths)
        else:
            features = normalize_features(features)
        if training and self.config.specaugment.enabled:
            features = spec_augment(features, self.config.specaugment)
        return features, feature_lengths

    # -- evaluation -------------------------------------------------------

    @torch.no_grad()
    def evaluate(self, loader, limit_batches: int = 0) -> Evaluation:
        self.model.eval()
        references: list[list[int]] = []
        hypotheses: list[list[int]] = []
        rows: list[dict] = []
        for index, batch in enumerate(loader):
            if limit_batches and index >= limit_batches:
                break
            features, feature_lengths = self.batch_features(
                batch["waveform"], training=False, waveform_lengths=batch.get("waveform_lengths")
            )
            log_probs = self.model(features, lengths=feature_lengths)
            out_lengths = None
            if feature_lengths is not None:
                out_lengths = subsampled_lengths(
                    feature_lengths, self.config.model.subsampling
                ).cpu().tolist()
            paths = log_probs.argmax(dim=-1).cpu().tolist()
            for position, token_list in enumerate(batch["token_lists"]):
                reference = [
                    self.token_to_id[token] for token in token_list
                ]
                path = paths[position]
                if out_lengths is not None:
                    path = path[: min(len(path), int(out_lengths[position]))]
                hypothesis = greedy_decode(path)
                references.append(reference)
                hypotheses.append(hypothesis)
                rows.append(
                    {
                        "reference": ids_to_text(reference, self.tokens),
                        "hypothesis": ids_to_text(hypothesis, self.tokens),
                        "tokens": token_list,
                    }
                )
        return Evaluation(
            cer=character_error_rate(references, hypotheses),
            exact=exact_match_rate(references, hypotheses),
            references=references,
            hypotheses=hypotheses,
            rows=rows,
        )

    # -- training ---------------------------------------------------------

    def save_checkpoint(self, path: Path, epoch: int, best_cer: float, metrics: dict) -> None:
        payload = {
            "format": 1,
            "config": config_to_dict(self.config),
            "tokens": self.tokens,
            "model": self.model.state_dict(),
            "optimizer": self.optimizer.state_dict(),
            "epoch": epoch,
            "best_cer": best_cer,
            "metrics": metrics,
            "data": self.data_report,
        }
        path.parent.mkdir(parents=True, exist_ok=True)
        torch.save(payload, path)

    def resume(self, checkpoint: Path) -> tuple[int, float]:
        payload = torch.load(checkpoint, map_location=self.device, weights_only=False)
        self.model.load_state_dict(payload["model"])
        if "optimizer" in payload:
            self.optimizer.load_state_dict(payload["optimizer"])
        return int(payload.get("epoch", -1)) + 1, float(payload.get("best_cer", 1e9))

    def load_weights(self, checkpoint: Path) -> None:
        """Loads only model weights for fine-tuning on a new dataset/lr."""
        payload = torch.load(checkpoint, map_location=self.device, weights_only=False)
        tokens = payload.get("tokens")
        if tokens and [str(token) for token in tokens] != list(self.tokens):
            raise ValueError(
                f"{checkpoint}: словарь модели не совпадает с токенами датасета"
            )
        self.model.load_state_dict(payload["model"])

    def run(
        self,
        resume_from: Path | None = None,
        init_from: Path | None = None,
    ) -> dict:
        if resume_from is not None and init_from is not None:
            raise ValueError("нельзя одновременно --resume и --init-from")
        config = self.config
        self.out.mkdir(parents=True, exist_ok=True)
        history_path = self.out / "history.jsonl"
        if init_from is not None:
            if not init_from.exists():
                raise FileNotFoundError(f"нет чекпойнта {init_from}")
            if history_path.exists():
                raise ValueError(
                    f"в {self.out} уже есть history.jsonl: для дообучения "
                    "укажите новую папку --out (или продолжайте через --resume)"
                )
        save_json(self.out / "config.json", config_to_dict(config))
        (self.out / "tokens.txt").write_text(
            "\n".join(self.tokens) + "\n", encoding="utf-8"
        )
        save_json(self.out / "data.json", self.data_report)

        start_epoch = 0
        best_cer = 1e9
        if init_from is not None:
            self.load_weights(init_from)
            print(f"дообучаю с весов {init_from}")
        elif resume_from is not None:
            if not resume_from.exists():
                raise FileNotFoundError(f"нет чекпойнта {resume_from}")
            start_epoch, best_cer = self.resume(resume_from)
            print(f"продолжаю с эпохи {start_epoch}, лучший CER {best_cer:.2f}%")

        started = time.time()
        step = start_epoch * len(self.train_loader)
        epochs_without_improvement = 0
        last_epoch = start_epoch

        for epoch in range(start_epoch, config.epochs):
            self.train_dataset.set_epoch(epoch)
            self.model.train()
            running = 0.0
            batches = 0
            for batch_index, batch in enumerate(self.train_loader):
                if config.limit_batches and batch_index >= config.limit_batches:
                    break
                scale = lr_scale(step, self.total_steps, self.warmup_steps)
                for group in self.optimizer.param_groups:
                    group["lr"] = config.lr * scale

                features, feature_lengths = self.batch_features(
                    batch["waveform"], training=True, waveform_lengths=batch.get("waveform_lengths")
                )
                log_probs = self.model(features, lengths=feature_lengths)
                targets = batch["targets"].to(self.device)
                target_lengths = batch["target_lengths"].to(self.device)
                if feature_lengths is not None:
                    input_lengths = subsampled_lengths(
                        feature_lengths, self.config.model.subsampling
                    ).clamp(max=log_probs.size(1))
                else:
                    input_lengths = torch.full(
                        (log_probs.size(0),),
                        log_probs.size(1),
                        dtype=torch.long,
                        device=self.device,
                    )
                if (target_lengths == 0).any():
                    raw_loss = self.loss_fn_none(
                        log_probs.transpose(0, 1),
                        targets,
                        input_lengths,
                        target_lengths,
                    )
                    per_clip = raw_loss / target_lengths.clamp(min=1).to(raw_loss.dtype)
                    noise_mask = target_lengths == 0
                    if bool(noise_mask.any()):
                        frame_loss = raw_loss[noise_mask] / input_lengths[
                            noise_mask
                        ].to(raw_loss.dtype).clamp(min=1)
                        per_clip = per_clip.clone()
                        per_clip[noise_mask] = (
                            frame_loss * self.config.noise_loss_weight
                        )
                    loss = per_clip.mean()
                else:
                    loss = self.loss_fn(
                        log_probs.transpose(0, 1), targets, input_lengths, target_lengths
                    )
                if not torch.isfinite(loss):
                    print(f"! эпоха {epoch + 1}: loss={loss.item()}, пропускаю батч")
                    self.optimizer.zero_grad(set_to_none=True)
                    continue

                self.optimizer.zero_grad(set_to_none=True)
                loss.backward()
                nn.utils.clip_grad_norm_(self.model.parameters(), config.grad_clip)
                self.optimizer.step()

                running += float(loss.item())
                batches += 1
                step += 1

            if batches == 0:
                raise RuntimeError("ни одного батча не обработано: проверьте --limit-batches")

            evaluation = self.evaluate(self.val_loader, config.max_val_batches)
            train_loss = running / batches
            entry = {
                "epoch": epoch + 1,
                "step": step,
                "lr": config.lr * lr_scale(step, self.total_steps, self.warmup_steps),
                "train_loss": train_loss,
                "val_cer": evaluation.cer,
                "val_exact": evaluation.exact,
                "elapsed_s": round(time.time() - started, 1),
            }
            with history_path.open("a", encoding="utf-8") as handle:
                handle.write(json.dumps(entry, ensure_ascii=False) + "\n")

            improved = evaluation.cer < best_cer
            if improved:
                best_cer = evaluation.cer
                epochs_without_improvement = 0
                self.save_checkpoint(
                    self.out / "best.pt", epoch, best_cer, evaluation.to_json()
                )
                with (self.out / "predictions.jsonl").open("w", encoding="utf-8") as handle:
                    for row in evaluation.rows:
                        handle.write(json.dumps(row, ensure_ascii=False) + "\n")
            else:
                epochs_without_improvement += 1
            self.save_checkpoint(
                self.out / "last.pt", epoch, best_cer, evaluation.to_json()
            )

            print(
                f"эпоха {epoch + 1}/{config.epochs} "
                f"loss={train_loss:.4f} "
                f"val CER={evaluation.cer:.2f}% "
                f"val exact={evaluation.exact:.1f}% "
                f"lr={entry['lr']:.2e} "
                f"({entry['elapsed_s']} с)"
            )

            last_epoch = epoch + 1
            if config.patience and epochs_without_improvement >= config.patience:
                print(f"ранняя остановка: {config.patience} эпох без улучшения")
                break

        return {
            "best_cer": best_cer,
            "epochs": last_epoch,
            "out": str(self.out),
            "device": str(self.device),
        }


def _split_json(split, clips=None) -> dict:
    selected = list(split.clips) if clips is None else list(clips)
    return {
        "clips": len(selected),
        "seconds": round(sum(clip.duration_ms for clip in selected) / 1000.0, 1),
        "skipped_noise": split.noise,
        "skipped_missing": split.missing,
        "skipped_unknown_tokens": split.unknown_tokens,
    }


def train(
    config: TrainConfig,
    resume_from: Path | None = None,
    init_from: Path | None = None,
) -> dict:
    seed_everything(config.seed)
    trainer = Trainer(config)
    print(
        f"устройство: {trainer.device}; "
        f"клипов train/val: {len(trainer.train_dataset)}/"
        f"{len(trainer.val_loader.dataset)}; "
        f"параметров: {trainer.model.parameter_count() / 1e6:.2f} M"
    )
    return trainer.run(resume_from, init_from)


def config_from_run(run_dir: Path) -> TrainConfig:
    return train_config_from_dict(
        json.loads((run_dir / "config.json").read_text(encoding="utf-8"))
    )


def load_history(run_dir: Path) -> list[dict]:
    return read_jsonl(run_dir / "history.jsonl")
