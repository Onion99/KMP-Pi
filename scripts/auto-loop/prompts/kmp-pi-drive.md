你正在以自主迭代模式开发 **KMP Pi Agent**（运行 ID：`{{RUN_ID}}`，第 `{{ITERATION}}` 轮{{MAX_ITERATIONS_LABEL}}，执行 CLI：`{{CLI_NAME}}`）。

## 核心驱动目标

{{CUSTOM_GOAL}}

## 第一步：按渐进式披露加载项目上下文

开始修改代码前，必须按顺序阅读以下文件（不要盲目全量扫描无关目录）：
1. [AGENTS.MD](AGENTS.MD)（强制工程规范与 DoD 三步走协议）
2. [docs/code-style-guide.md](docs/code-style-guide.md)（始终加载的编码规范）
3. [docs/designs/kmp-pi-architecture.md](docs/designs/kmp-pi-architecture.md)（架构蓝图、模块边界、平台路线）
4. [docs/specs/kmp-pi/README.md](docs/specs/kmp-pi/README.md)（阶段总览与当前状态）
5. [CHANGELOG.md](CHANGELOG.md) 最近条目以及当前活跃阶段的 spec 文档（如 `docs/specs/kmp-pi/02-provider-tools-cli.md` 等）
6. 若存在上游行为参照需要，仅按当前任务精准查阅 `pi/` 中对应的参考实现与测试文件（固定基线提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c`）。

### 当前仓库与交接状态

- 当前 Git 分支与工作区：
```text
{{GIT_STATE}}
```
- 上一轮交接上下文：
```markdown
{{HANDOFF_CONTEXT}}
```

## 第二步：选定本轮垂直切片并持续迭代实现

1. 根据 `docs/specs/kmp-pi/README.md` 与上一轮交接记录，识别当前最需要推进的**单一、可验证、可完整交付的垂直切片**（不要一次铺开过多阶段导致半成品）。
2. 如果当前阶段已完成，开启下一阶段的首个垂直切片，或补齐高价值边界用例与兼容性夹具。
3. 严格遵守 Kotlin Multiplatform 架构边界与 `.editorconfig`（UTF-8、4 空格缩进、末尾换行、`KOTLIN_OFFICIAL`）：
   - `commonMain` 保持平台无关，JVM/平台适配器放在对应 source set 或宿主模块；
   - 复用 `gradle/libs.versions.toml` 中的依赖（如新增依赖，先检查版本目录与构建基线）；
   - 使用结构化协程、类型化错误与不可变快照，补充高质量的 `commonTest` / `jvmTest` 自包含测试。

## 第三步：双向 Review 与文档同步（强制）

在代码实现与测试前后，必须执行**双向 Review**：
1. **文档 -> 代码 Review**：对照 `docs/designs/kmp-pi-architecture.md` 和对应 `docs/specs/kmp-pi/XX-*.md` 的每条验收标准与契约，检查现有及新增代码是否存在遗漏、契约偏移、并发/取消漏洞或命名不一致，发现即修复。
2. **代码 -> 文档 Review**：若实现中发现原设计/实施文档存在缺失细节、接口签名前后不一致、新增模块或命令变更、阶段状态推进（如部分完成或已完成），**必须同步更新** `docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md`、`docs/specs/kmp-pi/XX-*.md`（将实际运行的验证命令、测试结果与行为边界回填到文档）。
3. **规范自检**：若引入了新的模块、工程约束或工具约定，同步检查 `AGENTS.MD` 与 `docs/code-style-guide.md`。

## 第四步：编译、测试与规范验证

- 在 Windows 环境下优先使用 `.\gradlew.bat --offline ...` 运行受影响模块测试与 `clean build projects`（Unix 下使用 `./gradlew --offline ...`）；仅在显式新增外部依赖且离线缓存缺失时再去掉 `--offline`。
- 确认所有测试真实通过（禁止跳过断言或提交未编译代码）。
- 确认 `git status` 中没有 `.auto-loop/`、临时文件或 `pi/` 检出污染。

## 第五步：更新 CHANGELOG 并自动提交代码

1. 按 `AGENTS.MD` 规范更新 `CHANGELOG.md`，以当天日期 `## [{{TODAY_DATE}}] - <简述>` 补充/追加本轮改动（包含 `[新增]` / `[修复]` / `[修改]` / `[文档]` 说明）。
2. 检查 `git status` 与 `git diff --stat`，确认所有相关代码、测试、`docs/` 与 `CHANGELOG.md` 都在变更范围内。
3. 使用清晰的 commit message（如 `feat(pi-provider-http): ...` 或 `docs(specs): ...`）执行 `git add` 与 `git commit`（不要执行 `git push`）。
4. 若确实因只读沙盒权限导致无法执行 `git commit`，请在输出 JSON 中如实说明，外部循环控制器会执行兜底校验与提交。

## 第六步：继续下一轮新会话与结构化交接

{{CONTINUATION_INSTRUCTION}}

请在最终回复的末尾严格附带如下 JSON 结果块（供自循环控制器解析并传递给下一轮新会话）：

```json auto-loop-result
{
  "status": "continue",
  "focus": "本轮完成的核心模块或切片简述",
  "completed_summary": "本轮代码实现、双向 Review 发现与修复摘要",
  "docs_synced": ["docs/...", "CHANGELOG.md"],
  "checks_run": [".\\gradlew.bat --offline ..."],
  "checks_passed": true,
  "commit_sha": "若已提交填写短 SHA，否则留空",
  "next_step": "下一轮新会话最应该接续推进的具体切片与注意点",
  "blockers": []
}
```

字段约定：
- `status` 仅允许 `"continue"`（还有后续阶段或待完善项）、`"done"`（蓝图全部阶段与验证均已完成，无需继续循环）或 `"blocked"`（遇到无法自行解决的外部阻塞）。

