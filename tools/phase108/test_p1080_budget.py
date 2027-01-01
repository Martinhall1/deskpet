# -*- coding: utf-8 -*-
import io
import json
import tempfile
import unittest
from unittest import mock
from concurrent.futures import ThreadPoolExecutor
from contextlib import redirect_stdout
from pathlib import Path

import p1080_budget as mod


class P108BudgetTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = Path(self.tmp.name) / "budget.json"
        self.ledger = mod.P108Budget(self.path)

    def tearDown(self):
        self.tmp.cleanup()

    def reserve(self, amount, note="本地单元测试"):
        return self.ledger.reserve(amount, "qwen-audio-3.1-realtime-flash", 8, 16, note)

    def test_default_cap_first_run_and_exact_boundary(self):
        status = self.ledger.status()
        self.assertEqual(status["cap_cny"], 20.0)
        self.assertEqual(status["remaining_cny"], 20.0)
        self.assertEqual(status["first_run"], {
            "max_sessions": 1,
            "max_turns": 2,
            "max_input_audio_s": 8,
            "max_output_audio_s": 16,
            "max_total_audio_s": 24,
            "session_wall_s": 60,
            "first_reserve_cny": 0.60,
        })
        reservation = self.reserve(20.0)
        self.assertTrue(reservation["id"].startswith("p108-"))
        status = self.ledger.status()
        self.assertEqual(status["reserved_cny"], 20.0)
        self.assertEqual(status["remaining_cny"], 0.0)
        self.assertTrue(status["stop_new_calls"])
        with self.assertRaises(mod.BudgetError) as ctx:
            self.reserve(0.000001)
        self.assertEqual(ctx.exception.code, "budget_exceeded")
        self.assertEqual(self.ledger.status()["n_moves"], 1)

    def test_over_cap_rejection_is_atomic(self):
        self.reserve(19.99)
        before = json.loads(self.path.read_text(encoding="utf-8"))
        with self.assertRaises(mod.BudgetError) as ctx:
            self.reserve(0.02)
        self.assertEqual(ctx.exception.code, "budget_exceeded")
        after = json.loads(self.path.read_text(encoding="utf-8"))
        self.assertEqual(before, after)
        self.assertEqual(self.ledger.status()["remaining_cny"], 0.01)

    def test_unknown_actual_uses_full_reservation_and_commit_is_idempotent(self):
        reservation = self.reserve(0.60)
        call = self.ledger.commit(reservation["id"], usage={"total_tokens": 123})
        self.assertIsNone(call["actual_cny"])
        self.assertFalse(call["actual_known"])
        self.assertEqual(call["est_cny"], 0.60)
        self.assertEqual(call["cost_source"], "reserved_conservative")
        repeated = self.ledger.commit(reservation["id"], actual_cny=0.01)
        self.assertTrue(repeated["idempotent"])
        self.assertEqual(repeated["est_cny"], 0.60)
        status = self.ledger.status()
        self.assertEqual(status["spent_cny"], 0.60)
        self.assertEqual(status["reserved_cny"], 0.0)
        self.assertEqual(status["n_calls"], 1)
        self.assertEqual(status["n_moves"], 2)
        self.assertEqual(status["reserved_replay_cny"], 0.0)
        self.assertEqual(call["usage"], {"total_tokens": 123})

    def test_zero_actual_is_known_and_abort_is_idempotent(self):
        first = self.reserve(0.60)
        call = self.ledger.commit(first["id"], actual_cny=0)
        self.assertTrue(call["actual_known"])
        self.assertEqual(call["actual_cny"], 0.0)
        self.assertEqual(call["est_cny"], 0.0)
        self.assertEqual(self.ledger.status()["spent_cny"], 0.0)
        with self.assertRaises(mod.BudgetError):
            self.ledger.abort(first["id"])

        second = self.reserve(0.25)
        aborted = self.ledger.abort(second["id"], "未发起")
        repeated = self.ledger.abort(second["id"], "重复中止")
        self.assertEqual(aborted["status"], "aborted")
        self.assertTrue(repeated["idempotent"])
        self.assertEqual(self.ledger.status()["reserved_cny"], 0.0)
        with self.assertRaises(mod.BudgetError) as ctx:
            self.ledger.commit(second["id"])
        self.assertEqual(ctx.exception.code, "reservation_closed")

    def test_commit_requires_existing_open_reservation_and_cannot_overdraw(self):
        with self.assertRaises(mod.BudgetError) as ctx:
            self.ledger.commit("p108-not-found", actual_cny=0.1)
        self.assertEqual(ctx.exception.code, "reservation_not_found")
        reservation = self.reserve(0.10)
        with self.assertRaises(mod.BudgetError) as ctx:
            self.ledger.commit(reservation["id"], actual_cny=20.01)
        self.assertEqual(ctx.exception.code, "actual_exceeds_cap")
        status = self.ledger.status()
        self.assertEqual(status["spent_cny"], 0.0)
        self.assertEqual(status["reserved_cny"], 0.10)
        self.assertEqual(status["n_calls"], 0)
        self.assertEqual(status["n_moves"], 1)

    def test_actual_may_use_unreserved_balance_but_not_other_reservations(self):
        first = self.reserve(0.10)
        second = self.reserve(0.20)
        with self.assertRaises(mod.BudgetError) as ctx:
            self.ledger.commit(first["id"], actual_cny=19.81)
        self.assertEqual(ctx.exception.code, "actual_exceeds_cap")
        call = self.ledger.commit(first["id"], actual_cny=19.80)
        self.assertEqual(call["est_cny"], 19.80)
        status = self.ledger.status()
        self.assertEqual(status["spent_cny"], 19.80)
        self.assertEqual(status["reserved_cny"], 0.20)
        self.assertEqual(status["remaining_cny"], 0.0)
        with self.assertRaises(mod.BudgetError) as ctx:
            self.ledger.commit(second["id"], actual_cny=0.21)
        self.assertEqual(ctx.exception.code, "actual_exceeds_cap")
        self.ledger.commit(second["id"])
        self.assertEqual(self.ledger.status()["spent_cny"], 20.0)

    def test_concurrent_reservations_have_unique_ids_and_never_overdraw(self):
        def attempt(_):
            try:
                return mod.P108Budget(self.path).reserve(
                    1.0, "qwen-audio-3.1-realtime-flash", 8, 16, "并发测试")
            except mod.BudgetError as exc:
                return exc.code

        with ThreadPoolExecutor(max_workers=8) as pool:
            results = list(pool.map(attempt, range(40)))
        accepted = [r for r in results if isinstance(r, dict)]
        rejected = [r for r in results if r == "budget_exceeded"]
        self.assertEqual(len(accepted), 20)
        self.assertEqual(len(rejected), 20)
        self.assertEqual(len({r["id"] for r in accepted}), 20)
        status = self.ledger.status()
        self.assertEqual(status["reserved_cny"], 20.0)
        self.assertEqual(status["remaining_cny"], 0.0)
        self.assertEqual(status["reserved_replay_cny"], 20.0)

    def test_matrix_propagates_reserve_id_without_device_or_cloud(self):
        import p108_cloud_physical as cloud

        tools = Path(self.tmp.name) / "tools"
        checked = []

        def fake_activate(run_name, reserve_id, model, voice, vad, source, reserve_cny):
            self.assertEqual(reserve_id, "")
            cloud.OUT = tools / "output" / "p108" / run_name
            cloud.SOURCE = cloud.OUT / "source.wav"
            cloud.PREPARE = cloud.OUT / "prepare.json"
            cloud.CONFIGURED = cloud.OUT / "configured.json"
            cloud.RUN_STARTED = cloud.OUT / "run_started.json"
            cloud.RUN_RESULT = cloud.OUT / "run_result.json"
            cloud.RESERVE_ID = reserve_id
            cloud.MODEL, cloud.VOICE, cloud.VAD_MODE = model, voice, vad
            cloud.RESERVE_CNY = reserve_cny
            cloud.EXPECTED_SOURCE_S = 3.25

        def fake_prepare():
            found, _ = cloud.reservation()
            checked.append((cloud.OUT.name, found["id"]))
            cloud.PREPARE.parent.mkdir(parents=True, exist_ok=True)
            cloud.PREPARE.write_text("{}", encoding="utf-8")
            return 0

        def fake_run():
            cloud.RUN_STARTED.write_text("{}", encoding="utf-8")
            cloud.RUN_RESULT.write_text("{}", encoding="utf-8")
            return 0

        with mock.patch.multiple(cloud, MATRIX_OUT=tools / "output" / "p108" / "vad_matrix",
                                 MATRIX_RUN_PREFIX="vad", TOOLS=tools, LEDGER=self.path), \
                mock.patch.object(cloud, "activate_experiment", fake_activate), \
                mock.patch.object(cloud, "cmd_prepare", fake_prepare), \
                mock.patch.object(cloud, "cmd_check", return_value=0), \
                mock.patch.object(cloud, "cmd_run", fake_run), \
                mock.patch.object(cloud, "cmd_restore", return_value=0), \
                redirect_stdout(io.StringIO()):
            self.assertEqual(cloud.cmd_matrix(), 0)

        self.assertEqual(len(checked), 6)
        self.assertEqual(len({reserve_id for _, reserve_id in checked}), 6)
        for run_name, reserve_id in checked:
            self.assertTrue(reserve_id)
            self.assertTrue(run_name.startswith("vad_"))
        status = self.ledger.status()
        self.assertEqual(status["n_calls"], 6)
        self.assertEqual(status["spent_cny"], 1.8)
        self.assertEqual(status["reserved_cny"], 0.0)

    def test_matrix_r2_new_paths_and_same_prepare_error_stops_immediately(self):
        import p108_cloud_physical as cloud

        tools = Path(self.tmp.name) / "tools"
        prepare_calls = []

        def fake_activate(run_name, reserve_id, model, voice, vad, source, reserve_cny):
            cloud.OUT = tools / "output" / "p108" / run_name
            cloud.SOURCE = cloud.OUT / "source.wav"
            cloud.PREPARE = cloud.OUT / "prepare.json"
            cloud.CONFIGURED = cloud.OUT / "configured.json"
            cloud.RUN_STARTED = cloud.OUT / "run_started.json"
            cloud.RUN_RESULT = cloud.OUT / "run_result.json"
            cloud.RESERVE_ID = reserve_id
            cloud.EXPECTED_SOURCE_S = 3.25

        def fake_prepare():
            prepare_calls.append(cloud.OUT.name)
            raise RuntimeError("既有预算预留不存在，禁止重新 reserve")

        with mock.patch.multiple(cloud, TOOLS=tools, LEDGER=self.path,
                                 MATRIX_OUT=tools / "old", MATRIX_RUN_PREFIX="vad",
                                 MATRIX_CONFIGS=(cloud.MATRIX_CONFIGS[0],),
                                 MATRIX_SOURCES={"a": cloud.MATRIX_SOURCES["a"], "b": cloud.MATRIX_SOURCES["b"]}), \
                mock.patch.object(cloud, "activate_experiment", fake_activate), \
                mock.patch.object(cloud, "cmd_prepare", fake_prepare), \
                redirect_stdout(io.StringIO()):
            cloud.activate_matrix_attempt("r2")
            self.assertEqual(cloud.MATRIX_OUT, tools / "output" / "p108" / "vad_matrix_r2")
            self.assertEqual(cloud.cmd_matrix(), 0)
            state = json.loads((cloud.MATRIX_OUT / "matrix_state.json").read_text(encoding="utf-8"))

        self.assertEqual(prepare_calls, ["vad_r2_c1_a"])
        self.assertEqual(len(state["cases"]), 1)
        self.assertTrue(state["stopped_same_preparation_error"])
        self.assertEqual(state["cases"][0]["status"], "aborted_pre_network")
        self.assertEqual(self.ledger.status()["n_calls"], 0)
        self.assertEqual(self.ledger.status()["reserved_cny"], 0.0)

    def test_matrix_r3_check_failure_stops_immediately_without_run(self):
        import p108_cloud_physical as cloud

        tools = Path(self.tmp.name) / "tools"
        checked = []

        def fake_activate(run_name, reserve_id, model, voice, vad, source, reserve_cny):
            cloud.OUT = tools / "output" / "p108" / run_name
            cloud.SOURCE = cloud.OUT / "source.wav"
            cloud.PREPARE = cloud.OUT / "prepare.json"
            cloud.CONFIGURED = cloud.OUT / "configured.json"
            cloud.RUN_STARTED = cloud.OUT / "run_started.json"
            cloud.RUN_RESULT = cloud.OUT / "run_result.json"
            cloud.RESERVE_ID = reserve_id
            cloud.EXPECTED_SOURCE_S = 3.25

        def fake_prepare():
            cloud.PREPARE.parent.mkdir(parents=True, exist_ok=True)
            cloud.PREPARE.write_text("{}", encoding="utf-8")
            return 0

        def fake_check():
            checked.append(cloud.OUT.name)
            cloud.CONFIGURED.write_text(json.dumps({"ok": False, "prompt_flags": {
                "minimal": {"actual": True}, "fixed": {"actual": False}, "wake_hint": {"actual": False},
            }}), encoding="utf-8")
            return 2

        with mock.patch.multiple(cloud, TOOLS=tools, LEDGER=self.path,
                                 MATRIX_OUT=tools / "old", MATRIX_RUN_PREFIX="vad",
                                 MATRIX_CONFIGS=(cloud.MATRIX_CONFIGS[0],),
                                 MATRIX_SOURCES={"a": cloud.MATRIX_SOURCES["a"], "b": cloud.MATRIX_SOURCES["b"]}), \
                mock.patch.object(cloud, "activate_experiment", fake_activate), \
                mock.patch.object(cloud, "cmd_prepare", fake_prepare), \
                mock.patch.object(cloud, "cmd_check", fake_check), \
                mock.patch.object(cloud, "cmd_run", side_effect=AssertionError("prep失败后禁止run")), \
                mock.patch.object(cloud, "cmd_restore", return_value=0), \
                redirect_stdout(io.StringIO()):
            cloud.activate_matrix_attempt("r3")
            self.assertEqual(cloud.MATRIX_OUT, tools / "output" / "p108" / "vad_matrix_r3")
            self.assertEqual(cloud.MATRIX_RUN_PREFIX, "vad_r3")
            self.assertEqual(cloud.cmd_matrix(), 0)
            state = json.loads((cloud.MATRIX_OUT / "matrix_state.json").read_text(encoding="utf-8"))

        self.assertEqual(checked, ["vad_r3_c1_a"])
        self.assertEqual(len(state["cases"]), 1)
        self.assertEqual(state["stopped_preparation_error"], "vad_r3_c1_a")
        self.assertEqual(state["cases"][0]["status"], "aborted_pre_network")
        self.assertFalse(state["cases"][0]["network_attempted"])
        self.assertEqual(self.ledger.status()["n_calls"], 0)
        self.assertEqual(self.ledger.status()["reserved_cny"], 0.0)

    def test_cli_round_trip_uses_supplied_temporary_ledger(self):
        def run(*args):
            output = io.StringIO()
            with redirect_stdout(output):
                rc = mod.main(["--ledger", str(self.path)] + list(args))
            return rc, json.loads(output.getvalue())

        rc, reserved = run("reserve", "--est-cny", "0.6", "--model", "test-model",
                           "--input-audio-s", "8", "--output-audio-s", "16",
                           "--note", "CLI 临时目录测试")
        self.assertEqual(rc, 0)
        self.assertTrue(reserved["ok"])
        rc, committed = run("commit", "--id", reserved["id"], "--usage", '{"total_tokens": 7}')
        self.assertEqual(rc, 0)
        self.assertEqual(committed["call"]["cost_source"], "reserved_conservative")
        self.assertEqual(committed["status"]["spent_cny"], 0.6)
        rc, status = run("status")
        self.assertEqual(rc, 0)
        self.assertEqual(status["status"]["n_calls"], 1)
        rc, rejected = run("reserve", "--est-cny", "20", "--model", "test-model",
                           "--input-audio-s", "0", "--output-audio-s", "0", "--note", "超限")
        self.assertEqual(rc, 2)
        self.assertEqual(rejected["error"], "budget_exceeded")


class SessionPollStateTest(unittest.TestCase):
    def test_transient_idle_and_local_listening_are_not_terminal(self):
        import p108_cloud_physical as cloud

        for state in ("IDLE", "LOCAL_LISTENING", "PRIVACY", None):
            for active_seen in (False, True):
                with self.subTest(state=state, active_seen=active_seen):
                    decision = cloud.classify_session_poll({"state": state, "playing": False}, active_seen, False)
                    self.assertNotEqual(decision, "explicit_terminal")
                    self.assertEqual(decision, "not_established" if not active_seen else "transient_idle")

    def test_active_and_playing_states_never_use_idle_fallback(self):
        import p108_cloud_physical as cloud

        for state in ("WAKE_DETECTED", "CONNECTING", "LISTENING", "THINKING", "FOLLOW_UP", "DISCONNECTING"):
            with self.subTest(state=state):
                self.assertEqual(cloud.classify_session_poll({"state": state}, True, False), "active")
        self.assertEqual(cloud.classify_session_poll({"state": "SPEAKING", "playing": True}, True, False), "playing")
        self.assertEqual(cloud.classify_session_poll({"state": "LOCAL_LISTENING", "playing": True}, True, False), "playing")

    def test_only_explicit_terminal_event_can_finish_idle_candidate(self):
        import p108_cloud_physical as cloud

        self.assertEqual(cloud.classify_session_poll(
            {"state": "LOCAL_LISTENING", "playing": False}, True, True), "explicit_terminal")
        self.assertEqual(cloud.classify_session_poll(
            {"state": "IDLE", "playing": False}, True, True), "explicit_terminal")
        self.assertNotEqual(cloud.classify_session_poll(
            {"state": "SPEAKING", "playing": True}, True, True), "explicit_terminal")


class P108PreflightTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    @staticmethod
    def fake_dbg(flag_values, failed_commands=()):
        cfg = {
            "ok": True, "configured": True, "model": "qwen-audio-3.1-realtime-flash",
            "voice": "longanqian_v3.1", "turn_detection": "smart_turn_v2",
            "vad_silence_ms": 600, "tools": False, "memory": True,
            "max_turns": 1, "max_session_sec": 60, "reconnect_max": 0,
            "wake": {"privacy": True},
        }
        state = {"audio_test": True, "inject_only": False, "privacy": True}

        def reply(_adb, _serial, command, _wait=30):
            if command == "voice cfg":
                return dict(cfg)
            if command == "voice state":
                return {"session": dict(state)}
            if command == "voice memorytest":
                return {"ok": True, "memory_test": False, "sandbox": False, "effective": False}
            if command in flag_values:
                value = flag_values[command]
                return {"ok": True} if value is Ellipsis else {"ok": True, "enabled": value}
            if command == "capture kwsinput on":
                return {"ok": True, "active": True}
            if command == "capture kwsinput off":
                return {"ok": True, "active": False}
            return {"ok": command not in failed_commands}

        return reply

    def run_configure(self, cloud, flag_values, failed_commands=()):
        with mock.patch.multiple(cloud, MODEL="qwen-audio-3.1-realtime-flash",
                                 VOICE="longanqian_v3.1", VAD_MODE="smart_turn_v2"), \
                mock.patch.object(cloud, "dbg", self.fake_dbg(flag_values, failed_commands)):
            return cloud.configure("fake-adb", "fake-serial")

    def test_configure_reports_each_prompt_flag_and_rejects_every_bad_combination(self):
        import p108_cloud_physical as cloud

        good = {"voice promptminimal": True, "voice promptfixed": True, "voice wakehint": False}
        cases = (
            ("all_good", {}, True),
            ("minimal_false", {"voice promptminimal": False}, False),
            ("fixed_false", {"voice promptfixed": False}, False),
            ("fixed_missing", {"voice promptfixed": Ellipsis}, False),
            ("wakehint_true", {"voice wakehint": True}, False),
        )
        for name, changed, expected in cases:
            with self.subTest(name=name):
                values = dict(good, **changed)
                result = self.run_configure(cloud, values)
                self.assertEqual(result["checks"]["fixed_prompt"], expected)
                self.assertEqual(result["ok"], expected)
                for key, command in (("minimal", "voice promptminimal"),
                                     ("fixed", "voice promptfixed"),
                                     ("wake_hint", "voice wakehint")):
                    row = result["prompt_flags"][key]
                    self.assertEqual(row["actual"], values[command] if values[command] is not Ellipsis else None)
                    self.assertEqual(row["expected"], good[command])
                    self.assertIs(row["pass"], row["actual"] is row["expected"])
                    self.assertIn("raw", row)

    def test_configure_does_not_hide_failed_writes_and_preserves_raw_memory_value(self):
        import p108_cloud_physical as cloud

        flags = {"voice promptminimal": True, "voice promptfixed": True, "voice wakehint": False}
        result = self.run_configure(cloud, flags, {"voice promptfixed on"})
        self.assertFalse(result["checks"]["write_replies_ok"])
        self.assertFalse(result["ok"])
        self.assertIs(result["memory_write_guard"]["raw_global_memory_enabled"], True)
        self.assertIs(result["memory_write_guard"]["effective_write_protected"], True)
        self.assertIs(result["search_guard"]["effective_search_enabled"], False)

    def test_preflight_is_repeatable_restores_in_finally_and_never_touches_real_run_path(self):
        import p108_cloud_physical as cloud

        configured = []
        restored = []
        run_started = self.root / "run_started.json"
        preflight_out = self.root / "preflight"
        snapshot = {"cfg": {}, "state": {}, "capture": {}, "debug_flags": {}, "memorytest": {}}

        def fake_configure(_adb, _serial, model=None, voice=None, vad=None):
            configured.append((model, voice, vad))
            return {"ok": True, "checks": {"fixed_prompt": True}, "cfg": {}, "state": {}}

        def forbidden(*_args, **_kwargs):
            raise AssertionError("preflight 禁止进入真实矩阵/预留/素材/扬声器/运行路径")

        with mock.patch.multiple(cloud, PREFLIGHT_OUT=preflight_out,
                                 RUN_STARTED=run_started), \
                mock.patch.object(cloud, "require_target", return_value=("fake-adb", "fake-serial")), \
                mock.patch.object(cloud.p5, "ensure_app"), \
                mock.patch.object(cloud, "snapshot", return_value=snapshot), \
                mock.patch.object(cloud, "configure", side_effect=fake_configure), \
                mock.patch.object(cloud, "restore_preflight",
                                  side_effect=lambda _adb, _serial, snap: restored.append(snap) or {"ok": True}), \
                mock.patch.object(cloud, "reservation", forbidden), \
                mock.patch.object(cloud, "prepare_source", forbidden), \
                mock.patch.object(cloud, "speaker", forbidden), \
                mock.patch.object(cloud, "cmd_prepare", forbidden), \
                mock.patch.object(cloud, "cmd_run", forbidden), \
                mock.patch.object(cloud, "cmd_matrix", forbidden), \
                mock.patch.object(cloud.xc, "mina", forbidden), \
                redirect_stdout(io.StringIO()):
            self.assertEqual(cloud.cmd_preflight(), 0)
            self.assertEqual(cloud.cmd_preflight(), 0)

        expected = [(row["model"], row["voice"], row["vad"]) for row in cloud.MATRIX_CONFIGS]
        self.assertEqual(configured, expected * 2)
        self.assertEqual(len(restored), 2)
        self.assertFalse(run_started.exists())
        summary = json.loads((preflight_out / "summary.json").read_text(encoding="utf-8"))
        self.assertTrue(summary["ok"])
        self.assertEqual(summary["cloud_calls"], 0)
        self.assertEqual(summary["real_sessions"], 0)
        self.assertEqual(summary["physical_playback"], 0)

        restored.clear()
        with mock.patch.object(cloud, "require_target", return_value=("fake-adb", "fake-serial")), \
                mock.patch.object(cloud.p5, "ensure_app"), \
                mock.patch.object(cloud, "snapshot", return_value=snapshot), \
                mock.patch.object(cloud, "configure", side_effect=RuntimeError("fake configure failure")), \
                mock.patch.object(cloud, "restore_preflight",
                                  side_effect=lambda _adb, _serial, snap: restored.append(snap) or {"ok": True}), \
                redirect_stdout(io.StringIO()):
            self.assertEqual(cloud.cmd_preflight("c1"), 2)
        self.assertEqual(len(restored), 1)

    def test_c2_second_session_decision_requires_failed_default_and_complete_uplink(self):
        import p108_cloud_physical as cloud

        failed = {"pass_preliminary": False, "turn_count": 0}
        self.assertEqual(cloud.c2_second_decision(failed, {
            "complete_question_up": True, "t11_observed": False,
        })["action"], "allow_single_silence_variant")
        self.assertEqual(cloud.c2_second_decision({"pass_preliminary": True}, {
            "complete_question_up": True, "t11_observed": False,
        })["action"], "stop_default_success")
        self.assertEqual(cloud.c2_second_decision(failed, {
            "complete_question_up": True, "t11_observed": False, "local_debug_stop_before_t11": True,
        })["action"], "stop_local_chain")
        self.assertEqual(cloud.c2_second_decision(failed, {
            "complete_question_up": False, "t11_observed": False,
        })["action"], "stop_local_chain")
        self.assertEqual(cloud.c2_second_decision(failed, {
            "complete_question_up": None, "t11_observed": False,
        })["action"], "stop_local_chain")
        self.assertEqual(cloud.c2_second_decision({"pass_preliminary": False, "turn_count": 1}, {
            "complete_question_up": True, "t11_observed": True,
        })["action"], "stop_not_cloud_vad_candidate")

    def test_c2_silence_override_is_explicit_and_single_valued(self):
        import p108_cloud_physical as cloud

        flags = {"voice promptminimal": True, "voice promptfixed": True, "voice wakehint": False}
        base_reply = self.fake_dbg(flags)

        def reply(adb, serial, command, wait=30):
            if command == "voice cfg":
                result = base_reply(adb, serial, command, wait)
                result["vad_silence_ms"] = 1200
                result["turn_detection"] = "server_vad"
                return result
            return base_reply(adb, serial, command, wait)

        with mock.patch.multiple(cloud, MODEL="qwen-audio-3.1-realtime-flash",
                                 VOICE="longanqian_v3.1", VAD_MODE="server_vad",
                                 VAD_SILENCE_MS=1200), \
                mock.patch.object(cloud, "dbg", side_effect=reply):
            result = cloud.configure("fake-adb", "fake-serial")
        self.assertIn("cfg vad_silence_ms 1200", result["commands"])
        self.assertTrue(result["checks"]["production_vad_silence"])
        self.assertTrue(result["ok"])
        with mock.patch.object(cloud, "VAD_SILENCE_MS", 100):
            with self.assertRaisesRegex(RuntimeError, "vad_silence_ms"):
                cloud.configure("fake-adb", "fake-serial")

    def test_restore_does_not_write_unsupported_vad_silence_key(self):
        import p108_cloud_physical as cloud

        cfg = {"model": "auto", "voice": "Tina", "turn_detection": "auto", "tools": True,
               "memory": True, "max_turns": 30, "max_session_sec": 900, "reconnect_max": 3,
               "vad_silence_ms": 600}
        session = {"audio_test": False, "inject_only": False, "privacy": False,
                   "memory_test": False, "vad_silence_ms": 600}
        flags = {"voice promptminimal": {"enabled": False}, "voice promptfixed": {"enabled": False},
                 "voice wakehint": {"enabled": True}}

        def reply(adb, serial, command, wait=30):
            if command == "voice cfg":
                return dict(cfg)
            if command == "voice state":
                return {"session": dict(session)}
            if command == "capture state":
                return {"enabled": True, "full_diagnostics": False}
            if command == "voice memorytest":
                return {"ok": True, "memory_test": False}
            if command in flags:
                return {"ok": True, "enabled": flags[command]["enabled"]}
            return {"ok": True}

        with mock.patch.object(cloud, "dbg", side_effect=reply):
            result = cloud.restore_preflight("fake-adb", "fake-serial", {
                "cfg": cfg, "state": session, "debug_flags": flags,
                "capture": {"enabled": True, "full_diagnostics": False}})
        self.assertNotIn("cfg vad_silence_ms 600", result["commands"])
        self.assertTrue(result["checks"]["vad_silence_preserved"])
        self.assertTrue(result["ok"], result["checks"])

    def test_preflight_cli_defaults_to_all_configs(self):
        import p108_cloud_physical as cloud

        with mock.patch.object(cloud, "cmd_preflight", return_value=0) as preflight:
            self.assertEqual(cloud.main(["preflight"]), 0)
        preflight.assert_called_once_with("all")


class ConversationDriverTest(unittest.TestCase):
    def test_five_session_twenty_one_clip_mapping_and_c_targets(self):
        import p108_conversation as conv

        rows = conv.step_specs()
        self.assertEqual(len(rows), 21)
        self.assertEqual({name: sum(row["scenario"] == name for row in rows)
                          for name in conv.SCENARIOS}, {"bc": 7, "d": 4, "e": 2, "f": 7, "h": 1})
        self.assertEqual([row["target_delay_ms"] for row in rows if row["label"].startswith("C_")],
                         [0, 200, 500, 1000, 2000])
        self.assertFalse(any(row["scenario"] == "g" for row in rows))
        self.assertEqual(sum(row["trigger"] == "direct_hot" for row in rows), 1)

    def test_offline_prepare_verifies_exact_inserted_zero_samples_without_device(self):
        import array
        import p108_conversation as conv

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            materials = root / "materials"

            def fake_synth(definition, path):
                samples = array.array("h", [1000] * (1600 + len(definition["id"]) * 10))
                conv.write_pcm(path, samples)
                return {"source_type": "fake_offline_test"}

            with mock.patch.object(conv.dataset, "synth", side_effect=fake_synth), \
                    mock.patch.object(conv, "require_target", side_effect=AssertionError("prepare禁止访问设备")), \
                    mock.patch.object(conv.xc, "mina", side_effect=AssertionError("prepare禁止访问音箱")):
                manifest = conv.prepare_materials(materials, root / "manifest.json")

            self.assertEqual(manifest["count"], 21)
            self.assertEqual(manifest["G_status"], "NOT TESTED（用户明确不做20轮）")
            for row in (row for row in manifest["rows"] if row["scenario"] == "d"):
                pause = row["pause"]
                self.assertEqual(pause["inserted_silence_samples"], 16 * pause["inserted_silence_ms"])
                samples = conv.read_pcm(Path(row["path"]))
                start = pause["pause_start_sample_in_full"]
                self.assertTrue(all(value == 0 for value in samples[start:start + pause["inserted_silence_samples"]]))
                self.assertEqual("".join(part["text"] for part in pause["question_parts"]), row["reference_text"])

    def test_capture_ended_at_is_explicit_but_old_or_open_session_is_not_terminal(self):
        import p108_conversation as conv

        old = {"sessions": [{"id": "s1", "ended_at": 100}]}
        open_new = {"sessions": [{"id": "s2", "started_at": 110, "ended_at": 0}]}
        ended_new = {"sessions": [{"id": "s2", "started_at": 110, "ended_at": 120, "data_class": "real"}]}
        self.assertFalse(conv.explicit_capture_terminal(old, {"s1"})[0])
        self.assertFalse(conv.explicit_capture_terminal(open_new, {"s1"})[0])
        terminal, evidence = conv.explicit_capture_terminal(ended_new, {"s1"})
        self.assertTrue(terminal)
        self.assertEqual(evidence[0]["source"], "capture_export_explicit_ended_at")

    def test_fix_validation_scope_and_production_defect_stop_helpers(self):
        import p108_conversation as conv

        self.assertTrue(conv.stable_preflight_ok({"state": "IDLE", "interrupt_mode": "stable",
                                                  "audio_profile": "natural_mic", "half_duplex": False}))
        self.assertFalse(conv.stable_preflight_ok({"state": "SPEAKING", "interrupt_mode": "stable",
                                                   "audio_profile": "natural_mic", "half_duplex": False}))
        self.assertFalse(conv.stable_preflight_ok({"state": "IDLE", "interrupt_mode": "natural",
                                                   "audio_profile": "natural_mic", "half_duplex": False}))
        self.assertFalse(conv.kws_once_closed_without_session({"saved": True, "reason": "accepted_hit"}))
        self.assertFalse(conv.kws_once_closed_without_session({"saved": False, "reason": "max_duration"}))
        self.assertTrue(conv.kws_once_closed_without_session({"saved": True, "reason": "max_duration"}))
        self.assertIsNone(conv.production_defect_poll_class({"quiet_mode": True}, expects_quiet=True, enabled=True))
        self.assertIsNone(conv.production_defect_poll_class({"quiet_mode": True}, expects_quiet=False, enabled=False))
        self.assertEqual(conv.production_defect_poll_class({"quiet_mode": True}, expects_quiet=False, enabled=True),
                         "production_defect_unexpected_quiet")
        self.assertIsNone(conv.extra_turn_defect(1, 0, enabled=True))
        self.assertIsNone(conv.extra_turn_defect(2, 0, enabled=False))
        self.assertEqual(conv.extra_turn_defect(2, 0, enabled=True),
                         "production_defect_extra_or_self_voice_turn")

        import p108_fix_validation as validation
        self.assertEqual(validation.SELECTED, ("bc", "d", "f"))
        self.assertEqual(validation.CAP_CNY, 2.80)
        self.assertEqual(validation.MAX_REAL_SESSIONS, 4)
        self.assertEqual(sum(len(validation.conv.scenario_rows(name)) for name in validation.SELECTED), 18)
        with self.assertRaisesRegex(RuntimeError, "只允许"):
            validation.run("e")

    def test_transient_idle_is_not_answer_boundary(self):
        import p108_conversation as conv

        self.assertFalse(conv.answer_boundary({"state": "LOCAL_LISTENING", "turns": 2}, 1))
        self.assertFalse(conv.answer_boundary({"state": "IDLE", "turns": 2}, 1))
        self.assertFalse(conv.answer_boundary({"state": "FOLLOW_UP", "turns": 2, "playing": True}, 1))
        self.assertFalse(conv.answer_boundary({"state": "FOLLOW_UP", "turns": 1, "playing": False,
                                               "follow_up_start": 100}, 1))
        self.assertTrue(conv.answer_boundary({"state": "FOLLOW_UP", "turns": 2, "playing": False,
                                              "follow_up_awaiting_playback": False, "follow_up_start": 100}, 1))

    def test_c_command_timestamp_cannot_fake_zero_and_missing_onset_is_unknown(self):
        import p108_conversation as conv

        not_met = conv.timing_result(0, 743.2)
        self.assertTrue(not_met["timing_not_met"])
        self.assertEqual(not_met["timing_status"], "timing_not_met")
        unknown = conv.timing_result(0, None)
        self.assertEqual(unknown["timing_status"], "unknown")
        self.assertFalse(unknown["timing_not_met"])
        self.assertEqual(conv.timing_result(200, 210)["tolerance_ms"], 300)
        self.assertEqual(conv.timing_result(0, 400)["tolerance_ms"], 500)

    def test_turn_alignment_preserves_missing_and_extra_turns(self):
        import p108_conversation as conv

        steps = [conv.step_spec("a", "bc", "a", "你是谁", "x"),
                 conv.step_spec("b", "bc", "b", "为什么", "y")]
        turns = [{"payload": {"user_text": "我是朵朵"}},
                 {"payload": {"user_text": "为什么？"}}]
        mapping, extra = conv.align_turns(steps, turns)
        self.assertEqual(mapping, {"b": 1})
        self.assertEqual(extra, [0])

    def test_subtask_cap_and_parallel_reservation_guard(self):
        import p108_conversation as conv

        base = {"spent_cny": 1.207271, "reserved_cny": 0.0, "active_reservations": 0}
        conv.budget_guard(base, 1.207271)
        conv.budget_guard({**base, "spent_cny": 4.707271}, 1.207271)
        with self.assertRaisesRegex(RuntimeError, "4.20"):
            conv.budget_guard({**base, "spent_cny": 4.707272}, 1.207271)
        with self.assertRaisesRegex(RuntimeError, "活动预留"):
            conv.budget_guard({**base, "reserved_cny": 0.1, "active_reservations": 1}, 1.207271)


if __name__ == "__main__":
    unittest.main()
