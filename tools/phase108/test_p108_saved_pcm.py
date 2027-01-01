#!/usr/bin/env python3
import unittest

import p108_saved_pcm as saved


class SavedPcmMetricsTest(unittest.TestCase):
    def test_wake_positive_and_negative(self):
        positive = {"expected": True}
        negative = {"expected": False}
        hit = {"ok": True, "official_hits": 1, "trace": [{"keyword": "你好朵朵", "feed_end_ms": 1200}]}
        miss = {"ok": True, "official_hits": 0, "trace": []}
        self.assertEqual(saved.wake_evaluate(positive, hit)["status"], "PASS")
        self.assertEqual(saved.wake_evaluate(positive, miss)["status"], "FAIL")
        self.assertEqual(saved.wake_evaluate(negative, hit)["status"], "FAIL")
        self.assertEqual(saved.wake_evaluate(negative, miss)["status"], "PASS")

    def test_close_positive_requires_approximate_command_window(self):
        sample = {"expected": True, "window_ms": [1000, 3000]}
        self.assertEqual(saved.evaluate(sample, {"ok": True, "keyword": "闭嘴", "hits": 1, "first_hit_ms": 2000})["status"], "PASS")
        outside = saved.evaluate(sample, {"ok": True, "keyword": "闭嘴", "hits": 2, "first_hit_ms": 500})
        self.assertEqual(outside["status"], "FAIL")
        self.assertTrue(outside["outside_window_candidate"])

    def test_close_any_negative_candidate_is_false_positive(self):
        for scenario in ("negative_speech", "background_news", "self_replay"):
            with self.subTest(scenario=scenario):
                sample = {"expected": False, "scenario": scenario}
                result = saved.evaluate(sample, {"ok": True, "keyword": "闭嘴", "hits": 1, "first_hit_ms": 5000})
                self.assertEqual(result["status"], "FAIL")
                self.assertEqual(result["reason"], "false_positive")

    def test_decode_failure_is_not_tested(self):
        result = saved.evaluate({"expected": False}, {"ok": False, "error": "native_error"})
        self.assertEqual(result["status"], "NOT_TESTED")
        self.assertIsNone(result["hit"])

    def test_wake_dominance_negative_improvement_or_df_repair(self):
        baseline = {"positive_hit": 24, "negative_false_positive": 12, "df_positive_hit": 3}
        negative_better = {"positive_hit": 24, "negative_false_positive": 8, "df_positive_hit": 3}
        df_better = {"positive_hit": 26, "negative_false_positive": 12, "df_positive_hit": 5}
        positive_worse = {"positive_hit": 23, "negative_false_positive": 8, "df_positive_hit": 3}
        negative_worse = {"positive_hit": 26, "negative_false_positive": 13, "df_positive_hit": 6}
        self.assertTrue(saved.compare_configs(negative_better, baseline, "wake")["dominates"])
        self.assertTrue(saved.compare_configs(df_better, baseline, "wake")["dominates"])
        self.assertFalse(saved.compare_configs(positive_worse, baseline, "wake")["dominates"])
        self.assertFalse(saved.compare_configs(negative_worse, baseline, "wake")["dominates"])

    def test_close_requires_every_negative_group_not_worse(self):
        baseline = {"positive_hit": 15, "negative_false_positive": 3,
                    "negative_speech_false_positive": 0, "background_news_false_positive": 1,
                    "self_replay_false_positive": 2}
        candidate = dict(baseline, negative_false_positive=2, self_replay_false_positive=1)
        worse_background = dict(candidate, background_news_false_positive=2)
        self.assertTrue(saved.compare_configs(candidate, baseline, "close")["dominates"])
        self.assertFalse(saved.compare_configs(worse_background, baseline, "close")["dominates"])
        positive_better = dict(baseline, positive_hit=baseline["positive_hit"] + 1)
        self.assertTrue(saved.compare_configs(positive_better, baseline, "close")["dominates"])

    def test_equal_config_is_not_improvement(self):
        baseline = {"positive_hit": 2, "negative_false_positive": 1,
                    "negative_speech_false_positive": 0, "background_news_false_positive": 1,
                    "self_replay_false_positive": 0}
        self.assertFalse(saved.compare_configs(dict(baseline), baseline, "close")["dominates"])

    def test_group_tradeoff_is_not_dominance(self):
        wake_base = {"positive_hit": 2, "negative_false_positive": 2, "df_positive_hit": 1,
                     "standard_positive_hit": 1, "standard_positive_total": 1}
        wake_candidate = dict(wake_base, df_positive_hit=2, standard_positive_hit=0)
        self.assertFalse(saved.compare_configs(wake_candidate, wake_base, "wake")["dominates"])
        close_base = {"positive_hit": 2, "negative_false_positive": 1,
                      "negative_speech_false_positive": 0, "background_news_false_positive": 1,
                      "self_replay_false_positive": 0, "phone15_positive_hit": 1,
                      "phone15_positive_total": 1}
        close_candidate = dict(close_base, positive_hit=3)
        self.assertTrue(saved.compare_configs(close_candidate, close_base, "close")["dominates"])
        close_candidate["phone15_positive_hit"] = 0
        self.assertFalse(saved.compare_configs(close_candidate, close_base, "close")["dominates"])


if __name__ == "__main__":
    unittest.main()
