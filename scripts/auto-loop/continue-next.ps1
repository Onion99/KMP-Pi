[CmdletBinding()]
param(
    [ValidateSet("auto", "codex", "agy", "alternate")]
    [string]$Cli = "auto",
    [int]$Remaining = 3,
    [string]$Goal = "",
    [string]$NextStep = "",
    [string]$Completed = "",
    [string]$CommitSha = "",
    [ValidateSet("bypass", "approve-for-me", "workspace-write", "danger-full-access", "read-only")]
    [string]$CodexSandbox = "bypass",
    [string]$CodexModel = "",
    [string]$CodexEffort = "",
    [ValidateSet("accept-edits", "auto", "plan")]
    [string]$AgyMode = "accept-edits",
    [string]$AgyModel = "gemini-4-hydrogen-xhigh",
    [string]$AgyEffort = "",
    [ValidateSet("agent-or-script", "agent-only", "script-only", "none")]
    [string]$CommitPolicy = "agent-or-script",
    [string]$VerifyCmd = "auto",
    [switch]$AutoPush,
    [int]$TimeoutSeconds = 1800,
    [switch]$Wait,
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = (Resolve-Path (Join-Path $ScriptDir "..\..")).Path
$EnginePath = Join-Path $ScriptDir "lib\loop_engine.py"

$PythonCmd = Get-Command python -ErrorAction SilentlyContinue
if (-not $PythonCmd) {
    $PythonCmd = Get-Command python3 -ErrorAction SilentlyContinue
}
if (-not $PythonCmd) {
    throw "Python 3 is required."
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
    "continue-next",
    "--repo-root", $RepoRoot,
    "--cli", $Cli,
    "--remaining", "$Remaining",
    "--codex-sandbox", $CodexSandbox,
    "--agy-mode", $AgyMode,
    "--commit-policy", $CommitPolicy,
    "--verify-cmd", $VerifyCmd,
    "--timeout-seconds", "$TimeoutSeconds"
)

if (-not [string]::IsNullOrWhiteSpace($Goal)) { $ArgsList += @("--goal", $Goal) }
if (-not [string]::IsNullOrWhiteSpace($NextStep)) { $ArgsList += @("--next-step", $NextStep) }
if (-not [string]::IsNullOrWhiteSpace($Completed)) { $ArgsList += @("--completed", $Completed) }
if (-not [string]::IsNullOrWhiteSpace($CommitSha)) { $ArgsList += @("--commit-sha", $CommitSha) }
if (-not [string]::IsNullOrWhiteSpace($CodexModel)) { $ArgsList += @("--codex-model", $CodexModel) }
if (-not [string]::IsNullOrWhiteSpace($CodexEffort)) { $ArgsList += @("--codex-effort", $CodexEffort) }
if (-not [string]::IsNullOrWhiteSpace($AgyModel)) {
    $ArgsList += @("--agy-model", $AgyModel)
} elseif ($PSBoundParameters.ContainsKey("AgyModel")) {
    $ArgsList += @("--agy-model", "default")
}
if (-not [string]::IsNullOrWhiteSpace($AgyEffort)) { $ArgsList += @("--agy-effort", $AgyEffort) }
if ($AutoPush) { $ArgsList += "--auto-push" }
if ($Wait) { $ArgsList += "--no-detach" }
if ($DryRun) { $ArgsList += "--dry-run" }

& $PythonCmd.Source @ArgsList
exit $LASTEXITCODE

