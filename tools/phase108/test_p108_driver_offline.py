# -*- coding: utf-8 -*-
"""连续交流驱动假设备/假事件序列测试；禁止设备、云端、音箱与真实HTTP。"""
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import p108_driver_core as core


class DriverStateMachineTest(unittest.TestCase):
    def test_transient_accepted_hit_is_not_terminal_and_restore_is_not_defect(self):
        idle = {"state": "LOCAL_LISTENING"}
        self.assertIsNone(core.transient_stop_reason(
            idle, False, "RUNNING", kws_once={"saved": True, "reason": "accepted_hit"}))
        self.assertIsNone(core.transient_stop_reason(idle, False, "RUNNING"))
        self.assertEqual(core.transient_stop_reason(
            idle, False, "RUNNING", kws_once={"saved": True, "reason": "max_duration"}),
            "wake_window_closed_without_session")
        self.assertEqual(core.transient_stop_reason(idle, True, "RUNNING", explicit_terminal=True),
                         "explicit_session_terminal")
        self.assertIsNone(core.transient_stop_reason(idle, True, "RESTORING", explicit_terminal=True))
        self.assertIsNone(core.production_defect_reason({"quiet_mode": True}, "RESTORING"))
        self.assertEqual(core.production_defect_reason({"quiet_mode": True}, "RUNNING"),
                         "production_defect_unexpected_quiet")

    def test_first_turn_without_done_never_allows_next_request(self):
        with tempfile.TemporaryDirectory() as tmp:
            ledger = core.PlanRequestLedger(Path(tmp) / "requests.json", "test")
            ledger.claim("bc_00", "run1", requested_at_ms=0)
            tracker = core.ReplyProgress(0, 0, 0)
            progress = tracker.observe({"turns": 1, "state": "FOLLOW_UP", "playing": False,
                                        "follow_up_start": 9360, "downlink_ms": 9360,
                                        "follow_up_awaiting_playback": False}, 0, None)
            self.assertEqual(progress["status"], "waiting_response_done")
            self.assertFalse(progress["complete"])
            progress = tracker.status(3.0)
            self.assertEqual(progress["status"], "response_done_missing_after_playback")
            self.assertTrue(progress["fail"])
            # 失败分支不调用下一次claim，因此不会产生第二个HTTP请求。
            self.assertFalse(ledger.claimed("bc_01"))
            with self.assertRaises(core.DuplicatePlanRequest):
                ledger.claim("bc_00", "run2", requested_at_ms=1)

    def test_same_plan_id_can_only_claim_once_even_across_run_labels(self):
        with tempfile.TemporaryDirectory() as tmp:
            ledger = core.PlanRequestLedger(Path(tmp) / "requests.json", "campaign")
            ledger.claim("bc_00", "bc", requested_at_ms=1)
            with self.assertRaises(core.DuplicatePlanRequest):
                ledger.claim("bc_00", "bc_r2", requested_at_ms=2)
            reloaded = core.PlanRequestLedger(Path(tmp) / "requests.json", "campaign")
            self.assertTrue(reloaded.claimed("bc_00"))

    def test_each_reply_uses_request_local_downlink_baseline(self):
        first = core.ReplyProgress(0, 5000, 0)
        state = {"state": "SPEAKING", "playing": True, "downlink_ms": 11000,
                 "follow_up_start": 0}
        self.assertEqual(first.observe(state, 0)["audio_ms_this_response"], 6000)
        self.assertFalse(first.status(0)["fail"])
        second = core.ReplyProgress(1, 11000, 1)
        state["downlink_ms"] = 18000
        self.assertEqual(second.observe(state, 1)["audio_ms_this_response"], 7000)
        self.assertFalse(second.status(1)["fail"])

    def test_timeout_is_explicit_failure_and_unplayed_is_not_algorithm_failure(self):
        tracker = core.ReplyProgress(0, 0, 0)
        progress = tracker.status(120, wall_expired=True)
        self.assertEqual(progress["status"], "response_boundary_timeout")
        self.assertTrue(progress["fail"])
        self.assertEqual(core.classify_not_attempted("not_attempted_upstream_incomplete"), "NOT_TESTED")
        self.assertEqual(core.classify_not_attempted("duplicate_plan_id_not_attempted"), "NOT_TESTED")
        self.assertEqual(core.classify_not_attempted("physical_play_requested_no_retry"), "evaluated")

    def test_declared_tolerances_and_compensation_use_simulated_clock_only(self):
        self.assertEqual(core.timing_tolerance_ms(0), 500)
        self.assertEqual(core.timing_tolerance_ms(200), 300)
        self.assertEqual(core.timing_tolerance_ms(2000), 300)
        self.assertFalse(core.timing_result(0, 499.9)["timing_not_met"])
        self.assertTrue(core.timing_result(0, 500.1)["timing_not_met"])
        self.assertFalse(core.timing_result(200, 499.9)["timing_not_met"])
        self.assertTrue(core.timing_result(200, 500.1)["timing_not_met"])
        self.assertEqual(core.timing_result(0, None)["timing_status"], "unknown")
        plan = core.compensation_plan(10000, 0, 5000)
        self.assertAlmostEqual(plan["request_at_mono_ms"], 6096.25)
        self.assertAlmostEqual(plan["predicted_acoustic_start_mono_ms"], 10000)
        self.assertTrue(plan["schedule_only_not_a_measurement"])
        clock = core.SimClock(5000)
        clock.wait_until(plan["request_at_mono_ms"])
        self.assertAlmostEqual(clock.now_mono_ms, 6096.25)
        self.assertEqual(clock.sleeps_ms, [1096.25])

    def test_capture_events_done_evidence_not_export_turns(self):
        events = [
            {"name": "T15_AUDIO_TRACK_WRITE", "ts": 1100,
             "data": {"response_seq": 1, "event_mono_ms": 1000}},
            {"name": "SRV_RESPONSE_DONE", "ts": 1200, "data": {"response_seq": 1, "status": "completed"}},
        ]
        evidence = core.done_evidence_from_export({"events": events}, 1000)
        self.assertEqual(evidence["status"], "completed")
        self.assertEqual(evidence["first_write_mono_ms"], 1000)
        string_events = [{"name": "SRV_RESPONSE_DONE", "ts": 1200,
                          "data": "{\"response_seq\": 2, \"status\": \"completed\"}"}]
        self.assertEqual(core.done_evidence_from_export({"events": string_events}, 1000)["status"], "completed")
        self.assertIsNone(core.done_evidence_from_export({"turns": [{"id": "t1"}], "marks": []}, 1000))
        self.assertIsNone(core.done_evidence_from_export({"events": events}, 1300))

    def test_pcm_estimate_and_bc_eight_plan_simulation(self):
        estimate = core.estimate_play_end_from_pcm(1000, 4000, 2000)
        self.assertEqual(estimate["predicted_play_end_mono_ms"], 5000)
        self.assertEqual(estimate["estimated_remaining_ms"], 3000)
        self.assertTrue(estimate["not_actual_playback_end"])
        self.assertIsNone(core.estimate_play_end_from_pcm(None, 4000, 2000))

        import p108_bc_real as real
        import p108_driver_offline as offline
        with mock.patch.object(real.conv, "scenario_rows", real.rows_for), \
                mock.patch.object(real.conv.xc, "mina", side_effect=AssertionError("禁止真实音箱调用")), \
                mock.patch.object(real.conv.cloud, "dbg", side_effect=AssertionError("禁止真实设备调用")), \
                tempfile.TemporaryDirectory() as tmp:
            result = offline.run_fake_campaign(Path(tmp), selected=("bc",),
                                               campaign="test-bc-8", expected_count=8)
        self.assertTrue(result["all_18_completed"])
        self.assertEqual(result["unique_http_request_count"], 8)
        self.assertEqual(result["speaker_requests"][:3], ["bc_00", "bc_01", "bc_01b"])
        self.assertEqual(len(result["speaker_requests"]), len(set(result["speaker_requests"])))

    def test_real_capture_replay_advances_once_without_duplicate_b0(self):
        import p108_bc_real as real

        with mock.patch.object(real.conv.cloud, "dbg", side_effect=AssertionError("禁止真实设备调用")), \
                mock.patch.object(real.conv.xc, "mina", side_effect=AssertionError("禁止真实音箱调用")), \
                tempfile.TemporaryDirectory() as tmp:
            result = real.replay_previous_capture(Path(tmp) / "replay.json")
        self.assertTrue(result["ok"], result)
        self.assertEqual(result["ready_count"], 1)
        self.assertEqual(result["done_evidence"]["status"], "completed")
        self.assertIsNotNone(result["done_evidence"]["first_write_mono_ms"])
        self.assertTrue(result["bc_00_duplicate_rejected"])
        self.assertEqual(result["bc_00_http_requests"], 1)
        self.assertEqual(result["real_cloud_calls"], 0)
        self.assertEqual(result["budget_delta_cny"], 0)

    def test_early_next_request_does_not_claim_previous_playback_end(self):
        previous = core.ReplyProgress(0, 0, 0)
        previous.observe({"turns": 1, "state": "SPEAKING", "playing": True,
                          "downlink_ms": 4000, "follow_up_start": 0}, 0, "completed")
        next_reply = core.ReplyProgress(1, 4000, 0.1)
        previous_end = {"turns": 1, "state": "FOLLOW_UP", "playing": False,
                        "downlink_ms": 4000, "follow_up_start": 5000,
                        "follow_up_awaiting_playback": False}
        next_reply.observe(previous_end, 0.2, None)
        self.assertIsNone(next_reply.play_end_mono_ms)
        previous.observe_playback_end_only(previous_end, 0.2)
        self.assertEqual(previous.play_end_mono_ms, 5000)
        self.assertTrue(previous.status(0.2)["complete"])

    def test_complete_fake_bcdf_campaign_is_repeatable_and_has_18_unique_requests(self):
        import p108_driver_offline as offline

        with mock.patch.object(offline.conv.xc, "mina", side_effect=AssertionError("禁止真实音箱调用")), \
                mock.patch.object(offline.conv.cloud, "dbg", side_effect=AssertionError("禁止真实设备调用")):
            result = offline.simulate()
        self.assertTrue(result["ok"], result.get("assertions"))
        self.assertEqual(result["run1"]["unique_http_request_count"], 18)
        self.assertEqual(result["run2"]["unique_http_request_count"], 18)
        self.assertTrue(result["identical_repeated_run"])
        self.assertEqual(result["run1"]["cumulative_downlink_ms"], 126000)
        self.assertEqual(result["run1"]["single_response_over_10s"], 0)
        self.assertEqual(result["cloud_calls"], 0)
        self.assertEqual(result["physical_playback"], 0)
        self.assertEqual(result["budget_delta_cny"], 0)
        self.assertEqual(len({step["id"] for step in result["run1"]["steps"]}), 18)

    def test_nine_point_three_six_seconds_without_done_is_not_a_boundary(self):
        tracker = core.ReplyProgress(0, 0, 0)
        playing = {"state": "SPEAKING", "playing": True, "downlink_ms": 9360,
                   "follow_up_start": 0, "follow_up_awaiting_playback": True}
        self.assertEqual(tracker.observe(playing, 0, None)["status"], "waiting_response")
        ended = {"turns": 1, "state": "FOLLOW_UP", "playing": False, "downlink_ms": 9360,
                 "follow_up_start": 9360, "follow_up_awaiting_playback": False}
        self.assertEqual(tracker.observe(ended, 0.1, None)["status"], "waiting_response_done")
        self.assertEqual(tracker.status(2.2)["status"], "response_done_missing_after_playback")


if __name__ == "__main__":
    unittest.main()
