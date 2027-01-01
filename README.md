<p align="center">
  <a href="README.zh.md">简体中文</a> · <strong>English</strong>
</p>

<p align="center">
  <img alt="Pik. AI moves fast. Go get some sleep." src="docs/assets/pik-promo-en.gif" width="100%" />
</p>

<div align="center">

A Kotlin Multiplatform coding agent inspired by [Pi](https://pi.dev).<br />
Hand your goal to an autonomous AI loop, then play games, watch shows, or sleep.

<p>
  <a href="https://github.com/Onion99/pik/releases"><img alt="GitHub Release" src="https://img.shields.io/github/v/release/Onion99/pik?style=flat-square&color=E86A58" /></a>
  <img alt="Kotlin Multiplatform" src="https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?style=flat-square&logo=kotlin&logoColor=white" />
  <img alt="JDK 17+" src="https://img.shields.io/badge/JDK-17%2B-4B5563?style=flat-square" />
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square" /></a>
</p>

[Quick start](#quick-start) &nbsp;·&nbsp; [Subscription CLI support](#subscription-cli-support) &nbsp;·&nbsp; [Loop mode and AST authoring](#loop-mode-and-ast-authoring)

</div>

<br />

## Quick start

Install the latest release from [GitHub Releases](https://github.com/Onion99/pik/releases):

```bash
curl -fsSL https://raw.githubusercontent.com/Onion99/pik/pik/scripts/install-release.sh | sh
```

On Windows:

```powershell
powershell -c "irm https://raw.githubusercontent.com/Onion99/pik/pik/scripts/install-release.ps1 | iex"
```

Or download an archive directly from [Releases](https://github.com/Onion99/pik/releases).

Start `pik` in your project directory. If you do not use a signed-in local CLI such as `codex` or `claude`, run `/login` first to connect a provider, then run `/model` to choose a model. Otherwise, pick your local CLI directly in `/model`. Give Pik a task, or run `/loop` to open Loop Studio.

<br />

---

<p align="center"><strong>Have fun, burn tokens, and waste nothing.</strong></p>

---

<br />

## Subscription CLI support

Pik takes over subscription-based CLIs already signed in on your machine, including Codex CLI, Claude CLI, Antigravity CLI, and custom ACP backends. You do not need to configure extra API keys.

## Loop mode and AST authoring

Loop mode organizes multi-role, multi-session collaboration into a composable AST (`LoopNode`) with Git worktree isolation and shared node context. Each plan uses five node types:

| Node | Purpose |
| --- | --- |
| `step` | Runs a single role step with an optional model override. |
| `sequence` | Runs child nodes in order. |
| `repeat` | Repeats its body until a stop condition is met. |
| `parallel` | Runs multiple tracks concurrently. |
| `branch` | Routes execution dynamically based on a verdict or blackboard value. |

Run `/loop` inside `pik` to assemble the AST visually in Loop Studio, have AI draft roles and a blueprint from one sentence, or write JSON by hand.

<details>
<summary>Minimal example: a Codex coder and Claude reviewer loop AST (JSON)</summary>

```json
{
	"id": "burn-tokens",
	"roles": {
		"coder": { "id": "coder", "cliBackend": "codex" },
		"reviewer": { "id": "reviewer", "cliBackend": "claude", "readOnly": true }
	},
	"root": {
		"type": "repeat",
		"id": "loop",
		"stopWhen": { "type": "verdict_in", "verdicts": ["APPROVED"], "fromStepId": "review" },
		"body": {
			"type": "sequence",
			"id": "round",
			"steps": [
				{ "type": "step", "id": "code", "roleId": "coder", "promptTemplate": "Advance implementation toward goal XXX" },
				{ "type": "step", "id": "review", "roleId": "reviewer", "promptTemplate": "Review changes and fix any issues" }
			]
		}
	}
}
```

</details>

>  If there's any remote work I can help out with, I'd be happy to pitch in and give it my all. Thanks for checking out this project and taking the time to read this.
