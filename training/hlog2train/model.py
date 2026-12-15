"""Conformer-small encoder with a CTC head.

Deliberately compact: 4 blocks, ``d_model`` 144 and a 4x convolutional
subsampling are enough for a closed alphabet of 38 tokens.  Larger variants are
configured from the command line, and a Zipformer encoder can replace this one
without touching the data pipeline.
"""

from __future__ import annotations

import math

import torch
from torch import nn

from .config import ModelConfig


class FeedForward(nn.Module):
    def __init__(self, d_model: int, multiplier: int, dropout: float) -> None:
        super().__init__()
        inner = d_model * multiplier
        self.net = nn.Sequential(
            nn.LayerNorm(d_model),
            nn.Linear(d_model, inner),
            nn.SiLU(),
            nn.Dropout(dropout),
            nn.Linear(inner, d_model),
            nn.Dropout(dropout),
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x + 0.5 * self.net(x)


class ConformerConvModule(nn.Module):
    """Conformer convolution module.

    Uses per-frame LayerNorm instead of BatchNorm1d: padded frames in a
    variable-length batch must not affect statistics of real frames, and
    evaluation of a single clip must match batched evaluation.
    """

    def __init__(self, d_model: int, kernel_size: int, dropout: float) -> None:
        super().__init__()
        self.norm = nn.LayerNorm(d_model)
        self.pointwise_in = nn.Conv1d(d_model, 2 * d_model, kernel_size=1)
        self.glu = nn.GLU(dim=1)
        self.depthwise = nn.Conv1d(
            d_model,
            d_model,
            kernel_size=kernel_size,
            padding=kernel_size // 2,
            groups=d_model,
        )
        self.conv_norm = nn.LayerNorm(d_model)
        self.activation = nn.SiLU()
        self.pointwise_out = nn.Conv1d(d_model, d_model, kernel_size=1)
        self.dropout = nn.Dropout(dropout)

    def forward(
        self, x: torch.Tensor, mask: torch.Tensor | None = None
    ) -> torch.Tensor:
        x = self.norm(x)
        x = self.glu(self.pointwise_in(x.transpose(1, 2)))
        if mask is not None:
            x = x * mask.unsqueeze(1)
        x = self.depthwise(x)
        x = self.conv_norm(x.transpose(1, 2)).transpose(1, 2)
        x = self.pointwise_out(self.activation(x))
        x = self.dropout(x).transpose(1, 2)
        if mask is not None:
            x = x * mask.unsqueeze(-1)
        return x


class SelfAttention(nn.Module):
    """Plain scaled dot-product attention.

    Implemented with matmul/softmax instead of ``nn.MultiheadAttention``: the
    latter bakes traced shapes into the ONNX graph and breaks dynamic lengths.
    """

    def __init__(self, d_model: int, num_heads: int, dropout: float) -> None:
        super().__init__()
        if d_model % num_heads:
            raise ValueError("d_model должно делиться на num_heads")
        self.num_heads = num_heads
        self.head_dim = d_model // num_heads
        self.qkv = nn.Linear(d_model, 3 * d_model)
        self.projection = nn.Linear(d_model, d_model)
        self.dropout = nn.Dropout(dropout)

    def forward(
        self, x: torch.Tensor, mask: torch.Tensor | None = None
    ) -> torch.Tensor:
        batch, frames, width = x.size(0), x.size(1), x.size(2)
        qkv = self.qkv(x).view(batch, frames, 3, self.num_heads, self.head_dim)
        qkv = qkv.permute(2, 0, 3, 1, 4)
        query, key, value = qkv[0], qkv[1], qkv[2]
        scale = 1.0 / math.sqrt(self.head_dim)
        scores = torch.matmul(query, key.transpose(-2, -1)) * scale
        if mask is not None:
            scores = scores.masked_fill(~mask[:, None, None, :], -1e9)
        weights = torch.softmax(scores, dim=-1)
        weights = self.dropout(weights)
        attended = torch.matmul(weights, value)
        attended = attended.transpose(1, 2).reshape(batch, frames, width)
        return self.projection(attended)


class ConformerBlock(nn.Module):
    def __init__(self, config: ModelConfig) -> None:
        super().__init__()
        self.ff1 = FeedForward(config.d_model, config.ff_mult, config.dropout)
        self.norm_attention = nn.LayerNorm(config.d_model)
        self.attention = SelfAttention(
            config.d_model, config.num_heads, config.dropout
        )
        self.conv = ConformerConvModule(
            config.d_model, config.conv_kernel, config.dropout
        )
        self.ff2 = FeedForward(config.d_model, config.ff_mult, config.dropout)
        self.norm_out = nn.LayerNorm(config.d_model)

    def forward(
        self, x: torch.Tensor, mask: torch.Tensor | None = None
    ) -> torch.Tensor:
        def apply(values: torch.Tensor) -> torch.Tensor:
            if mask is None:
                return values
            return values * mask.unsqueeze(-1)

        x = apply(self.ff1(x))
        normalized = self.norm_attention(x)
        x = apply(x + self.attention(normalized, mask))
        x = apply(x + self.conv(x, mask))
        x = apply(self.ff2(x))
        return apply(self.norm_out(x))


def subsampled_lengths(lengths: torch.Tensor, factor: int) -> torch.Tensor:
    """Output frame count of stride-2 convolutions with kernel 3, padding 1."""
    return torch.div(lengths + factor - 1, factor, rounding_mode="floor")


class ConvSubsampling(nn.Module):
    """Stride-2 convolutions reducing time 4x or 8x and frequency 4x.

    The first layer also reduces frequency; extra layers for ``subsampling=8``
    reduce time only so the mel frequency resolution (40 bins) is kept.
    """

    def __init__(self, n_mels: int, d_model: int, factor: int = 4) -> None:
        super().__init__()
        if factor not in (4, 8):
            raise ValueError("subsampling должно быть 4 или 8")
        self.factor = factor
        self.conv1 = nn.Conv2d(1, 32, kernel_size=3, stride=2, padding=1)
        self.conv2 = nn.Conv2d(32, 32, kernel_size=3, stride=2, padding=1)
        self.extra = nn.ModuleList()
        if factor == 8:
            self.extra.append(
                nn.Conv2d(32, 32, kernel_size=3, stride=(2, 1), padding=1)
            )
        freq = n_mels
        freq = (freq + 1) // 2
        freq = (freq + 1) // 2
        self.linear = nn.Linear(32 * freq, d_model)

    def forward(
        self, features: torch.Tensor, lengths: torch.Tensor | None = None
    ) -> torch.Tensor:
        x = features.unsqueeze(1)
        x = torch.nn.functional.silu(self.conv1(x))
        if lengths is not None:
            lengths = torch.div(lengths + 1, 2, rounding_mode="floor")
            positions = torch.arange(x.size(2), device=x.device).unsqueeze(0)
            x = x * (positions < lengths.unsqueeze(1))[:, None, :, None]
        x = torch.nn.functional.silu(self.conv2(x))
        if lengths is not None:
            lengths = torch.div(lengths + 1, 2, rounding_mode="floor")
            positions = torch.arange(x.size(2), device=x.device).unsqueeze(0)
            x = x * (positions < lengths.unsqueeze(1))[:, None, :, None]
        for layer in self.extra:
            x = torch.nn.functional.silu(layer(x))
            if lengths is not None:
                lengths = torch.div(lengths + 1, 2, rounding_mode="floor")
                positions = torch.arange(x.size(2), device=x.device).unsqueeze(0)
                x = x * (positions < lengths.unsqueeze(1))[:, None, :, None]
        batch, channels, frames, bins = x.shape
        x = x.permute(0, 2, 1, 3).reshape(batch, frames, channels * bins)
        return self.linear(x)


class PositionalEncoding(nn.Module):
    def __init__(self, d_model: int, max_positions: int) -> None:
        super().__init__()
        position = torch.arange(max_positions).unsqueeze(1)
        div_term = torch.exp(
            torch.arange(0, d_model, 2) * (-torch.log(torch.tensor(10000.0)) / d_model)
        )
        encoding = torch.zeros(max_positions, d_model)
        encoding[:, 0::2] = torch.sin(position * div_term)
        encoding[:, 1::2] = torch.cos(position * div_term)
        self.register_buffer("encoding", encoding.unsqueeze(0))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        return x + self.encoding[:, : x.size(1)]


class ConformerCTC(nn.Module):
    def __init__(self, config: ModelConfig, num_tokens: int) -> None:
        super().__init__()
        self.config = config
        self.subsample = ConvSubsampling(
            config.n_mels, config.d_model, config.subsampling
        )
        self.position = PositionalEncoding(config.d_model, config.max_positions)
        self.dropout = nn.Dropout(config.dropout)
        self.blocks = nn.ModuleList(
            ConformerBlock(config) for _ in range(config.num_layers)
        )
        self.norm = nn.LayerNorm(config.d_model)
        self.head = nn.Linear(config.d_model, num_tokens)

    def forward(
        self, features: torch.Tensor, lengths: torch.Tensor | None = None
    ) -> torch.Tensor:
        """``[B, frames, n_mels]`` -> ``[B, frames / 4, tokens]`` log-probs.

        ``lengths`` are valid feature frames per item for padded batches; padded
        positions are excluded from attention and from the returned prefix.
        """
        x = self.subsample(features, lengths)
        mask: torch.Tensor | None = None
        if lengths is not None:
            out_lengths = subsampled_lengths(lengths, self.config.subsampling)
            positions = torch.arange(x.size(1), device=x.device).unsqueeze(0)
            mask = positions < out_lengths.unsqueeze(1)
            x = x * mask.unsqueeze(-1)
        x = self.position(x)
        if mask is not None:
            x = x * mask.unsqueeze(-1)
        x = self.dropout(x)
        for block in self.blocks:
            x = block(x, mask)
        return torch.log_softmax(self.head(self.norm(x)), dim=-1)

    def parameter_count(self) -> int:
        return sum(parameter.numel() for parameter in self.parameters())
