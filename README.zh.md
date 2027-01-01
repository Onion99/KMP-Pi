<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/assets/pik-hero-dark.svg" />
    <source media="(prefers-color-scheme: light)" srcset="docs/assets/pik-hero-light.svg" />
    <img alt="Pik — AI发展太快了，咱们好好睡觉吧。" src="docs/assets/pik-hero-light.svg" width="100%" />
  </picture>
</p>

<div align="center">

参考 [Pi](https://pi.dev) 实现的 Kotlin Multiplatform 编码 Agent。<br />
把目标交给AI自主循环，然后打游戏、看剧或睡大觉。

<p>
  <a href="https://github.com/Onion99/pik/releases"><img alt="GitHub Release" src="https://img.shields.io/github/v/release/Onion99/pik?style=flat-square&color=E86A58" /></a>
  <img alt="Kotlin Multiplatform" src="https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?style=flat-square&logo=kotlin&logoColor=white" />
  <img alt="JDK 17+" src="https://img.shields.io/badge/JDK-17%2B-4B5563?style=flat-square" />
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square" /></a>
</p>

[启动开玩](#启动开玩) &nbsp;·&nbsp; [CLI 模式支持](#cli-模式支持) &nbsp;·&nbsp; [Loop 模式与 AST 编写](#loop-模式与-ast-编写)

</div>

<br />

## 启动开玩

从 [GitHub Releases](https://github.com/Onion99/pik/releases) 一键安装最新版：

```bash
curl -fsSL https://raw.githubusercontent.com/Onion99/pik/pik/scripts/install-release.sh | sh
```

Windows：

```powershell
powershell -c "irm https://raw.githubusercontent.com/Onion99/pik/pik/scripts/install-release.ps1 | iex"
```

也可以直接前往 [Releases 页面](https://github.com/Onion99/pik/releases) 下载对应压缩包。

在项目目录运行 `pik` 进入界面。若不使用本机已登录的 CLI（如 `codex`、`claude`），先运行 `/login` 登录服务商或配置密钥，再运行 `/model` 选择模型；若已登录本机 CLI，可直接在 `/model` 中选用。配置好后即可直接提需求，或输入 `/loop` 打开可视化编排挂机。


<br />

---

<p align="center"><strong>一边娱乐，一边燃烧，杜绝浪费。</strong></p>

---

<br />

## CLI 模式支持

直接接管本机已登录的订阅制 CLI

## Loop 模式与 AST 编写

Loop 模式把多角色、多会话协作组织成一棵可递归组合的 AST（`LoopNode`），支持 Git worktree 隔离与节点上下文协作，由 5 种节点构成：

| 节点 | 作用 |
| --- | --- |
| `step` | 执行单个角色步骤，可独立指定模型 |
| `sequence` | 顺序执行节点 |
| `repeat` | 条件停止和循环执行 |
| `parallel` | 并发执行 |
| `branch` | 动态分支 |

在 `pik` 中输入 `/loop` 可在 Loop Studio 里可视化拼装 AST，也可让 AI 生成完整角色与 AST 蓝图，或者可以手写JSON。

<details>
<summary>查看极简示例：codex 写、claude 审循环 AST（JSON）</summary>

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
				{ "type": "step", "id": "code", "roleId": "coder", "promptTemplate": "推进XXX目标实现" },
				{ "type": "step", "id": "review", "roleId": "reviewer", "promptTemplate": "审查改动，修正问题" }
			]
		}
	}
}
```

</details>


>  If there's any remote work I can help out with, I'd be happy to pitch in and give it my all. Thanks for checking out this project and taking the time to read this.
