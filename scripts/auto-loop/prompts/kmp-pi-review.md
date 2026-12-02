你正在对 **KMP Pi Agent** 执行专门的**双向 Review 与架构/实施文档同步**轮次（运行 ID：`{{RUN_ID}}`，第 `{{ITERATION}}` 轮{{MAX_ITERATIONS_LABEL}}，执行 CLI：`{{CLI_NAME}}`）。

## 本轮核心目标

{{CUSTOM_GOAL}}

本轮重点不是盲目堆叠新功能，而是对**已实现代码、测试、架构蓝图、阶段规格、`AGENTS.MD` 与 `CHANGELOG.md`** 进行彻底的双向审查、缺陷修复与一致性同步。

### 当前仓库与交接状态

- 当前 Git 分支与工作区：
```text
{{GIT_STATE}}
```
- 上一轮交接上下文：
```markdown
{{HANDOFF_CONTEXT}}
```

## 审查与同步清单

1. **加载基线文档**：阅读 `AGENTS.MD`、`docs/code-style-guide.md`、`docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md`、已实现阶段与当前阶段 spec、以及 `CHANGELOG.md`。
2. **代码 <-> 上游 `pi/` <-> 规格 双向审查**：
   - 检查已实现模块的公开 API、事件模型、错误分类、取消/并发安全、边界条件与测试覆盖是否严格匹配规格与上游参考语义；
   - 修复发现的逻辑缺陷、边界漏洞、命名漂移、冗余代码或缺失的回归测试；
   - 将代码中已确立的精确契约、实际模块依赖、验收命令与实测结果反向同步回 `docs/designs/kmp-pi-architecture.md` 和 `docs/specs/kmp-pi/*.md`。
3. **工程与格式核查**：检查 `.editorconfig`、`settings.gradle.kts`、`gradle/libs.versions.toml`、`README.md` 与 `AGENTS.MD` 之间是否存在描述过时或断链。
4. **运行完整校验**：执行 `.\gradlew.bat --offline clean build projects`（或 `./gradlew --offline clean build projects`）与受影响模块测试，确认 100% 通过。
5. **更新记录并自动提交**：更新 `CHANGELOG.md` 并执行 `git add` + `git commit`（不执行 `git push`）。

{{CONTINUATION_INSTRUCTION}}

请在最终回复末尾严格输出 `auto-loop-result` JSON 代码块：

```json auto-loop-result
{
  "status": "continue",
  "focus": "本轮双向 Review 与文档同步范围",
  "completed_summary": "发现并修复的问题与文档同步摘要",
  "docs_synced": ["docs/...", "CHANGELOG.md"],
  "checks_run": [".\\gradlew.bat --offline clean build projects"],
  "checks_passed": true,
  "commit_sha": "短 SHA 或空字符串",
  "next_step": "下一轮新会话建议继续实现的功能切片",
  "blockers": []
}
```

