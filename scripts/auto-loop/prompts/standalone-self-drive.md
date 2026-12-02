继续迭代和完善 KMP Pi Agent 实现，同时双向 Review 和同步修改 KMP Pi 架构设计和实施文档，完成自动提交代码并继续调用脚本开启新会话继续功能迭代。

请严格按以下协议执行本轮自主开发：

1. **按渐进式披露加载规范与设计文档**：
   - 先阅读 `AGENTS.MD`、`docs/code-style-guide.md`、`docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md`、`CHANGELOG.md` 最近条目，以及 `.auto-loop/handoff.md`（若存在）和最近 `git log -n 5 --oneline`。
   - 定位当前所处阶段与下一项未完成的最小可验收垂直切片，按需查阅对应 `docs/specs/kmp-pi/XX-*.md` 与 `pi/` 中的上游参考源码（基线提交 `cb4589849c018d39d096ebe8b1ccf61a90579f7c`）。
2. **代码实现与测试验证**：
   - 遵循 `.editorconfig` 与 `docs/code-style-guide.md`，实现或完善该垂直切片及自包含测试（`commonTest` / `jvmTest`）。
   - 在 Windows 下运行 `.\gradlew.bat --offline ...`（或 Unix 下 `./gradlew --offline ...`）完成相关模块测试及 `clean build projects`，确保全部通过（仅在新增外部依赖且本地无缓存时省略 `--offline`）。
3. **双向 Review 与文档同步（DoD 强制）**：
   - **设计 -> 代码**：核对架构边界、公共契约、错误处理、取消语义和验收条目的落实情况，修复不一致。
   - **代码 -> 设计**：将实现中确认的模块边界、公共接口变更、阶段进度及实测命令结果同步更新到 `docs/designs/kmp-pi-architecture.md`、`docs/specs/kmp-pi/README.md` 和对应 `docs/specs/kmp-pi/XX-*.md`。
   - 更新 `CHANGELOG.md`（格式 `## [YYYY-MM-DD] - 简述`）。
4. **自动提交代码**：
   - 检查 `git status` 与 `git diff --stat`，确保不提交 `.auto-loop/`、`pi/` 或构建产物。
   - 使用清晰的提交信息执行 `git add` 与 `git commit`（不执行 `git push`）。
5. **写入交接并开启下一轮新会话**：
   - 若环境变量 `AUTO_LOOP_MANAGED=1` 已设置，说明当前由 `run-loop` 外层控制器托管，只需输出 `auto-loop-result` JSON 块并正常结束本轮即可，无需手动拉起子进程。
   - 若当前为独立会话（未设置 `AUTO_LOOP_MANAGED=1`），且仍有下一阶段或待办项未完成，请在提交代码后调用续跑脚本开启全新会话继续迭代：
     - Windows PowerShell：`powershell -ExecutionPolicy Bypass -File scripts/auto-loop/continue-next.ps1 -Cli auto -NextStep "<下一轮目标>" -Completed "<本轮摘要>"`
     - Git Bash / Linux / macOS：`bash scripts/auto-loop/continue-next.sh --cli auto --next-step "<下一轮目标>" --completed "<本轮摘要>"`

