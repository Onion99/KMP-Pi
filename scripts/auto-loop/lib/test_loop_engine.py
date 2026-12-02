#!/usr/bin/env python3
"""Unit tests for loop_engine.py (pure stdlib, no network/LLM calls)."""

from __future__ import annotations

import contextlib
import io
import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import loop_engine  # noqa: E402


def make_config(repo_root: Path, **overrides: object) -> loop_engine.LoopConfig:
    defaults: dict[str, object] = {
        "repo_root": repo_root,
        "cli": "alternate",
        "alternate_start": "codex",
        "max_iterations": 4,
        "mode": "drive",
        "review_every": 3,
        "goal": loop_engine.DEFAULT_GOAL,
        "codex_bin": "codex.exe",
        "codex_sandbox": "bypass",
        "codex_model": None,
        "codex_effort": None,
        "agy_bin": "agy.exe",
        "agy_mode": "accept-edits",
        "agy_skip_permissions": True,
        "agy_model": None,
        "agy_effort": None,
        "commit_policy": "agent-or-script",
        "verify_cmd": "auto",
        "auto_push": False,
        "cooldown_seconds": 0,
        "timeout_seconds": 120,
        "max_failures": 2,
        "max_no_op": 2,
        "dry_run": True,
        "reset_state": False,
        "stream_output": False,
        "start_iteration": None,
    }
    defaults.update(overrides)
    return loop_engine.LoopConfig(**defaults)  # type: ignore[arg-type]


class LoopEngineTests(unittest.TestCase):
    def test_choose_cli_alternating(self) -> None:
        cfg = make_config(Path("."), cli="alternate", alternate_start="codex")
        self.assertEqual(loop_engine.choose_cli_for_iteration(cfg, 1), "codex")
        self.assertEqual(loop_engine.choose_cli_for_iteration(cfg, 2), "agy")
        self.assertEqual(loop_engine.choose_cli_for_iteration(cfg, 3), "codex")

        cfg_agy = make_config(Path("."), cli="alternate", alternate_start="agy")
        self.assertEqual(loop_engine.choose_cli_for_iteration(cfg_agy, 1), "agy")
        self.assertEqual(loop_engine.choose_cli_for_iteration(cfg_agy, 2), "codex")

    def test_choose_template_mode_review_every(self) -> None:
        cfg = make_config(Path("."), mode="drive", review_every=3)
        self.assertEqual(loop_engine.choose_template_mode(cfg, 1), "drive")
        self.assertEqual(loop_engine.choose_template_mode(cfg, 2), "drive")
        self.assertEqual(loop_engine.choose_template_mode(cfg, 3), "review")

    def test_build_codex_command_bypass_and_workspace_write(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            out_msg = repo / "last.md"
            cfg_bypass = make_config(repo, codex_sandbox="bypass", codex_model="gpt-6.2-sol", codex_effort="high")
            cmd = loop_engine.build_codex_command("C:/codex.exe", cfg_bypass, out_msg)
            self.assertEqual(cmd[:3], ["C:/codex.exe", "exec", "--dangerously-bypass-approvals-and-sandbox"])
            self.assertIn("-m", cmd)
            self.assertIn("gpt-6.2-sol", cmd)
            self.assertEqual(cmd[-1], "-")

            cfg_ww = make_config(repo, codex_sandbox="workspace-write")
            cmd_ww = loop_engine.build_codex_command("C:/codex.exe", cfg_ww, out_msg)
            self.assertEqual(cmd_ww[:5], ["C:/codex.exe", "-a", "never", "exec", "-s"])
            self.assertEqual(cmd_ww[5], "workspace-write")

    def test_build_agy_command_keeps_prompt_last_and_bootstraps_long_prompts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            prompt_file = repo / "iter-001.prompt.md"
            cfg = make_config(repo, agy_mode="accept-edits", agy_model="gemini-4-hydrogen-high", agy_effort="high")

            short_cmd, mode_short = loop_engine.build_agy_command("agy.exe", cfg, "short prompt", prompt_file)
            self.assertEqual(mode_short, "inline")
            self.assertEqual(short_cmd[-1], "-p=short prompt")
            self.assertIn("--output-format", short_cmd)
            self.assertIn("--dangerously-skip-permissions", short_cmd)

            long_prompt = "x" * (loop_engine.MAX_INLINE_AGY_PROMPT_CHARS + 50)
            long_cmd, mode_long = loop_engine.build_agy_command("agy.exe", cfg, long_prompt, prompt_file)
            self.assertEqual(mode_long, "file-bootstrap")
            self.assertTrue(long_cmd[-1].startswith("-p="))
            self.assertIn(str(prompt_file), long_cmd[-1])

    def test_parse_codex_events_and_agy_json(self) -> None:
        codex_jsonl = "\n".join(
            [
                '{"type":"thread.started","thread_id":"thr_123"}',
                '{"type":"turn.started"}',
                '{"type":"item.completed","item":{"id":"item_0","type":"agent_message","text":"done\\n```json auto-loop-result\\n{\\"status\\":\\"continue\\",\\"next_step\\":\\"phase 2\\"}\\n```"}}',
                '{"type":"turn.completed","usage":{"input_tokens":10,"output_tokens":5}}',
            ]
        )
        tid, msg, usage = loop_engine.parse_codex_events(codex_jsonl)
        self.assertEqual(tid, "thr_123")
        self.assertEqual(usage["output_tokens"], 5)
        parsed = loop_engine.extract_auto_loop_result(msg)
        self.assertIsNotNone(parsed)
        assert parsed is not None
        self.assertEqual(parsed["status"], "continue")
        self.assertEqual(parsed["next_step"], "phase 2")

        agy_stdout = (
            '{"conversation_id":"conv_456","status":"SUCCESS","response":"ok\\n```json auto-loop-result\\n{\\"status\\":\\"done\\",\\"next_step\\":\\"none\\"}\\n```",'
            '"duration_seconds":2.5,"usage":{"total_tokens":42}}\n'
        )
        cid, resp, agy_usage, dur, err = loop_engine.parse_agy_json(agy_stdout)
        self.assertEqual(cid, "conv_456")
        self.assertEqual(dur, 2.5)
        self.assertEqual(agy_usage["total_tokens"], 42)
        self.assertIsNone(err)
        parsed_agy = loop_engine.extract_auto_loop_result(resp)
        assert parsed_agy is not None
        self.assertEqual(parsed_agy["status"], "done")

    def test_continue_next_skips_when_managed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            old = os.environ.get("AUTO_LOOP_MANAGED")
            os.environ["AUTO_LOOP_MANAGED"] = "1"
            try:
                parser = loop_engine.build_arg_parser()
                args = parser.parse_args(["continue-next", "--repo-root", tmp, "--dry-run"])
                buf = io.StringIO()
                with contextlib.redirect_stdout(buf):
                    code = loop_engine.continue_next_command(args)
                self.assertEqual(code, 0)
                self.assertIn("outer loop will start", buf.getvalue())
            finally:
                if old is None:
                    os.environ.pop("AUTO_LOOP_MANAGED", None)
                else:
                    os.environ["AUTO_LOOP_MANAGED"] = old

    def test_format_codex_progress_line(self) -> None:
        self.assertEqual(
            loop_engine.format_codex_progress_line('{"type":"thread.started","thread_id":"thr_1"}'),
            "[codex] thread started (thr_1)",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line('{"type":"turn.started"}'),
            "[codex] turn started",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line(
                '{"type":"item.started","item":{"type":"command_execution","command":"echo hi"}}'
            ),
            "[codex] running: echo hi",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line(
                '{"type":"item.completed","item":{"type":"command_execution","command":"echo hi","exit_code":0}}'
            ),
            "[codex] command finished (exit=0)",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line(
                '{"type":"item.completed","item":{"type":"command_execution","command":"false","exit_code":1}}'
            ),
            "[codex] command failed (exit=1): false",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line(
                '{"type":"item.completed","item":{"type":"file_change","changes":[{"path":"a.kt"}]}}'
            ),
            "[codex] file changes applied (1)",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line(
                '{"type":"item.completed","item":{"type":"agent_message","text":"line1\\nline2"}}'
            ),
            "[codex] message: line1 line2",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line(
                '{"type":"turn.completed","usage":{"input_tokens":12,"output_tokens":3}}'
            ),
            "[codex] turn completed (input_tokens=12, output_tokens=3)",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line('{"type":"error","message":"boom"}'),
            "[codex] error: boom",
        )
        self.assertEqual(
            loop_engine.format_codex_progress_line("plain warning"),
            "[codex] plain warning",
        )

    def test_run_subprocess_with_logs_emits_progress_and_heartbeat(self) -> None:
        script = (
            "import sys, time\n"
            "prompt = sys.stdin.read()\n"
            "print('{\"type\":\"thread.started\",\"thread_id\":\"thr_hb\"}', flush=True)\n"
            "print('{\"type\":\"turn.started\"}', flush=True)\n"
            "time.sleep(0.35)\n"
            "print('{\"type\":\"item.completed\",\"item\":{\"type\":\"agent_message\",\"text\":\"ok:' + prompt + '\"}}', flush=True)\n"
        )
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stdout_log = root / "out.log"
            stderr_log = root / "err.log"
            captured = io.StringIO()
            with contextlib.redirect_stdout(captured):
                code, out, err, timed_out = loop_engine.run_subprocess_with_logs(
                    cmd=[sys.executable, "-c", script],
                    cwd=root,
                    env=os.environ.copy(),
                    stdout_path=stdout_log,
                    stderr_path=stderr_log,
                    stdin_text="hi",
                    timeout_seconds=10,
                    echo_stdout=False,
                    echo_stderr=False,
                    stdout_formatter=loop_engine.format_codex_progress_line,
                    heartbeat_seconds=0.1,
                    heartbeat_label="codex",
                )
            self.assertEqual(code, 0)
            self.assertFalse(timed_out)
            self.assertEqual(err, "")
            self.assertIn("thr_hb", out)
            emitted = captured.getvalue()
            self.assertIn("[codex] thread started (thr_hb)", emitted)
            self.assertIn("[codex] turn started", emitted)
            self.assertIn("[auto-loop] [codex] still running...", emitted)
            self.assertIn("[codex] message: ok:hi", emitted)
            self.assertTrue(stdout_log.exists())

    def test_heartbeat_arg_default_and_override(self) -> None:
        parser = loop_engine.build_arg_parser()
        default_args = parser.parse_args(["run"])
        self.assertEqual(default_args.heartbeat_seconds, 30)
        self.assertEqual(default_args.agy_model, "gemini-4-hydrogen-xhigh")
        custom_args = parser.parse_args(["run", "--heartbeat-seconds", "0", "--agy-model", ""])
        self.assertEqual(custom_args.heartbeat_seconds, 0)
        self.assertEqual(custom_args.agy_model, "")

        cont_args = parser.parse_args(["continue-next"])
        self.assertEqual(cont_args.agy_model, "gemini-4-hydrogen-xhigh")

        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            cfg_empty_model = make_config(repo, agy_model="")
            cmd, _ = loop_engine.build_agy_command("agy.exe", cfg_empty_model, "hi", repo / "p.md")
            self.assertNotIn("--model", cmd)
            cfg_default_model = make_config(repo, agy_model="default")
            cmd_default, _ = loop_engine.build_agy_command("agy.exe", cfg_default_model, "hi", repo / "p.md")
            self.assertNotIn("--model", cmd_default)


if __name__ == "__main__":
    unittest.main()

