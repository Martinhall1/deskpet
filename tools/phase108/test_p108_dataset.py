import array
import copy
import tempfile
import unittest
from pathlib import Path

import p108_dataset as dataset


class Phase108DatasetTest(unittest.TestCase):
    def test_definitions_cover_required_corpus(self):
        base, imports, gains, composites = dataset.expanded_definitions()
        rows = base + imports + gains + composites
        self.assertGreaterEqual(len(rows), 100)
        self.assertEqual(len(rows), len({row["id"] for row in rows}))
        self.assertTrue(any(row["is_positive"] for row in rows))
        self.assertTrue(any(not row["is_positive"] for row in rows))
        self.assertEqual(dataset.REQUIRED_DAILY, {row["subcategory"] for row in rows if row["category"] == "daily"})

    def test_less_than_100_fails(self):
        with self.assertRaisesRegex(ValueError, "素材不足100条"):
            dataset.validate_case_definitions(dataset.make_cases())

    def test_missing_reference_fails(self):
        base, imports, gains, composites = dataset.expanded_definitions()
        rows = copy.deepcopy(base + imports + gains + composites)
        rows[0]["reference_text"] = ""
        with self.assertRaisesRegex(ValueError, "缺少参考文本"):
            dataset.validate_case_definitions(rows)

    def test_pcm16_gain_is_decodable_and_unclipped(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "sample.wav"
            dataset.write_wav(path, array.array("h", [0, 12000, -12000]))
            samples, rate = dataset.read_wav(path)
            amplified = dataset.scale(samples, 6)
            self.assertEqual(rate, 16000)
            self.assertEqual(max(abs(value) for value in amplified), 23943)
            dataset.write_wav(path, amplified)
            info = dataset.wav_metadata(path)
            self.assertEqual(info["frames"], 3)
            self.assertEqual(info["pcm_bits"], 16)
            self.assertEqual(info["channels"], 1)

    def test_keyword_and_numeric_alias_metrics(self):
        sample = {
            "reference_text": "编号零二七", "keywords": ["编号"],
            "entities": [{"label": "零二七", "aliases": ["零二七", "027"]}],
        }
        result = dataset.metrics(sample, "编号027")
        self.assertEqual(result["keyword_accuracy"], 1.0)
        self.assertEqual(result["entity_accuracy"], 1.0)
        self.assertGreater(result["cer"], 0)


if __name__ == "__main__":
    unittest.main()
