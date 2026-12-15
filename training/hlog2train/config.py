"""Configuration objects saved into every checkpoint."""

from __future__ import annotations

import json
from dataclasses import asdict, dataclass, field, fields
from pathlib import Path

#: Repository root (``training/hlog2train/config.py`` -> project root).
REPO_ROOT = Path(__file__).resolve().parents[2]


@dataclass
class FeatureConfig:
    sample_rate: int = 16000
    n_fft: int = 400
    hop_length: int = 160
    win_length: int = 400
    n_mels: int = 80
    #: SSB audio is low-passed around 3 kHz (the app's mic chain also cuts at
    #: 300–2700 Hz).  Bins above ~3 kHz contain only numerical noise; after
    #: per-utterance normalisation they would become full-scale random input.
    fmin: float = 300.0
    fmax: float = 3000.0

    @property
    def frames_per_second(self) -> float:
        return self.sample_rate / self.hop_length


@dataclass
class ModelConfig:
    n_mels: int = 80
    d_model: int = 144
    num_layers: int = 4
    num_heads: int = 4
    ff_mult: int = 4
    conv_kernel: int = 15
    dropout: float = 0.1
    max_positions: int = 2048
    #: Time reduction of the convolutional front-end: 4 (25 Hz frames) or
    #: 8 (12.5 Hz frames, ~4x less attention work on long clips).
    subsampling: int = 4


@dataclass
class AugmentConfig:
    p_speed: float = 0.30
    speed_min: float = 0.95
    speed_max: float = 1.05
    p_gain: float = 0.50
    gain_db: float = 6.0
    p_noise: float = 0.50
    noise_snr_min: float = 8.0
    noise_snr_max: float = 30.0
    p_qsb: float = 0.30
    qsb_depth_min: float = 0.2
    qsb_depth_max: float = 0.8
    p_crackle: float = 0.20
    crackle_rate: float = 2.0
    p_clip: float = 0.20
    clip_threshold_min: float = 0.2
    clip_threshold_max: float = 0.7
    #: Random spectral tilt in dB per octave around 1 kHz, mimicking the very
    #: different receiver/recording frequency responses of real recordings.
    p_eq: float = 0.0
    tilt_db_per_octave: float = 6.0


@dataclass
class SpecAugmentConfig:
    enabled: bool = True
    time_masks: int = 2
    time_width: int = 20
    freq_masks: int = 2
    freq_width: int = 8


@dataclass
class TrainConfig:
    dataset: str = str(REPO_ROOT / "dataset")
    out: str = str(REPO_ROOT / "runs" / "exp1")
    epochs: int = 60
    batch_size: int = 16
    lr: float = 3e-4
    weight_decay: float = 0.01
    grad_clip: float = 5.0
    #: 0 trains on the whole VAD clip (variable-length batches).  The exported
    #: clips are up to ~20 s and may contain several callsigns, so fixed crops
    #: would cut targets away; positive values keep the old crop behaviour.
    clip_seconds: float = 0.0
    include_noise: bool = False
    #: Weight of per-frame blank loss for noise clips (empty target).  Full
    #: unnormalised CTC on a 20 s empty target (~hundreds of nats) collapses
    #: the model to blanks, so noise clips are averaged per frame and scaled.
    noise_loss_weight: float = 0.25
    seed: int = 1337
    workers: int = 0
    device: str = "auto"
    warmup_steps: int = 500
    patience: int = 0
    limit_batches: int = 0
    max_val_batches: int = 0
    val_fraction: float = 0.1
    feature: FeatureConfig = field(default_factory=FeatureConfig)
    model: ModelConfig = field(default_factory=ModelConfig)
    augment: AugmentConfig = field(default_factory=AugmentConfig)
    specaugment: SpecAugmentConfig = field(default_factory=SpecAugmentConfig)


def save_json(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _filtered(cls, payload: dict) -> dict:
    names = {item.name for item in fields(cls)}
    return {key: value for key, value in payload.items() if key in names}


def train_config_from_dict(payload: dict) -> TrainConfig:
    config = TrainConfig()
    feature = FeatureConfig(**_filtered(FeatureConfig, payload.get("feature", {})))
    model = ModelConfig(**_filtered(ModelConfig, payload.get("model", {})))
    augment = AugmentConfig(**_filtered(AugmentConfig, payload.get("augment", {})))
    specaugment = SpecAugmentConfig(
        **_filtered(SpecAugmentConfig, payload.get("specaugment", {}))
    )
    simple = _filtered(TrainConfig, payload)
    for key in ("feature", "model", "augment", "specaugment"):
        simple.pop(key, None)
    config = TrainConfig(**simple)
    config.feature = feature
    config.model = model
    config.augment = augment
    config.specaugment = specaugment
    return config


def config_to_dict(config: TrainConfig) -> dict:
    return asdict(config)
