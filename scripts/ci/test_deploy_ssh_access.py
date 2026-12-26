"""LLD-0233: 가짜 aws와 curl로 배포용 IP 목록을 열고 닫는 동작을 확인한다. AWS에 접속하지 않는다."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("deploy_ssh_access", Path(__file__).with_name("deploy-ssh-access.py"))
access = importlib.util.module_from_spec(spec)
spec.loader.exec_module(access)

LIST_ID = "pl-0123456789abcdef0"
# 실제 EC2처럼 수정 중에는 다음 수정을 거절하고, 현재 버전이 틀리면 거절하고, 적용이 끝나야 버전을 올린다.
FAKE_AWS = f"""#!{sys.executable}
import argparse, json, os, pathlib, sys
path = pathlib.Path(os.environ["FAKE_STATE"])
state = json.loads(path.read_text())
parser = argparse.ArgumentParser(allow_abbrev=False)
parser.add_argument("service", choices=["ec2"])
parser.add_argument("operation")
parser.add_argument("--output", choices=["json"])
operation = sys.argv[2]
if operation == "describe-managed-prefix-lists":
    parser.add_argument("--prefix-list-ids", nargs="+", required=True)
else:
    parser.add_argument("--prefix-list-id", required=True)
if operation == "get-managed-prefix-list-entries":
    parser.add_argument("--target-version", type=int)
if operation == "modify-managed-prefix-list":
    parser.add_argument("--current-version", type=int, required=True)
    parser.add_argument("--add-entries", nargs="+", default=[])
    parser.add_argument("--remove-entries", nargs="+", default=[])
args = parser.parse_args()
state["calls"].append(operation)
output = {{}}
if operation == "describe-managed-prefix-lists":
    if state["stale"] > 0:
        state["stale"] -= 1
        output = {{"PrefixLists": [{{"State": "modify-complete", "Version": state["version"]}}]}}
    else:
        if state["pending"] is not None:
            state["polls"] -= 1
            if state["polls"] <= 0:
                state.update(entries=state["pending"], pending=None, state="modify-complete",
                             version=state["version"] + 1)
                if state["fail_apply"]:
                    state.update(state="modify-failed", version=state["version"] - 1)
        output = {{"PrefixLists": [{{"State": state["state"], "Version": state["version"]}}]}}
elif operation == "get-managed-prefix-list-entries":
    assert args.target_version == state["version"]
    output = {{"Entries": [{{"Cidr": cidr}} for cidr in state["entries"]]}}
elif operation == "modify-managed-prefix-list":
    if state["pending"] is not None or args.current_version != state["version"] or state["reject"]:
        path.write_text(json.dumps(state))
        sys.exit("IncorrectState")
    removed = [entry.removeprefix("Cidr=") for entry in args.remove_entries]
    added = [entry.split(",")[0].removeprefix("Cidr=") for entry in args.add_entries]
    assert set(removed) <= set(state["entries"])
    entries = [cidr for cidr in state["entries"] if cidr not in removed] + added
    assert len(entries) <= 5
    state.update(pending=entries, polls=3, state="modify-in-progress", stale=state["stale_after_modify"])
else:
    sys.exit("unknown operation")
path.write_text(json.dumps(state))
print(json.dumps(output))
"""


class DeploySshAccessTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.state_file = root / "state.json"
        for name, body in (("aws", FAKE_AWS), ("curl", '#!/bin/sh\nprintf "%s\\n" "$FAKE_IP"\n')):
            (root / name).write_text(body)
            (root / name).chmod(0o755)
        self.enterContext(mock.patch.dict(os.environ, {
            "PATH": f"{root}:{os.environ['PATH']}", "FAKE_STATE": str(self.state_file),
            "FAKE_IP": "20.1.2.3", "PREFIX_LIST_ID": LIST_ID}))
        self.enterContext(mock.patch.object(access.time, "sleep"))
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.set_state()

    def set_state(self, **overrides):
        state = {"state": "create-complete", "version": 1, "entries": [], "pending": None, "polls": 0,
                 "stale": 0, "stale_after_modify": 0, "fail_apply": False, "reject": False, "calls": []}
        self.state_file.write_text(json.dumps(state | overrides))

    def state(self):
        return json.loads(self.state_file.read_text())

    def test_open_adds_only_runner_ip_and_close_removes_it(self):
        access.main(["open"])
        self.assertEqual(self.state()["entries"], ["20.1.2.3/32"])
        self.assertEqual(self.state()["state"], "modify-complete")  # 적용이 끝난 뒤에 돌아온다
        access.main(["close"])
        self.assertEqual(self.state()["entries"], [])
        self.assertIsNone(self.state()["pending"])

    def test_open_clears_leftovers_even_when_list_is_full(self):
        self.set_state(entries=["20.1.2.3/32"] + [f"20.0.0.{n}/32" for n in range(4)], version=7)
        access.main(["open"])
        self.assertEqual(self.state()["entries"], ["20.1.2.3/32"])

    def test_waits_for_modification_already_in_progress(self):
        for command, expected in (("open", ["20.1.2.3/32"]), ("close", [])):
            with self.subTest(command=command):
                self.set_state(state="modify-in-progress", pending=["20.9.9.9/32"], polls=4)
                access.main([command])
                self.assertEqual(self.state()["entries"], expected)

    def test_stale_read_after_modify_is_not_treated_as_applied(self):
        self.set_state(stale_after_modify=2)
        access.main(["open"])
        self.assertEqual(self.state()["entries"], ["20.1.2.3/32"])

    def test_invalid_ip_is_never_added(self):
        for value in ("", "20.1.2.3/0", "0.0.0.0", "10.0.0.5", "2001:db8::1", "20.1.2.3,Cidr=0.0.0.0/0", "<html>"):
            with self.subTest(value=value), mock.patch.dict(os.environ, FAKE_IP=value):
                self.set_state()
                with self.assertRaises(SystemExit) as raised:
                    access.main(["open"])
                self.assertTrue(raised.exception.code)
                self.assertNotIn("modify-managed-prefix-list", self.state()["calls"])

    def test_close_succeeds_when_open_failed(self):
        self.set_state(reject=True)
        with self.assertRaises(SystemExit):
            access.main(["open"])
        access.main(["close"])
        self.assertEqual(self.state()["entries"], [])

    def test_failures_are_reported(self):
        for overrides in ({"reject": True}, {"fail_apply": True},
                          {"state": "modify-in-progress", "pending": [], "polls": 10_000}):
            with self.subTest(overrides=overrides):
                self.set_state(entries=["20.9.9.9/32"], **overrides)
                with self.assertRaises(SystemExit) as raised:
                    access.main(["close"])
                self.assertTrue(raised.exception.code)

    def test_rejects_bad_arguments(self):
        with self.assertRaises(SystemExit):
            access.main(["remove"])
        for value in ("", "sg-0123", LIST_ID + " --x"):
            with mock.patch.dict(os.environ, PREFIX_LIST_ID=value), self.assertRaises(SystemExit):
                access.main(["close"])
        self.assertEqual(self.state()["calls"], [])

    def test_workflow_opens_before_deploy_and_always_closes_right_after(self):
        workflow = (ROOT / ".github/workflows/deploy-prod.yml").read_text()
        steps = re.split(r"\n      - ", workflow)
        index = next(i for i, step in enumerate(steps) if "id: deploy\n" in step)
        self.assertIn("deploy-ssh-access.py open", steps[index - 1])
        self.assertIn("aws-actions/configure-aws-credentials@", steps[index - 2])
        self.assertIn("deploy-ssh-access.py close", steps[index + 1])
        self.assertIn("if: always() && steps.open-ssh.outcome != 'skipped'", steps[index + 1])
        self.assertNotIn("continue-on-error", steps[index + 1])


if __name__ == "__main__":
    unittest.main()
