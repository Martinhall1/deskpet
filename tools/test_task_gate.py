#!/usr/bin/env python3
# -*- coding: utf-8 -*-
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

import dev
from task_gate import GateError, TaskGate


class TaskGateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="task-gate-test-")
        self.root = Path(self.tmp.name)
        (self.root / "task_contracts").mkdir()
        (self.root / "prod.txt").write_text("broken", encoding="utf-8")
        (self.root / "config.txt").write_text("stable", encoding="utf-8")
        (self.root / "test_driver.py").write_text(
            "from pathlib import Path\n"
            "import sys\n"
            "target = sys.argv[1] if len(sys.argv) > 1 else 'prod.txt'\n"
            "if Path(target).read_text(encoding='utf-8') == 'broken':\n"
            "    print('EXPECTED_RED: write window leaked')\n"
            "    sys.exit(1)\n"
            "print('green')\n",
            encoding="utf-8",
        )
        (self.root / "physical.py").write_text("print('physical ok')\n", encoding="utf-8")
        self.contract_path = self.root / "task_contracts" / "WF-1.attempt-1.json"
        self.contract_path.write_text(json.dumps(self.contract()), encoding="utf-8")
        self.gate = TaskGate(self.root)

    def tearDown(self):
        self.tmp.cleanup()

    def contract(self, task_id="WF-1"):
        return {
            "task_id": task_id,
            "attempt": 1,
            "user_problem": "播放起音可能进入上行",
            "observable_goal": "首次 write 前阻断上行",
            "non_goals": ["不改变 natural"],
            "current_evidence": "已有静态证据，尚无确定性红测",
            "hypothesis": "isPlaying 置位过晚",
            "allowed_changes": ["prod.txt"],
            "fixed_config": {"audio_mode": "stable", "cloud_calls": False},
            "fixed_config_paths": ["config.txt"],
            "acceptance": {
                "command": ["{python}", "test_driver.py"],
                "red_pattern": "EXPECTED_RED: write window leaked",
                "test_paths": ["test_driver.py"],
                "regression_commands": [],
                "physical_command": ["{python}", "physical.py"],
                "final_command": ["{python}", "physical.py"],
            },
            "requires": {},
            "evidence_root": f"tools/output/task_gate/{task_id}/attempt-1",
            "restore": "恢复测试文件",
            "budget": {"cloud_calls": False, "cap_cny": 0},
        }

    def start(self):
        return self.gate.start("WF-1", 1)

    def red(self):
        if not self.gate._state_path("WF-1", 1).exists():
            self.start()
        if self.gate.verdict("WF-1", 1)["state"] == "DEFINED":
            return self.gate.run_phase("WF-1", 1, "red")
        return self.gate.verdict("WF-1", 1)

    def local(self):
        self.red()
        (self.root / "prod.txt").write_text("fixed", encoding="utf-8")
        return self.gate.run_phase("WF-1", 1, "local")

    def assertCode(self, expected, fn, *args):
        with self.assertRaises(GateError) as ctx:
            fn(*args)
        self.assertEqual(ctx.exception.code, expected)
        return ctx.exception

    def test_start_is_defined_and_duplicate_attempt_is_rejected(self):
        verdict = self.start()
        self.assertEqual(verdict["state"], "DEFINED")
        self.assertEqual(verdict["verdict"], "NOT_TESTED")
        self.assertEqual(verdict["reasons"], ["red_reproduction_not_recorded"])
        self.assertCode("duplicate_attempt", self.gate.start, "WF-1", 1)

    def test_local_without_red_and_manual_pass_are_rejected(self):
        self.start()
        self.assertCode("red_required", self.gate.run_phase, "WF-1", 1, "local")
        self.assertCode("invalid_phase", self.gate.run_phase, "WF-1", 1, "manual_pass")

    def test_contract_without_acceptance_command_is_rejected_at_start(self):
        contract = self.contract()
        del contract["acceptance"]["command"]
        self.contract_path.write_text(json.dumps(contract), encoding="utf-8")
        self.assertCode("invalid_contract", self.gate.start, "WF-1", 1)

    def test_red_requires_real_failure_and_expected_mechanism(self):
        self.start()
        (self.root / "test_driver.py").write_text("print('green')\n", encoding="utf-8")
        self.assertCode("red_not_reproduced", self.gate.run_phase, "WF-1", 1, "red")
        self.assertEqual(self.gate.verdict("WF-1", 1)["state"], "DEFINED")

    def test_red_then_local_and_physical_transitions_execute_commands(self):
        self.assertEqual(self.red()["state"], "REPRODUCED")
        self.assertEqual(self.local()["state"], "LOCAL_PASS")
        self.assertEqual(self.gate.run_phase("WF-1", 1, "physical")["state"], "PHYSICAL_PASS")
        self.assertEqual(self.gate.run_phase("WF-1", 1, "final")["state"], "ACCEPTED")
        events = self.gate.verdict("WF-1", 1)["events"]
        self.assertEqual([event["phase"] for event in events], ["red", "local", "physical", "final"])
        self.assertTrue(all(Path(event["stdout_path"]).is_file() for event in events))

    def test_acceptance_test_change_after_red_invalidates_attempt(self):
        self.red()
        (self.root / "prod.txt").write_text("fixed", encoding="utf-8")
        (self.root / "test_driver.py").write_text("print('always green')\n", encoding="utf-8")
        self.assertCode("acceptance_changed", self.gate.run_phase, "WF-1", 1, "local")

    def test_production_change_before_red_is_rejected(self):
        self.start()
        (self.root / "prod.txt").write_text("changed before red", encoding="utf-8")
        self.assertCode("change_before_red", self.gate.run_phase, "WF-1", 1, "red")

    def test_code_config_and_contract_changes_invalidate_later_pass(self):
        self.local()
        (self.root / "prod.txt").write_text("changed after pass", encoding="utf-8")
        self.assertEqual(self.gate.verdict("WF-1", 1)["reasons"], ["evidence_stale_new_attempt_required"])

        other = TaskGate(self.root)
        (self.root / "prod.txt").write_text("fixed", encoding="utf-8")
        (self.root / "config.txt").write_text("changed", encoding="utf-8")
        self.assertEqual(other.verdict("WF-1", 1)["reasons"], ["evidence_stale_new_attempt_required"])

        (self.root / "config.txt").write_text("stable", encoding="utf-8")
        contract = self.contract()
        contract["hypothesis"] = "改写契约"
        self.contract_path.write_text(json.dumps(contract), encoding="utf-8")
        self.assertEqual(other.verdict("WF-1", 1)["reasons"], ["contract_changed_new_attempt_required"])

    def test_three_failed_fix_attempts_block_without_erasing_failures(self):
        self.red()
        for expected in (1, 2):
            with self.assertRaises(GateError) as ctx:
                self.gate.run_phase("WF-1", 1, "local")
            self.assertEqual(ctx.exception.code, "local_failed")
            self.assertEqual(self.gate.verdict("WF-1", 1)["consecutive_failures"], expected)
        self.assertCode("hypothesis_blocked", self.gate.run_phase, "WF-1", 1, "local")
        verdict = self.gate.verdict("WF-1", 1)
        self.assertEqual(verdict["state"], "BLOCKED")
        self.assertEqual(verdict["consecutive_failures"], 3)
        self.assertEqual(len(verdict["events"]), 4)

    def test_cloud_requires_local_pass_prerequisite_and_budget(self):
        self.start()
        self.assertCode("local_pass_required", self.gate.authorize, "WF-1", 1, "cloud")
        self.local()
        self.assertCode("cloud_not_authorized", self.gate.authorize, "WF-1", 1, "cloud")

        contract = self.contract()
        contract["budget"] = {"cloud_calls": True, "cap_cny": 1.4}
        contract["fixed_config"]["cloud_calls"] = True
        contract["requires"] = {"WF-4": {"attempt": 1, "state": "PHYSICAL_PASS"}}
        self.contract_path.write_text(json.dumps(contract), encoding="utf-8")
        self.assertCode("contract_changed_new_attempt_required", self.gate.authorize, "WF-1", 1, "cloud")

    def test_build_and_device_authorization_follow_state(self):
        self.start()
        self.assertTrue(self.gate.authorize("WF-1", 1, "build")["allowed"])
        self.assertCode("local_pass_required", self.gate.authorize, "WF-1", 1, "device")
        self.red()
        self.assertTrue(self.gate.authorize("WF-1", 1, "build")["allowed"])
        self.assertCode("local_pass_required", self.gate.authorize, "WF-1", 1, "device")
        self.local()
        self.assertTrue(self.gate.authorize("WF-1", 1, "device")["allowed"])

    def test_cloud_prerequisite_must_be_physical_and_fresh(self):
        for task_id, prod in (("WF-4", "prod4.txt"), ("WF-5", "prod5.txt")):
            (self.root / prod).write_text("broken", encoding="utf-8")
            contract = self.contract(task_id)
            contract["allowed_changes"] = [prod]
            contract["acceptance"]["command"] = ["{python}", "test_driver.py", prod]
            if task_id == "WF-5":
                contract["budget"] = {"cloud_calls": True, "cap_cny": 1.4}
                contract["fixed_config"]["cloud_calls"] = True
                contract["requires"] = {"WF-4": {"attempt": 1, "state": "PHYSICAL_PASS"}}
            path = self.root / "task_contracts" / f"{task_id}.attempt-1.json"
            path.write_text(json.dumps(contract), encoding="utf-8")
            self.gate.start(task_id, 1)
            self.gate.run_phase(task_id, 1, "red")
            (self.root / prod).write_text("fixed", encoding="utf-8")
            self.gate.run_phase(task_id, 1, "local")
            if task_id == "WF-4":
                self.gate.run_phase(task_id, 1, "physical")
        self.assertTrue(self.gate.authorize("WF-5", 1, "cloud")["allowed"])
        (self.root / "prod4.txt").write_text("changed after physical pass", encoding="utf-8")
        self.assertCode("prerequisite_not_met", self.gate.authorize, "WF-5", 1, "cloud")


class TaskGateEntryTest(unittest.TestCase):
    def test_cloud_environment_requires_gate_context(self):
        with tempfile.TemporaryDirectory(prefix="task-gate-env-") as tmp:
            gate = TaskGate(Path(tmp))
            with patch.dict(os.environ, {}, clear=True):
                with self.assertRaises(GateError) as ctx:
                    gate.authorize_from_env("cloud")
            self.assertEqual(ctx.exception.code, "gate_context_required")

    def test_dev_build_without_task_is_blocked_before_compilation(self):
        output = io.StringIO()
        with patch.dict(os.environ, {}, clear=True):
            with patch("dev.source_digest", side_effect=AssertionError("compilation path reached")):
                with patch.object(sys, "argv", ["dev.py", "build"]), redirect_stdout(output):
                    rc = dev.main()
        self.assertEqual(rc, 3)
        self.assertIn("gate_context_required", output.getvalue())

    def test_dev_gate_command_delegates_all_arguments(self):
        with patch("dev.task_gate_main", return_value=0) as delegated:
            with patch.object(sys, "argv", ["dev.py", "gate", "start", "WF-1", "--attempt", "1"]):
                self.assertEqual(dev.main(), 0)
        delegated.assert_called_once_with(["start", "WF-1", "--attempt", "1"])

    def test_real_conversation_entry_rejects_direct_cloud_run(self):
        phase108 = Path(dev.ROOT) / "tools" / "phase108"
        sys.path.insert(0, str(phase108))
        try:
            import p108_conversation as conversation
            with patch.dict(os.environ, {}, clear=True):
                with self.assertRaises(GateError) as ctx:
                    conversation.cmd_run("bc")
            self.assertEqual(ctx.exception.code, "gate_context_required")
        finally:
            sys.path.remove(str(phase108))


if __name__ == "__main__":
    unittest.main()
