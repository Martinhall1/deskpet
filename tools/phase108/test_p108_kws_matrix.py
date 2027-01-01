import unittest

import p108_kws_matrix as matrix


class KwsMatrixTest(unittest.TestCase):
    def test_physical_selection_is_unique_and_complete(self):
        rows = matrix.selected_samples()
        self.assertEqual(28, len(rows))
        self.assertEqual(14, sum(row["expected"] for row in rows))
        self.assertEqual(14, sum(not row["expected"] for row in rows))
        self.assertEqual(len(rows), len({row["id"] for row in rows}))
        self.assertTrue(all(row["path"].is_file() for row in rows))
        self.assertIn("conversation_D_300", {row["id"] for row in rows})
        self.assertIn("legacy_halou_duoduo", {row["id"] for row in rows})

    def test_physical_summary_keeps_false_wake_and_not_tested(self):
        rows = [
            {"id": "p", "round": 1, "expected": True, "pass": True, "hits": 1, "hits_by_keyword": {"你好朵朵": 1}},
            {"id": "n", "round": 1, "expected": False, "pass": False, "hits": 1, "hits_by_keyword": {"你好朵朵": 1}},
            {"id": "p", "round": 2, "expected": True, "pass": None, "hits": 0, "hits_by_keyword": {}},
        ]
        result = matrix.summarize_physical(rows, 3)
        self.assertEqual(1, result["aggregate"]["positive_pass"])
        self.assertEqual(0, result["aggregate"]["negative_pass"])
        self.assertEqual(1, result["aggregate"]["fail"])
        self.assertEqual(1, result["aggregate"]["not_tested"])
        self.assertEqual([1, 0], result["by_id"]["p"]["hits"])

    def test_trace_summary_does_not_invent_path_score(self):
        result = {"trace": [{"frame_index": 3, "keyword": "你好朵朵", "decision": "official_hit",
                             "configured_score": 1.5, "configured_threshold": 0.25}]}
        events = matrix.event_summary(result)
        self.assertEqual(1, len(events))
        self.assertIsNone(events[0]["path_score"])
        self.assertEqual(0.25, events[0]["configured_threshold"])


if __name__ == "__main__":
    unittest.main()
