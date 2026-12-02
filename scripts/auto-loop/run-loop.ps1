[CmdletBinding()]
param(
    [ValidateSet("codex", "agy", "alternate")]
    [string]$Cli = "alternate",

    [ValidateSet("codex", "agy")]
    [string]$AlternateStart = "codex",

    [int]$MaxIterations = 5,
    [int]$StartIteration = 0,

    [ValidateSet("drive", "review")]
    [string]$Mode = "drive",

    [int]$ReviewEvery = 3,
    [string]$Goal = "",

    [string]$CodexBin = "",
    [ValidateSet("bypass", "approve-for-me", "workspace-write", "danger-full-access", "read-only")]
    [string]$CodexSandbox = "bypass",
    [string]$CodexModel = "",
    [string]$CodexEffort = "",

    [string]$AgyBin = "",
    [ValidateSet("accept-edits", "auto", "plan")]
    [string]$AgyMode = "accept-edits",
    [switch]$NoAgySkipPermissions,
    [string]$AgyModel = "gemini-4-hydrogen-xhigh",
    [string]$AgyEffort = "",

    [ValidateSet("agent-or-script", "agent-only", "script-only", "none")]
    [string]$CommitPolicy = "agent-or-script",
    [string]$VerifyCmd = "auto",
    [switch]$AutoPush,

    [int]$CooldownSeconds = 3,
    [int]$TimeoutSeconds = 1800,
    [int]$HeartbeatSeconds = 30,
    [int]$MaxFailures = 3,
    [int]$MaxNoOp = 2,

    [switch]$StreamOutput,
    [switch]$DryRun,
    [switch]$ResetState,
    [switch]$Help
)

$ErrorActionPreference = "Stop"

if ($Help) {
    Write-Host @"
KMP Pi Agent Codex & Antigravity CLI Auto-Loop (PowerShell)

Usage:
  powershell -ExecutionPolicy Bypass -File scripts/auto-loop/run-loop.ps1 [options]

Options:
  -Cli <codex|agy|alternate>      CLI backend per iteration (default: alternate)
  -AlternateStart <codex|agy>     Starting CLI when -Cli alternate (default: codex)
  -MaxIterations <N>              Max iterations to run, 0 for unlimited (default: 5)
  -StartIteration <N>             Override starting iteration number
  -Mode <drive|review>            Prompt mode: drive or pure review (default: drive)
  -ReviewEvery <N>                Run review mode every Nth iteration, 0 disables (default: 3)
  -Goal <text>                    Override default driving prompt goal
  -CodexSandbox <mode>            bypass|approve-for-me|workspace-write|danger-full-access|read-only (default: bypass)
  -CodexModel <model>             Override Codex model
  -CodexEffort <effort>           Override Codex reasoning effort
  -AgyMode <mode>                 accept-edits|auto|plan (default: accept-edits)
  -NoAgySkipPermissions           Do not pass --dangerously-skip-permissions to agy
  -AgyModel <model>               Override agy model (default: gemini-4-hydrogen-xhigh)
  -AgyEffort <effort>             Override agy effort (low|medium|high|xhigh|max)
  -CommitPolicy <policy>          agent-or-script|agent-only|script-only|none (default: agent-or-script)
  -VerifyCmd <cmd>                Verification command before fallback commit: auto|none|<cmd> (default: auto)
  -AutoPush                       Push commits after each successful iteration
  -CooldownSeconds <N>            Pause between iterations (default: 3)
  -TimeoutSeconds <N>             Per-iteration CLI timeout in seconds (default: 1800)
  -HeartbeatSeconds <N>           Emit idle progress heartbeat every N seconds, 0 disables (default: 30)
  -StreamOutput                   Echo raw stdout/stderr lines live
  -DryRun                         Render prompt and preview exact CLI command without executing
  -ResetState                     Clear .auto-loop state, handoff, and STOP sentinel before starting
"@
    exit 0
}

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$EnginePath = Join-Path $ScriptDir "lib\loop_engine.py"

$PythonCmd = Get-Command python -ErrorAction SilentlyContinue
if (-not $PythonCmd) {
    $PythonCmd = Get-Command python3 -ErrorAction SilentlyContinue
}
if (-not $PythonCmd) {
    throw "Python 3 is required to run scripts/auto-loop/lib/loop_engine.py."
}

$env:PYTHONUTF8 = "1"
$env:PYTHONIOENCODING = "utf-8"
$env:PYTHONUNBUFFERED = "1"
try {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
} catch {
}

$ArgsList = @(
    $EnginePath,
    "run",
    "--repo-root", $RepoRoot,
    "--cli", $Cli,
    "--alternate-start", $AlternateStart,
    "--max-iterations", "$MaxIterations",
    "--mode", $Mode,
    "--review-every", "$ReviewEvery",
    "--codex-sandbox", $CodexSandbox,
    "--agy-mode", $AgyMode,
    "--commit-policy", $CommitPolicy,
    "--verify-cmd", $VerifyCmd,
    "--cooldown-seconds", "$CooldownSeconds",
    "--timeout-seconds", "$TimeoutSeconds",
    "--heartbeat-seconds", "$HeartbeatSeconds",
    "--max-failures", "$MaxFailures",
    "--max-no-op", "$MaxNoOp"
)

if ($StartIteration -gt 0) { $ArgsList += @("--start-iteration", "$StartIteration") }
if (-not [string]::IsNullOrWhiteSpace($Goal)) { $ArgsList += @("--goal", $Goal) }
if (-not [string]::IsNullOrWhiteSpace($CodexBin)) { $ArgsList += @("--codex-bin", $CodexBin) }
if (-not [string]::IsNullOrWhiteSpace($CodexModel)) { $ArgsList += @("--codex-model", $CodexModel) }
if (-not [string]::IsNullOrWhiteSpace($CodexEffort)) { $ArgsList += @("--codex-effort", $CodexEffort) }
if (-not [string]::IsNullOrWhiteSpace($AgyBin)) { $ArgsList += @("--agy-bin", $AgyBin) }
if (-not [string]::IsNullOrWhiteSpace($AgyModel)) {
    $ArgsList += @("--agy-model", $AgyModel)
} elseif ($PSBoundParameters.ContainsKey("AgyModel")) {
    $ArgsList += @("--agy-model", "default")
}
if (-not [string]::IsNullOrWhiteSpace($AgyEffort)) { $ArgsList += @("--agy-effort", $AgyEffort) }
if ($NoAgySkipPermissions) { $ArgsList += "--no-agy-skip-permissions" }
if ($AutoPush) { $ArgsList += "--auto-push" }
if ($StreamOutput) { $ArgsList += "--stream-output" }
if ($DryRun) { $ArgsList += "--dry-run" }
if ($ResetState) { $ArgsList += "--reset-state" }

& $PythonCmd.Source @ArgsList
exit $LASTEXITCODE

