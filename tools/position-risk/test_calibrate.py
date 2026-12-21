import unittest

from calibrate import report


def pair(index, error=50):
    return {"market": "BTC", "interval": "1m", "liquidity": "liquid", "pair_id": index,
            "max_notional": 100000,
            "marks": {"mae": -200, "mfe": 250, "underwater_ms": 40000, "coverage": "sampled"},
            "candles": {"mae": -200 - error, "mfe": 210, "underwater_ms": 10000, "coverage": "estimated"}}


class CalibrationTest(unittest.TestCase):
    def test_thresholds(self):
        self.assertTrue(all(g["lower_confidence"] for g in report(map(pair, range(99)))))
        result = list(report(map(pair, range(100))))
        self.assertEqual(len(result), 2)
        for group in result:
            self.assertEqual(group["mae_bp"]["p95"], 5)
            self.assertEqual(group["mfe_bp"]["median"], 4)
            self.assertEqual(group["underwater_seconds"]["median"], 30)
            self.assertFalse(group["lower_confidence"])
        self.assertTrue(all(g["lower_confidence"] for g in report(pair(i, 51) for i in range(100))))

    def test_partial_pairs_and_invalid_input(self):
        row = pair(1)
        row["marks"]["coverage"] = "partial"
        group = next(report([row]))
        self.assertEqual((group["pairs"], group["excluded"]), (0, 1))
        self.assertTrue(group["lower_confidence"])
        with self.assertRaises(ValueError):
            list(report([pair(1), pair(1)]))
        with self.assertRaises(ValueError):
            list(report([pair(1, float("nan"))]))
