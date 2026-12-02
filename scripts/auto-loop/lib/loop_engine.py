#!/usr/bin/env python3
"""Shared self-loop and self-driving orchestration engine for Codex CLI and Antigravity CLI."""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import threading
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

_OUTPUT_LOCK = threading.Lock()


def _configure_stdio() -> None:
    """Force UTF-8 line-buffered stdout/stderr even when attached to non-TTY pipes."""
    for stream_name in ("stdout", "stderr"):
        stream = getattr(sys, stream_name, None)
        if stream is not None and hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)
            except (OSError, ValueError):
                pass


def _emit(message: str = "") -> None:
    """Thread-safe, immediately flushed stdout print helper."""
    with _OUTPUT_LOCK:
        sys.stdout.write(f"{message}\n")
        sys.stdout.flush()

DEFAULT_GOAL = (
    "继续迭代和完善KMP Pi Agent实现,同时双向Review和同步修改 "
    "KMP Pi架构设计和实施文档,完成自动提交代码和继续调用脚本开启新会话继续功能迭代"
)

AUTO_LOOP_DIR_NAME = ".auto-loop"
DEFAULT_AGY_MODEL = "gemini-4-hydrogen-xhigh"
MAX_INLINE_AGY_PROMPT_CHARS = 6000
RESULT_BLOCK_RE = re.compile(
    r"```json\s+auto-loop-result\s*\r?\n(.*?)\r?\n```",
    re.DOTALL | re.IGNORECASE,
)
GENERIC_JSON_BLOCK_RE = re.compile(
    r"```json\s*\r?\n(.*?)\r?\n```",
    re.DOTALL | re.IGNORECASE,
)


@dataclass(frozen=True)
class LoopConfig:
    """Configuration for a self-loop run."""

    repo_root: Path
    cli: str
    alternate_start: str
    max_iterations: int
    mode: str
    review_every: int
    goal: str
    codex_bin: str | None
    codex_sandbox: str
    codex_model: str | None
    codex_effort: str | None
    agy_bin: str | None
    agy_mode: str
    agy_skip_permissions: bool
    agy_model: str | None
    agy_effort: str | None
    commit_policy: str
    verify_cmd: str
    auto_push: bool
    cooldown_seconds: int
    timeout_seconds: int
    max_failures: int
    max_no_op: int
    dry_run: bool
    reset_state: bool
    stream_output: bool
    start_iteration: int | None
    heartbeat_seconds: int = 30


@dataclass
class CliInvocationResult:
    """Normalized outcome of one CLI invocation."""

    cli: str
    exit_code: int
    session_id: str | None
    response_text: str
    duration_seconds: float | None
    usage: dict[str, Any] = field(default_factory=dict)
    raw_error: str | None = None
    timed_out: bool = False


class LoopLock:
    """File-based single-instance lock under .auto-loop/loop.lock."""

    def __init__(self, lock_path: Path) -> None:
        self.lock_path = lock_path
        self.acquired = False

    def __enter__(self) -> "LoopLock":
        self.lock_path.parent.mkdir(parents=True, exist_ok=True)
        if self.lock_path.exists():
            existing = _read_json_safe(self.lock_path)
            pid = existing.get("pid") if isinstance(existing, dict) else None
            if isinstance(pid, int) and pid != os.getpid() and is_pid_running(pid):
                raise RuntimeError(
                    f"Another auto-loop instance is already running (pid={pid}, lock={self.lock_path})."
                )
            _unlink_safe(self.lock_path)
        payload = {
            "pid": os.getpid(),
            "started_at": now_iso(),
        }
        self.lock_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        self.acquired = True
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        if self.acquired:
            _unlink_safe(self.lock_path)
            self.acquired = False


def now_iso() -> str:
    return dt.datetime.now().astimezone().isoformat(timespec="seconds")


def today_date() -> str:
    return dt.datetime.now().astimezone().strftime("%Y-%m-%d")


def is_windows() -> bool:
    return platform.system().lower().startswith("win")


def is_pid_running(pid: int) -> bool:
    if pid <= 0:
        return False
    if is_windows():
        try:
            proc = subprocess.run(
                ["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                check=False,
            )
            return str(pid) in proc.stdout
        except OSError:
            return False
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


def _unlink_safe(path: Path) -> None:
    try:
        path.unlink(missing_ok=True)
    except OSError:
        pass


def _read_json_safe(path: Path) -> Any:
    if not path.exists():
        return None
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None


def _write_json(path: Path, data: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def resolve_cli_binary(cli_name: str, explicit: str | None = None) -> str:
    """Resolve codex or agy executable path across PATH and known Windows install roots."""
    candidates: list[str] = []
    if explicit:
        candidates.append(explicit)

    env_key = "CODEX_BIN" if cli_name == "codex" else "AGY_BIN"
    if os.environ.get(env_key):
        candidates.append(os.environ[env_key])

    for name in (cli_name, f"{cli_name}.exe"):
        found = shutil.which(name)
        if found:
            candidates.append(found)

    local_app_data = os.environ.get("LOCALAPPDATA") or str(Path.home() / "AppData" / "Local")
    if cli_name == "codex":
        candidates.extend(
            [
                str(Path(local_app_data) / "Programs" / "OpenAI" / "Codex" / "bin" / "codex.exe"),
                str(Path.home() / "AppData" / "Local" / "Programs" / "OpenAI" / "Codex" / "bin" / "codex.exe"),
            ]
        )
    elif cli_name == "agy":
        candidates.extend(
            [
                str(Path(local_app_data) / "agy" / "bin" / "agy.exe"),
                str(Path.home() / "AppData" / "Local" / "agy" / "bin" / "agy.exe"),
            ]
        )

    for candidate in candidates:
        path = Path(candidate)
        if path.is_file():
            return str(path)

    raise FileNotFoundError(
        f"Cannot locate '{cli_name}' CLI executable. Checked PATH and default locations: {candidates}"
    )


def run_git(repo_root: Path, *args: str, check: bool = True) -> subprocess.CompletedProcess[str]:
    proc = subprocess.run(
        ["git", "-C", str(repo_root), *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if check and proc.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed ({proc.returncode}): {proc.stderr.strip()}")
    return proc


def git_head_sha(repo_root: Path) -> str:
    proc = run_git(repo_root, "rev-parse", "--short", "HEAD", check=False)
    return proc.stdout.strip() if proc.returncode == 0 else "NO_HEAD"


def git_dirty_lines(repo_root: Path) -> list[str]:
    proc = run_git(repo_root, "status", "--porcelain=v1", check=False)
    if proc.returncode != 0:
        return []
    lines: list[str] = []
    for raw in proc.stdout.splitlines():
        if not raw.strip():
            continue
        path_part = raw[3:].strip()
        if path_part.startswith(".auto-loop/") or path_part == ".auto-loop":
            continue
        lines.append(raw)
    return lines


def git_state_summary(repo_root: Path) -> str:
    branch_proc = run_git(repo_root, "status", "--short", "--branch", check=False)
    log_proc = run_git(repo_root, "log", "-n", "5", "--oneline", check=False)
    parts = [
        branch_proc.stdout.strip() or "(git status unavailable)",
        "Recent commits:",
        log_proc.stdout.strip() or "(no commits)",
    ]
    return "\n".join(parts)


def choose_cli_for_iteration(config: LoopConfig, iteration: int) -> str:
    if config.cli in ("codex", "agy"):
        return config.cli
    if config.cli == "alternate":
        order = ("codex", "agy") if config.alternate_start == "codex" else ("agy", "codex")
        return order[(iteration - 1) % 2]
    raise ValueError(f"Unsupported cli selector: {config.cli}")


def choose_template_mode(config: LoopConfig, iteration: int) -> str:
    if config.mode == "review":
        return "review"
    if config.review_every > 0 and iteration % config.review_every == 0:
        return "review"
    return "drive"


def render_prompt(
    config: LoopConfig,
    iteration: int,
    cli_name: str,
    run_id: str,
    handoff_text: str,
    managed_mode: bool = True,
) -> str:
    prompts_dir = config.repo_root / "scripts" / "auto-loop" / "prompts"
    template_mode = choose_template_mode(config, iteration)
    template_name = "kmp-pi-review.md" if template_mode == "review" else "kmp-pi-drive.md"
    template_path = prompts_dir / template_name
    template = template_path.read_text(encoding="utf-8")

    max_label = f" / {config.max_iterations}" if config.max_iterations > 0 else "（不限轮次）"
    if managed_mode:
        continuation_instruction = (
            "当前运行由外层自循环控制器托管（`AUTO_LOOP_MANAGED=1`）。"
            "请完成验证与 `git commit` 后正常结束本轮并输出下方的 `auto-loop-result` JSON 块；"
            "控制器将自动保存交接摘要并开启下一轮全新会话，**不要**在本轮内手动再启动 `run-loop` 或 `continue-next`。"
        )
    else:
        continuation_instruction = (
            "当前运行为独立自驱动模式。完成验证与 `git commit` 后，"
            "请调用 `scripts/auto-loop/continue-next.ps1`（Windows）或 `scripts/auto-loop/continue-next.sh`（Unix/Git Bash）开启新会话继续迭代，"
            "并在回复末尾输出 `auto-loop-result` JSON 块。"
        )

    replacements = {
        "{{RUN_ID}}": run_id,
        "{{ITERATION}}": f"{iteration:03d}",
        "{{MAX_ITERATIONS_LABEL}}": max_label,
        "{{CLI_NAME}}": cli_name,
        "{{CUSTOM_GOAL}}": config.goal.strip(),
        "{{GIT_STATE}}": git_state_summary(config.repo_root),
        "{{HANDOFF_CONTEXT}}": handoff_text.strip() or "（首次循环运行，尚无上一轮交接记录。）",
        "{{TODAY_DATE}}": today_date(),
        "{{CONTINUATION_INSTRUCTION}}": continuation_instruction,
        "{{MANAGED_MODE}}": "managed" if managed_mode else "standalone",
    }

    rendered = template
    for key, value in replacements.items():
        rendered = rendered.replace(key, value)
    return rendered


def build_codex_command(
    codex_bin: str,
    config: LoopConfig,
    last_message_file: Path,
) -> list[str]:
    cmd: list[str] = [codex_bin]

    sandbox = config.codex_sandbox
    if sandbox == "bypass":
        cmd.extend(["exec", "--dangerously-bypass-approvals-and-sandbox"])
    elif sandbox == "approve-for-me":
        cmd.extend(["exec", "--approve-for-me"])
    elif sandbox in ("workspace-write", "danger-full-access", "read-only"):
        cmd.extend(["-a", "never", "exec", "-s", sandbox])
    else:
        raise ValueError(f"Unsupported codex sandbox mode: {sandbox}")

    cmd.extend(
        [
            "-C",
            str(config.repo_root),
            "--trust",
            "--color",
            "never",
            "--json",
            "-o",
            str(last_message_file),
        ]
    )
    if config.codex_model:
        cmd.extend(["-m", config.codex_model])
    if config.codex_effort:
        cmd.extend(["-c", f'model_reasoning_effort="{config.codex_effort}"'])
    cmd.append("-")
    return cmd


def build_agy_command(
    agy_bin: str,
    config: LoopConfig,
    prompt_text: str,
    prompt_file: Path,
) -> tuple[list[str], str]:
    """Build agy invocation command with -p=<prompt> placed last."""
    cmd: list[str] = [
        agy_bin,
        "--output-format",
        "json",
        "--mode",
        config.agy_mode,
    ]
    if config.agy_skip_permissions:
        cmd.append("--dangerously-skip-permissions")
    if config.agy_model and config.agy_model not in ("default", "auto"):
        cmd.extend(["--model", config.agy_model])
    if config.agy_effort:
        cmd.extend(["--effort", config.agy_effort])
    if config.timeout_seconds > 0:
        cmd.extend(["--print-timeout", f"{config.timeout_seconds}s"])

    if len(prompt_text) <= MAX_INLINE_AGY_PROMPT_CHARS:
        inline_prompt = prompt_text
        mode_used = "inline"
    else:
        inline_prompt = (
            f"请先完整阅读并严格执行任务提示词文件 `{prompt_file}` 中的全部指令。\n"
            f"核心目标：{config.goal.strip()}\n"
            "完成后务必完成测试验证、同步 docs/ 与 CHANGELOG.md、执行 git commit，"
            "并在最终回复末尾附带 ```json auto-loop-result ... ``` 结构化结果。"
        )
        mode_used = "file-bootstrap"

    # Must attach prompt with '=' and keep -p last so flag parsing never consumes another flag.
    cmd.append(f"-p={inline_prompt}")
    return cmd, mode_used


def _truncate_inline(text: str, max_len: int = 120) -> str:
    collapsed = " ".join(text.split())
    if len(collapsed) <= max_len:
        return collapsed
    return collapsed[: max_len - 3] + "..."


def format_codex_progress_line(raw_line: str) -> str | None:
    """Convert a codex --json JSONL line into a concise human-readable progress line."""
    stripped = raw_line.strip()
    if not stripped:
        return None
    if not stripped.startswith("{"):
        return f"[codex] {_truncate_inline(stripped, 200)}"
    try:
        event = json.loads(stripped)
    except json.JSONDecodeError:
        return f"[codex] {_truncate_inline(stripped, 200)}"
    if not isinstance(event, dict):
        return None

    event_type = event.get("type")
    if event_type == "thread.started":
        tid = event.get("thread_id") or "unknown"
        return f"[codex] thread started ({tid})"
    if event_type == "turn.started":
        return "[codex] turn started"
    if event_type == "turn.completed":
        usage = event.get("usage") if isinstance(event.get("usage"), dict) else {}
        in_tok = usage.get("input_tokens")
        out_tok = usage.get("output_tokens")
        if in_tok is not None or out_tok is not None:
            return f"[codex] turn completed (input_tokens={in_tok}, output_tokens={out_tok})"
        return "[codex] turn completed"
    if event_type in ("error", "turn.failed"):
        err_obj = event.get("error") if isinstance(event.get("error"), dict) else {}
        msg = event.get("message") or err_obj.get("message") or stripped
        return f"[codex] error: {_truncate_inline(str(msg), 200)}"
    if event_type in ("item.started", "item.completed"):
        item = event.get("item")
        if not isinstance(item, dict):
            return None
        item_type = item.get("type")
        if event_type == "item.started":
            if item_type == "command_execution":
                cmd = _truncate_inline(str(item.get("command") or ""), 120)
                return f"[codex] running: {cmd}"
            if item_type == "mcp_tool_call":
                server = item.get("server") or "mcp"
                tool = item.get("tool") or "call"
                return f"[codex] mcp: {server}.{tool}"
            return None
        if item_type == "command_execution":
            exit_code = item.get("exit_code")
            if exit_code is not None and exit_code != 0:
                cmd = _truncate_inline(str(item.get("command") or ""), 80)
                return f"[codex] command failed (exit={exit_code}): {cmd}"
            return f"[codex] command finished (exit={exit_code})"
        if item_type == "file_change":
            changes = item.get("changes")
            count = len(changes) if isinstance(changes, list) else 0
            return f"[codex] file changes applied ({count})"
        if item_type == "agent_message":
            text = str(item.get("text") or "")
            if text.strip():
                return f"[codex] message: {_truncate_inline(text, 140)}"
            return None
        if item_type == "reasoning":
            return "[codex] reasoning step completed"
    return None


def _stream_pipe(
    pipe: Any,
    sink_lines: list[str],
    log_file: Any,
    on_line: Callable[[str], None] | None = None,
) -> None:
    try:
        for line in iter(pipe.readline, ""):
            sink_lines.append(line)
            log_file.write(line)
            log_file.flush()
            if on_line is not None:
                on_line(line)
    finally:
        pipe.close()


def run_subprocess_with_logs(
    cmd: list[str],
    cwd: Path,
    env: dict[str, str],
    stdout_path: Path,
    stderr_path: Path,
    stdin_text: str | None = None,
    timeout_seconds: int = 0,
    echo_stdout: bool = False,
    echo_stderr: bool = False,
    stdout_formatter: Callable[[str], str | None] | None = None,
    stderr_formatter: Callable[[str], str | None] | None = None,
    heartbeat_seconds: float = 0.0,
    heartbeat_label: str = "cli",
) -> tuple[int, str, str, bool]:
    """Run subprocess while capturing UTF-8 stdout/stderr logs and enforcing optional timeout."""
    stdout_lines: list[str] = []
    stderr_lines: list[str] = []
    timed_out = False
    state_lock = threading.Lock()
    start_ts = time.monotonic()
    last_activity = [start_ts]
    line_counts = [0, 0]
    stop_heartbeat = threading.Event()

    def _handle_stdout(line: str) -> None:
        with state_lock:
            line_counts[0] += 1
        if echo_stdout:
            with state_lock:
                last_activity[0] = time.monotonic()
            _emit(f"[stdout] {line.rstrip(chr(13) + chr(10))}")
        elif stdout_formatter is not None:
            formatted = stdout_formatter(line)
            if formatted:
                with state_lock:
                    last_activity[0] = time.monotonic()
                _emit(formatted)

    def _handle_stderr(line: str) -> None:
        with state_lock:
            line_counts[1] += 1
        if echo_stderr:
            with state_lock:
                last_activity[0] = time.monotonic()
            _emit(f"[stderr] {line.rstrip(chr(13) + chr(10))}")
        elif stderr_formatter is not None:
            formatted = stderr_formatter(line)
            if formatted:
                with state_lock:
                    last_activity[0] = time.monotonic()
                _emit(formatted)

    def _heartbeat_loop() -> None:
        wait_step = min(1.0, heartbeat_seconds)
        while not stop_heartbeat.wait(wait_step):
            now = time.monotonic()
            with state_lock:
                if now - last_activity[0] < heartbeat_seconds:
                    continue
                last_activity[0] = now
                out_cnt, err_cnt = line_counts[0], line_counts[1]
            elapsed = int(now - start_ts)
            _emit(
                f"[auto-loop] [{heartbeat_label}] still running... "
                f"elapsed={elapsed}s, stdout_lines={out_cnt}, stderr_lines={err_cnt}"
            )

    with (
        stdout_path.open("w", encoding="utf-8") as out_f,
        stderr_path.open("w", encoding="utf-8") as err_f,
    ):
        proc = subprocess.Popen(
            cmd,
            cwd=str(cwd),
            env=env,
            stdin=subprocess.PIPE if stdin_text is not None else subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )

        out_thread = threading.Thread(
            target=_stream_pipe,
            args=(proc.stdout, stdout_lines, out_f, _handle_stdout),
            daemon=True,
        )
        err_thread = threading.Thread(
            target=_stream_pipe,
            args=(proc.stderr, stderr_lines, err_f, _handle_stderr),
            daemon=True,
        )
        out_thread.start()
        err_thread.start()

        hb_thread: threading.Thread | None = None
        if heartbeat_seconds > 0:
            hb_thread = threading.Thread(target=_heartbeat_loop, daemon=True)
            hb_thread.start()

        if stdin_text is not None and proc.stdin is not None:
            try:
                proc.stdin.write(stdin_text)
                proc.stdin.flush()
            except BrokenPipeError:
                pass
            finally:
                try:
                    proc.stdin.close()
                except OSError:
                    pass

        effective_timeout = timeout_seconds if timeout_seconds > 0 else None
        try:
            proc.wait(timeout=effective_timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        finally:
            stop_heartbeat.set()

        if hb_thread is not None:
            hb_thread.join(timeout=2)
        out_thread.join(timeout=5)
        err_thread.join(timeout=5)

    return proc.returncode or 0, "".join(stdout_lines), "".join(stderr_lines), timed_out


def parse_codex_events(events_jsonl: str) -> tuple[str | None, str, dict[str, Any]]:
    """Extract thread_id, last agent message, and usage from codex --json output."""
    thread_id: str | None = None
    last_agent_text = ""
    usage: dict[str, Any] = {}
    for line in events_jsonl.splitlines():
        stripped = line.strip()
        if not stripped.startswith("{"):
            continue
        try:
            event = json.loads(stripped)
        except json.JSONDecodeError:
            continue
        event_type = event.get("type")
        if event_type == "thread.started":
            thread_id = event.get("thread_id") or thread_id
        elif event_type == "item.completed":
            item = event.get("item")
            if isinstance(item, dict) and item.get("type") == "agent_message":
                text = item.get("text")
                if isinstance(text, str):
                    last_agent_text = text
        elif event_type == "turn.completed":
            if isinstance(event.get("usage"), dict):
                usage = event["usage"]
    return thread_id, last_agent_text, usage


def parse_agy_json(stdout_text: str) -> tuple[str | None, str, dict[str, Any], float | None, str | None]:
    """Parse JSON envelope emitted by `agy --output-format json`."""
    candidates = [line.strip() for line in stdout_text.splitlines() if line.strip().startswith("{")]
    payload: dict[str, Any] | None = None
    for candidate in reversed(candidates):
        try:
            parsed = json.loads(candidate)
            if isinstance(parsed, dict) and ("response" in parsed or "conversation_id" in parsed):
                payload = parsed
                break
        except json.JSONDecodeError:
            continue

    if payload is None:
        try:
            parsed_all = json.loads(stdout_text.strip())
            if isinstance(parsed_all, dict):
                payload = parsed_all
        except json.JSONDecodeError:
            return None, stdout_text, {}, None, "Failed to parse agy JSON output"

    conv_id = payload.get("conversation_id")
    response = payload.get("response") or ""
    usage = payload.get("usage") if isinstance(payload.get("usage"), dict) else {}
    duration = payload.get("duration_seconds")
    status = payload.get("status")
    err = None if status in (None, "SUCCESS") else f"agy status={status}"
    return conv_id, str(response), usage, float(duration) if duration is not None else None, err


def extract_auto_loop_result(response_text: str) -> dict[str, Any] | None:
    """Extract the trailing ```json auto-loop-result``` block from agent response text."""
    for pattern in (RESULT_BLOCK_RE, GENERIC_JSON_BLOCK_RE):
        matches = pattern.findall(response_text)
        for raw_json in reversed(matches):
            try:
                parsed = json.loads(raw_json.strip())
            except json.JSONDecodeError:
                continue
            if isinstance(parsed, dict) and ("status" in parsed or "next_step" in parsed):
                return parsed
    return None


def invoke_iteration_cli(
    config: LoopConfig,
    cli_name: str,
    iteration: int,
    run_id: str,
    iter_dir: Path,
    prompt_text: str,
    prompt_file: Path,
) -> CliInvocationResult:
    """Invoke either codex or agy for one fresh iteration."""
    env = os.environ.copy()
    env["AUTO_LOOP_MANAGED"] = "1"
    env["AUTO_LOOP_CLI"] = cli_name
    env["AUTO_LOOP_RUN_ID"] = run_id
    env["AUTO_LOOP_ITERATION"] = str(iteration)
    env["PYTHONUTF8"] = "1"
    env["PYTHONIOENCODING"] = "utf-8"
    env["PYTHONUNBUFFERED"] = "1"

    stdout_path = iter_dir / f"iter-{iteration:03d}.stdout.log"
    stderr_path = iter_dir / f"iter-{iteration:03d}.stderr.log"

    start = time.monotonic()
    if cli_name == "codex":
        codex_bin = resolve_cli_binary("codex", config.codex_bin)
        last_msg_path = iter_dir / f"iter-{iteration:03d}.last-message.md"
        cmd = build_codex_command(codex_bin, config, last_msg_path)
        _emit(f"[auto-loop] Logs: stdout={stdout_path}, stderr={stderr_path}")
        code, stdout_text, stderr_text, timed_out = run_subprocess_with_logs(
            cmd=cmd,
            cwd=config.repo_root,
            env=env,
            stdout_path=stdout_path,
            stderr_path=stderr_path,
            stdin_text=prompt_text,
            timeout_seconds=config.timeout_seconds,
            echo_stdout=config.stream_output,
            echo_stderr=config.stream_output,
            stdout_formatter=None if config.stream_output else format_codex_progress_line,
            stderr_formatter=(
                None
                if config.stream_output
                else (lambda ln: f"[codex stderr] {_truncate_inline(ln, 200)}" if ln.strip() else None)
            ),
            heartbeat_seconds=float(max(0, config.heartbeat_seconds)),
            heartbeat_label="codex",
        )
        duration = round(time.monotonic() - start, 2)
        thread_id, parsed_msg, usage = parse_codex_events(stdout_text)
        if last_msg_path.exists():
            file_msg = last_msg_path.read_text(encoding="utf-8", errors="replace")
            if file_msg.strip():
                parsed_msg = file_msg
        err = "timed_out" if timed_out else (stderr_text.strip()[:500] if code != 0 else None)
        return CliInvocationResult(
            cli="codex",
            exit_code=124 if timed_out else code,
            session_id=thread_id,
            response_text=parsed_msg,
            duration_seconds=duration,
            usage=usage,
            raw_error=err,
            timed_out=timed_out,
        )

    if cli_name == "agy":
        agy_bin = resolve_cli_binary("agy", config.agy_bin)
        cmd, _ = build_agy_command(agy_bin, config, prompt_text, prompt_file)
        agy_timeout = config.timeout_seconds + 30 if config.timeout_seconds > 0 else 0
        _emit(f"[auto-loop] Logs: stdout={stdout_path}, stderr={stderr_path}")
        code, stdout_text, stderr_text, timed_out = run_subprocess_with_logs(
            cmd=cmd,
            cwd=config.repo_root,
            env=env,
            stdout_path=stdout_path,
            stderr_path=stderr_path,
            stdin_text=None,
            timeout_seconds=agy_timeout,
            echo_stdout=False,
            echo_stderr=config.stream_output,
            stderr_formatter=(
                None
                if config.stream_output
                else (lambda ln: f"[agy stderr] {_truncate_inline(ln, 200)}" if ln.strip() else None)
            ),
            heartbeat_seconds=float(max(0, config.heartbeat_seconds)),
            heartbeat_label="agy",
        )
        elapsed = round(time.monotonic() - start, 2)
        conv_id, response_text, usage, agy_duration, parse_err = parse_agy_json(stdout_text)
        err = "timed_out" if timed_out else (parse_err or (stderr_text.strip()[:500] if code != 0 else None))
        return CliInvocationResult(
            cli="agy",
            exit_code=124 if timed_out else code,
            session_id=conv_id,
            response_text=response_text,
            duration_seconds=agy_duration if agy_duration is not None else elapsed,
            usage=usage,
            raw_error=err,
            timed_out=timed_out,
        )

    raise ValueError(f"Unknown CLI: {cli_name}")


def resolve_verify_command(repo_root: Path, verify_cmd: str) -> list[str] | None:
    if verify_cmd == "none":
        return None
    if verify_cmd != "auto":
        return [verify_cmd]
    if is_windows():
        gradlew = repo_root / "gradlew.bat"
        if gradlew.exists():
            return [str(gradlew), "--offline", "clean", "build", "projects"]
    else:
        gradlew = repo_root / "gradlew"
        if gradlew.exists():
            return [str(gradlew), "--offline", "clean", "build", "projects"]
    return None


def run_verification_gate(repo_root: Path, verify_cmd: str, log_path: Path) -> tuple[bool, str]:
    cmd = resolve_verify_command(repo_root, verify_cmd)
    if not cmd:
        return True, "verification skipped"

    use_shell = len(cmd) == 1 and verify_cmd != "auto"
    proc = subprocess.run(
        cmd[0] if use_shell else cmd,
        cwd=str(repo_root),
        shell=use_shell,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    log_path.write_text(
        f"CMD: {cmd}\nEXIT: {proc.returncode}\n\nSTDOUT:\n{proc.stdout}\n\nSTDERR:\n{proc.stderr}\n",
        encoding="utf-8",
    )
    return proc.returncode == 0, f"{' '.join(cmd)} -> exit {proc.returncode}"


def handle_git_commit(
    config: LoopConfig,
    iteration: int,
    cli_name: str,
    head_before: str,
    parsed_result: dict[str, Any] | None,
    iter_dir: Path,
) -> dict[str, Any]:
    """Verify whether the agent committed cleanly or apply script fallback commit if allowed."""
    head_after = git_head_sha(config.repo_root)
    dirty_after = git_dirty_lines(config.repo_root)
    agent_committed = head_after != head_before

    outcome: dict[str, Any] = {
        "head_before": head_before,
        "head_after": head_after,
        "agent_committed": agent_committed,
        "script_committed": False,
        "commit_sha": head_after if agent_committed else "",
        "dirty_remaining": len(dirty_after),
        "verify_summary": "",
        "commit_error": None,
    }

    if not dirty_after:
        return outcome

    if config.commit_policy in ("none", "agent-only"):
        outcome["commit_error"] = (
            f"Working tree still has {len(dirty_after)} uncommitted paths under policy '{config.commit_policy}'."
        )
        return outcome

    verify_log = iter_dir / f"iter-{iteration:03d}.verify.log"
    ok, verify_summary = run_verification_gate(config.repo_root, config.verify_cmd, verify_log)
    outcome["verify_summary"] = verify_summary
    if not ok:
        outcome["commit_error"] = f"Verification gate failed ({verify_summary}); refusing to auto-commit."
        return outcome

    run_git(config.repo_root, "add", "-A")
    # Defensive unstage in case .auto-loop was ever tracked earlier.
    run_git(config.repo_root, "reset", "--", AUTO_LOOP_DIR_NAME, check=False)

    staged = run_git(config.repo_root, "diff", "--cached", "--name-only", check=False)
    staged_files = [line for line in staged.stdout.splitlines() if line.strip()]
    if not staged_files:
        return outcome

    focus = (parsed_result or {}).get("focus") or "iterative KMP Pi Agent development and doc sync"
    summary = (parsed_result or {}).get("completed_summary") or "Automated iteration handoff commit."
    commit_title = f"chore(auto-loop): [iter-{iteration:03d}/{cli_name}] {str(focus)[:72]}"
    commit_body = f"{summary}\n\nAuto-committed by scripts/auto-loop (cli={cli_name}, verify={verify_summary})."

    commit_proc = run_git(config.repo_root, "commit", "-m", commit_title, "-m", commit_body, check=False)
    if commit_proc.returncode != 0:
        outcome["commit_error"] = commit_proc.stderr.strip() or commit_proc.stdout.strip()
        return outcome

    new_head = git_head_sha(config.repo_root)
    outcome["script_committed"] = True
    outcome["head_after"] = new_head
    outcome["commit_sha"] = new_head
    outcome["dirty_remaining"] = len(git_dirty_lines(config.repo_root))
    return outcome


def write_handoff_markdown(
    handoff_path: Path,
    run_id: str,
    iteration: int,
    cli_name: str,
    invocation: CliInvocationResult,
    parsed_result: dict[str, Any] | None,
    commit_info: dict[str, Any],
) -> None:
    result = parsed_result or {}
    lines = [
        f"# Auto-Loop Handoff (Run `{run_id}` / Iteration `{iteration:03d}`)",
        "",
        f"- **Updated**: {now_iso()}",
        f"- **CLI**: `{cli_name}` (session/thread/conv: `{invocation.session_id or 'unknown'}`)",
        f"- **Exit Code**: `{invocation.exit_code}` (duration: `{invocation.duration_seconds}s`)",
        f"- **Status**: `{result.get('status', 'unknown')}`",
        f"- **Focus**: {result.get('focus', '(not provided)')}",
        f"- **Commit**: `{commit_info.get('commit_sha') or 'none'}` "
        f"(agent_committed={commit_info.get('agent_committed')}, script_committed={commit_info.get('script_committed')})",
        f"- **Summary**: {result.get('completed_summary', '(see iteration log)')}",
        f"- **Docs Synced**: {', '.join(result.get('docs_synced', []) or ['none'])}",
        f"- **Checks Run**: {', '.join(result.get('checks_run', []) or ['none'])} (passed={result.get('checks_passed')})",
        f"- **Next Step**: {result.get('next_step', 'Continue next highest-priority KMP Pi milestone and bidirectional review.')}",
        f"- **Blockers**: {', '.join(result.get('blockers', []) or ['none'])}",
        "",
    ]
    handoff_path.parent.mkdir(parents=True, exist_ok=True)
    handoff_path.write_text("\n".join(lines), encoding="utf-8")


def print_dry_run_preview(
    config: LoopConfig,
    iteration: int,
    cli_name: str,
    prompt_file: Path,
    prompt_text: str,
    iter_dir: Path,
) -> None:
    _emit(f"\n=== DRY RUN: Iteration {iteration:03d} (cli={cli_name}) ===")
    if cli_name == "codex":
        try:
            codex_bin = resolve_cli_binary("codex", config.codex_bin)
        except FileNotFoundError as exc:
            codex_bin = f"<MISSING: {exc}>"
        cmd = build_codex_command(codex_bin, config, iter_dir / f"iter-{iteration:03d}.last-message.md")
        _emit(f"Command : {' '.join(cmd)}")
        _emit("Stdin   : <rendered prompt file>")
    else:
        try:
            agy_bin = resolve_cli_binary("agy", config.agy_bin)
        except FileNotFoundError as exc:
            agy_bin = f"<MISSING: {exc}>"
        cmd, mode_used = build_agy_command(agy_bin, config, prompt_text, prompt_file)
        preview_cmd = [*cmd[:-1], f"-p=<{mode_used}: {len(prompt_text)} chars>"]
        _emit(f"Command : {' '.join(preview_cmd)}")
    _emit(f"Prompt  : {prompt_file} ({len(prompt_text)} chars)")


def run_loop(config: LoopConfig) -> int:
    auto_dir = config.repo_root / AUTO_LOOP_DIR_NAME
    auto_dir.mkdir(parents=True, exist_ok=True)
    stop_file = auto_dir / "STOP"
    lock_file = auto_dir / "loop.lock"
    state_file = auto_dir / "state.json"
    handoff_file = auto_dir / "handoff.md"

    if config.reset_state:
        _unlink_safe(state_file)
        _unlink_safe(handoff_file)
        _unlink_safe(stop_file)

    state = _read_json_safe(state_file)
    if not isinstance(state, dict):
        state = {"total_iterations": 0, "history": []}

    start_iter = (
        config.start_iteration
        if config.start_iteration is not None
        else int(state.get("total_iterations", 0)) + 1
    )
    run_id = dt.datetime.now().strftime("%Y%m%d-%H%M%S") + f"-{config.cli}"
    run_dir = auto_dir / "runs" / run_id
    run_dir.mkdir(parents=True, exist_ok=True)

    lock_ctx = LoopLock(lock_file) if not config.dry_run else _NullContext()
    with lock_ctx:
        consecutive_failures = 0
        consecutive_no_op = 0
        executed = 0

        while config.max_iterations == 0 or executed < config.max_iterations:
            if stop_file.exists():
                _emit(f"[auto-loop] Stop sentinel detected ({stop_file}); exiting cleanly.")
                return 0

            iteration = start_iter + executed
            cli_name = choose_cli_for_iteration(config, iteration)
            handoff_text = handoff_file.read_text(encoding="utf-8") if handoff_file.exists() else ""
            prompt_text = render_prompt(
                config=config,
                iteration=iteration,
                cli_name=cli_name,
                run_id=run_id,
                handoff_text=handoff_text,
                managed_mode=True,
            )

            iter_dir = run_dir
            prompt_file = iter_dir / f"iter-{iteration:03d}.prompt.md"
            prompt_file.write_text(prompt_text, encoding="utf-8")

            if config.dry_run:
                print_dry_run_preview(config, iteration, cli_name, prompt_file, prompt_text, iter_dir)
                executed += 1
                if config.max_iterations == 0:
                    break
                continue

            head_before = git_head_sha(config.repo_root)
            _emit(
                f"\n[auto-loop] Starting iteration {iteration:03d} "
                f"(cli={cli_name}, mode={choose_template_mode(config, iteration)}, head={head_before})"
            )

            invocation = invoke_iteration_cli(
                config=config,
                cli_name=cli_name,
                iteration=iteration,
                run_id=run_id,
                iter_dir=iter_dir,
                prompt_text=prompt_text,
                prompt_file=prompt_file,
            )

            response_file = iter_dir / f"iter-{iteration:03d}.response.md"
            response_file.write_text(invocation.response_text, encoding="utf-8")

            parsed_result = extract_auto_loop_result(invocation.response_text)
            commit_info = handle_git_commit(
                config=config,
                iteration=iteration,
                cli_name=cli_name,
                head_before=head_before,
                parsed_result=parsed_result,
                iter_dir=iter_dir,
            )

            if config.auto_push and (commit_info["agent_committed"] or commit_info["script_committed"]):
                push_proc = run_git(config.repo_root, "push", check=False)
                commit_info["pushed"] = push_proc.returncode == 0
                if push_proc.returncode != 0:
                    commit_info["push_error"] = push_proc.stderr.strip()

            write_handoff_markdown(
                handoff_path=handoff_file,
                run_id=run_id,
                iteration=iteration,
                cli_name=cli_name,
                invocation=invocation,
                parsed_result=parsed_result,
                commit_info=commit_info,
            )

            iter_record = {
                "run_id": run_id,
                "iteration": iteration,
                "cli": cli_name,
                "session_id": invocation.session_id,
                "exit_code": invocation.exit_code,
                "duration_seconds": invocation.duration_seconds,
                "usage": invocation.usage,
                "result": parsed_result,
                "commit": commit_info,
                "finished_at": now_iso(),
            }
            _write_json(iter_dir / f"iter-{iteration:03d}.summary.json", iter_record)

            state["total_iterations"] = iteration
            state["last_run_id"] = run_id
            state["last_cli"] = cli_name
            state["last_commit"] = commit_info.get("commit_sha") or head_before
            history = state.get("history")
            if not isinstance(history, list):
                history = []
            history.append(
                {
                    "iteration": iteration,
                    "cli": cli_name,
                    "status": (parsed_result or {}).get("status", "unknown"),
                    "commit": commit_info.get("commit_sha") or "",
                    "focus": (parsed_result or {}).get("focus", ""),
                    "exit_code": invocation.exit_code,
                }
            )
            state["history"] = history[-30:]
            _write_json(state_file, state)

            _emit(
                f"[auto-loop] Finished iteration {iteration:03d}: exit={invocation.exit_code}, "
                f"status={(parsed_result or {}).get('status', 'unknown')}, "
                f"commit={commit_info.get('commit_sha') or 'none'}"
            )

            status = (parsed_result or {}).get("status")
            failed = invocation.exit_code != 0 or commit_info.get("commit_error") is not None
            no_op = not commit_info["agent_committed"] and not commit_info["script_committed"]

            if status == "done":
                _emit("[auto-loop] Agent reported status=done; stopping loop cleanly.")
                return 0
            if status == "blocked":
                _emit("[auto-loop] Agent reported status=blocked; stopping loop for review.")
                return 2

            consecutive_failures = consecutive_failures + 1 if failed else 0
            consecutive_no_op = consecutive_no_op + 1 if (no_op and not failed) else 0

            if config.max_failures > 0 and consecutive_failures >= config.max_failures:
                _emit(f"[auto-loop] Reached max consecutive failures ({config.max_failures}); stopping.")
                return 1
            if config.max_no_op > 0 and consecutive_no_op >= config.max_no_op:
                _emit(f"[auto-loop] Reached max consecutive no-op iterations ({config.max_no_op}); stopping.")
                return 0

            executed += 1
            if (config.max_iterations == 0 or executed < config.max_iterations) and config.cooldown_seconds > 0:
                if stop_file.exists():
                    _emit(f"[auto-loop] Stop sentinel detected ({stop_file}); exiting cleanly.")
                    return 0
                time.sleep(config.cooldown_seconds)

    return 0


class _NullContext:
    def __enter__(self) -> "_NullContext":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        return None


def continue_next_command(args: argparse.Namespace) -> int:
    """Self-driving continuation entrypoint for standalone sessions."""
    repo_root = Path(args.repo_root).resolve()
    auto_dir = repo_root / AUTO_LOOP_DIR_NAME
    auto_dir.mkdir(parents=True, exist_ok=True)
    stop_file = auto_dir / "STOP"
    lock_file = auto_dir / "loop.lock"
    handoff_file = auto_dir / "handoff.md"
    state_file = auto_dir / "state.json"

    if os.environ.get("AUTO_LOOP_MANAGED") == "1":
        _emit("[continue-next] Running inside managed run-loop; outer loop will start the next session.")
        return 0

    if stop_file.exists():
        _emit(f"[continue-next] Stop sentinel exists ({stop_file}); not launching next session.")
        return 0

    if lock_file.exists():
        existing = _read_json_safe(lock_file)
        pid = existing.get("pid") if isinstance(existing, dict) else None
        if isinstance(pid, int) and is_pid_running(pid):
            _emit(f"[continue-next] Active loop lock detected (pid={pid}); skipping duplicate launch.")
            return 0

    if args.remaining <= 0:
        _emit("[continue-next] Remaining iteration budget is 0; chain complete.")
        return 0

    state = _read_json_safe(state_file)
    if not isinstance(state, dict):
        state = {"total_iterations": 0, "history": []}

    current_iter = int(state.get("total_iterations", 0)) + 1
    cli_choice = args.cli
    if cli_choice == "auto":
        last_cli = state.get("last_cli")
        cli_choice = "agy" if last_cli == "codex" else "codex"

    if args.next_step or args.completed:
        handoff_lines = [
            f"# Self-Driving Handoff (Triggered before iteration `{current_iter:03d}`)",
            "",
            f"- **Updated**: {now_iso()}",
            f"- **Commit**: `{args.commit_sha or git_head_sha(repo_root)}`",
            f"- **Completed**: {args.completed or '(see recent git log)'}",
            f"- **Next Step**: {args.next_step or 'Continue KMP Pi Agent iteration and bidirectional doc sync.'}",
            "",
        ]
        handoff_file.write_text("\n".join(handoff_lines), encoding="utf-8")

    cmd = [
        sys.executable,
        str(Path(__file__).resolve()),
        "run",
        "--repo-root",
        str(repo_root),
        "--cli",
        cli_choice,
        "--max-iterations",
        str(args.remaining),
        "--goal",
        args.goal or DEFAULT_GOAL,
        "--codex-sandbox",
        args.codex_sandbox,
        "--agy-mode",
        args.agy_mode,
        "--commit-policy",
        args.commit_policy,
        "--verify-cmd",
        args.verify_cmd,
        "--timeout-seconds",
        str(args.timeout_seconds),
    ]
    if args.codex_model:
        cmd.extend(["--codex-model", args.codex_model])
    if args.codex_effort:
        cmd.extend(["--codex-effort", args.codex_effort])
    if args.agy_model is not None:
        cmd.extend(["--agy-model", args.agy_model])
    if args.agy_effort:
        cmd.extend(["--agy-effort", args.agy_effort])
    if args.auto_push:
        cmd.append("--auto-push")
    if args.dry_run:
        cmd.append("--dry-run")
        _emit(f"[continue-next] Dry-run spawn command: {' '.join(cmd)}")
        return 0

    if not args.detach:
        return subprocess.call(cmd, cwd=str(repo_root))

    log_path = auto_dir / f"detached-chain-{dt.datetime.now().strftime('%Y%m%d-%H%M%S')}.log"
    creation_flags = 0
    if is_windows():
        creation_flags = (
            getattr(subprocess, "DETACHED_PROCESS", 0)
            | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
            | getattr(subprocess, "CREATE_NO_WINDOW", 0)
        )
    with log_path.open("w", encoding="utf-8") as log_f:
        proc = subprocess.Popen(
            cmd,
            cwd=str(repo_root),
            stdin=subprocess.DEVNULL,
            stdout=log_f,
            stderr=subprocess.STDOUT,
            start_new_session=not is_windows(),
            creationflags=creation_flags,
            close_fds=True,
        )
    _emit(f"[continue-next] Spawned next session loop (pid={proc.pid}, cli={cli_choice}, remaining={args.remaining}, log={log_path}).")
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="KMP Pi Agent Codex & Antigravity CLI auto-loop engine")
    sub = parser.add_subparsers(dest="command", required=True)

    run_p = sub.add_parser("run", help="Run autonomous fresh-session iteration loop")
    run_p.add_argument("--repo-root", default=".")
    run_p.add_argument("--cli", choices=["codex", "agy", "alternate"], default="alternate")
    run_p.add_argument("--alternate-start", choices=["codex", "agy"], default="codex")
    run_p.add_argument("--max-iterations", type=int, default=5)
    run_p.add_argument("--start-iteration", type=int, default=None)
    run_p.add_argument("--mode", choices=["drive", "review"], default="drive")
    run_p.add_argument("--review-every", type=int, default=3)
    run_p.add_argument("--goal", default=DEFAULT_GOAL)
    run_p.add_argument("--codex-bin", default=None)
    run_p.add_argument(
        "--codex-sandbox",
        choices=["bypass", "approve-for-me", "workspace-write", "danger-full-access", "read-only"],
        default="bypass",
    )
    run_p.add_argument("--codex-model", default=None)
    run_p.add_argument("--codex-effort", default=None)
    run_p.add_argument("--agy-bin", default=None)
    run_p.add_argument("--agy-mode", choices=["accept-edits", "auto", "plan"], default="accept-edits")
    run_p.add_argument("--agy-skip-permissions", action=argparse.BooleanOptionalAction, default=True)
    run_p.add_argument("--agy-model", default=DEFAULT_AGY_MODEL)
    run_p.add_argument("--agy-effort", default=None)
    run_p.add_argument(
        "--commit-policy",
        choices=["agent-or-script", "agent-only", "script-only", "none"],
        default="agent-or-script",
    )
    run_p.add_argument("--verify-cmd", default="auto")
    run_p.add_argument("--auto-push", action="store_true", default=False)
    run_p.add_argument("--cooldown-seconds", type=int, default=3)
    run_p.add_argument("--timeout-seconds", type=int, default=1800)
    run_p.add_argument("--heartbeat-seconds", type=int, default=30)
    run_p.add_argument("--max-failures", type=int, default=3)
    run_p.add_argument("--max-no-op", type=int, default=2)
    run_p.add_argument("--stream-output", action="store_true", default=False)
    run_p.add_argument("--dry-run", action="store_true", default=False)
    run_p.add_argument("--reset-state", action="store_true", default=False)

    cont_p = sub.add_parser("continue-next", help="Trigger next fresh session from a standalone agent turn")
    cont_p.add_argument("--repo-root", default=".")
    cont_p.add_argument("--cli", choices=["auto", "codex", "agy", "alternate"], default="auto")
    cont_p.add_argument("--remaining", type=int, default=3)
    cont_p.add_argument("--goal", default=DEFAULT_GOAL)
    cont_p.add_argument("--next-step", default="")
    cont_p.add_argument("--completed", default="")
    cont_p.add_argument("--commit-sha", default="")
    cont_p.add_argument(
        "--codex-sandbox",
        choices=["bypass", "approve-for-me", "workspace-write", "danger-full-access", "read-only"],
        default="bypass",
    )
    cont_p.add_argument("--agy-mode", choices=["accept-edits", "auto", "plan"], default="accept-edits")
    cont_p.add_argument(
        "--commit-policy",
        choices=["agent-or-script", "agent-only", "script-only", "none"],
        default="agent-or-script",
    )
    cont_p.add_argument("--verify-cmd", default="auto")
    cont_p.add_argument("--codex-model", default=None)
    cont_p.add_argument("--codex-effort", default=None)
    cont_p.add_argument("--agy-model", default=DEFAULT_AGY_MODEL)
    cont_p.add_argument("--agy-effort", default=None)
    cont_p.add_argument("--auto-push", action="store_true", default=False)
    cont_p.add_argument("--timeout-seconds", type=int, default=1800)
    cont_p.add_argument("--detach", action=argparse.BooleanOptionalAction, default=True)
    cont_p.add_argument("--dry-run", action="store_true", default=False)

    return parser


def main(argv: list[str] | None = None) -> int:
    _configure_stdio()
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    if args.command == "run":
        config = LoopConfig(
            repo_root=Path(args.repo_root).resolve(),
            cli=args.cli,
            alternate_start=args.alternate_start,
            max_iterations=args.max_iterations,
            mode=args.mode,
            review_every=args.review_every,
            goal=args.goal,
            codex_bin=args.codex_bin,
            codex_sandbox=args.codex_sandbox,
            codex_model=args.codex_model,
            codex_effort=args.codex_effort,
            agy_bin=args.agy_bin,
            agy_mode=args.agy_mode,
            agy_skip_permissions=args.agy_skip_permissions,
            agy_model=args.agy_model,
            agy_effort=args.agy_effort,
            commit_policy=args.commit_policy,
            verify_cmd=args.verify_cmd,
            auto_push=args.auto_push,
            cooldown_seconds=args.cooldown_seconds,
            timeout_seconds=args.timeout_seconds,
            max_failures=args.max_failures,
            max_no_op=args.max_no_op,
            dry_run=args.dry_run,
            reset_state=args.reset_state,
            stream_output=args.stream_output,
            start_iteration=args.start_iteration,
            heartbeat_seconds=max(0, args.heartbeat_seconds),
        )
        return run_loop(config)
    if args.command == "continue-next":
        return continue_next_command(args)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
