import math
import unittest

import torch

from hlog2train.config import ModelConfig
from hlog2train.model import ConformerCTC


def small_config() -> ModelConfig:
    return ModelConfig(
        n_mels=80,
        d_model=32,
        num_layers=1,
        num_heads=4,
        ff_mult=2,
        conv_kernel=7,
        dropout=0.0,
        max_positions=512,
    )


class ConformerCTCTest(unittest.TestCase):
    def setUp(self) -> None:
        torch.manual_seed(0)
        self.model = ConformerCTC(small_config(), num_tokens=38).eval()

    def test_forward_shape_and_subsampling(self) -> None:
        features = torch.randn(2, 320, 80)
        with torch.no_grad():
            output = self.model(features)
        self.assertEqual(output.shape, (2, 80, 38))

    def test_log_softmax_is_normalised(self) -> None:
        with torch.no_grad():
            output = self.model(torch.randn(1, 160, 80))
        totals = output.exp().sum(dim=-1)
        self.assertTrue(torch.allclose(totals, torch.ones_like(totals), atol=1e-5))

    def test_number_of_parameters(self) -> None:
        count = self.model.parameter_count()
        self.assertGreater(count, 40_000)
        self.assertLess(count, 5_000_000)

    def test_gradients_are_finite(self) -> None:
        model = ConformerCTC(small_config(), num_tokens=38).train()
        features = torch.randn(2, 160, 80, requires_grad=True)
        output = model(features)
        loss = output.square().mean()
        loss.backward()
        self.assertTrue(torch.isfinite(loss))
        for name, parameter in model.named_parameters():
            if parameter.grad is not None:
                self.assertTrue(torch.isfinite(parameter.grad).all(), name)

    def test_odd_frame_count_is_rounded_up(self) -> None:
        with torch.no_grad():
            output = self.model(torch.randn(1, 101, 80))
        self.assertEqual(output.shape[1], math.ceil(101 / 4))

    def test_padded_batch_matches_single_clip(self) -> None:
        torch.manual_seed(1)
        features = torch.randn(1, 320, 80)
        valid = 201  # output length ceil(201 / 4) = 51
        padded = torch.zeros(1, 320, 80)
        padded[0, :valid] = features[0, :valid]
        lengths = torch.tensor([valid])
        with torch.no_grad():
            batched = self.model(padded, lengths=lengths)
            single = self.model(features[:, :valid])
        out_len = math.ceil(valid / 4)
        self.assertEqual(batched.shape[1], math.ceil(320 / 4))
        self.assertLess(
            float((batched[:, :out_len] - single).abs().max()), 1e-4
        )

    def test_subsampling_8_matches_single_clip(self) -> None:
        torch.manual_seed(2)
        model = ConformerCTC(
            ModelConfig(
                n_mels=80,
                d_model=32,
                num_layers=1,
                num_heads=4,
                ff_mult=2,
                conv_kernel=7,
                dropout=0.0,
                max_positions=512,
                subsampling=8,
            ),
            num_tokens=38,
        ).eval()
        features = torch.randn(1, 320, 80)
        valid = 251  # output length ceil(251 / 8) = 32
        padded = torch.zeros(1, 320, 80)
        padded[0, :valid] = features[0, :valid]
        with torch.no_grad():
            batched = model(padded, lengths=torch.tensor([valid]))
            single = model(features[:, :valid])
        out_len = math.ceil(valid / 8)
        self.assertEqual(batched.shape[1], math.ceil(320 / 8))
        self.assertEqual(single.shape[1], out_len)
        self.assertLess(
            float((batched[:, :out_len] - single).abs().max()), 1e-4
        )


if __name__ == "__main__":
    unittest.main()
