<p align="center">
  <img alt="Kotlin Multiplatform" src="https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?style=flat-square&logo=kotlin&logoColor=white" />
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square" /></a>
</p>

# Pik

> **一边娱乐，一边燃烧 token。**

Pik 是参考 [Pi](https://pi.dev) 实现的 Kotlin Multiplatform 编码 Agent。把多轮修改、审查和验收交给后台自主循环，你去打游戏、看剧或摸鱼，让它自己把订阅额度烧完。

连敲输入本身也做了手感反馈，交互式 TUI 编辑器内置了弹道光标和烟花退格效果。

为了让你真正挂机烧起来，Pik 重点提供两项特性：[CLI 模式支持](#cli-模式支持)直接接管本机订阅制 CLI，[Loop 模式与 AST 编写](#loop-模式与-ast-编写)用清晰的语法树编排多角色自主循环。

## 启动开玩

需要 JDK 17 或更高版本。Windows 运行安装脚本，之后在任意项目目录启动 `pik` 即可：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\install-pik.ps1
pik
```

macOS 或 Linux 运行 `./gradlew installPik` 后执行 `pik`。想先离线体验界面手感，运行 `pik --demo`。

进入 TUI 后直接玩就行：`/cli` 或 `/model` 切换本机 CLI，`/loop` 打开可视化编排，扔个目标就可以挂机。

## CLI 模式支持

直接接管本机已登录的订阅制 CLI，支持 `codex`、`claude`、`agy` 以及自定义 ACP 后端。

- 默认剥离环境里的 API Key，优先消耗本地 CLI 订阅额度，不额外走 API 计费。
- 自动发现可用模型并绑定远端会话，支持 `ask`、`accept-edits`、`auto`、`plan`、`yolo` 五档权限策略，只读审查角色会自动收紧为 `plan`。
- 在 `pik` 里用 `/cli` 查看后端状态或切换权限，也可以用 `pik --cli codex` 直接指定后端启动。

## Loop 模式与 AST 编写

Loop 模式把多角色、多会话协作组织成一棵可递归组合的 AST（`LoopNode`），由 5 种节点构成：

| 节点 | 作用 |
| --- | --- |
| `step` | 执行单个角色步骤，可独立指定模型或 CLI、会话策略与验收命令 |
| `sequence` | 按顺序执行子节点 |
| `repeat` | 按停止条件和护栏循环执行子树 |
| `parallel` | 多条轨道并发执行，支持 Git worktree 隔离与黑板、邮箱协作 |
| `branch` | 按上一步结果或黑板状态动态分支 |

在 `pik` 中输入 `/loop` 可在 Loop Studio 里可视化拼装 AST，输入 `/loop draft` 可一句话让 AI 生成完整角色与 AST 蓝图，也可以手写 JSON。

一个极简的 `codex` 写、`claude` 审循环 AST 示例：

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
				{ "type": "step", "id": "code", "roleId": "coder", "promptTemplate": "推进实现" },
				{ "type": "step", "id": "review", "roleId": "reviewer", "promptTemplate": "审查改动，通过返回 APPROVED" }
			]
		}
	}
}
```
