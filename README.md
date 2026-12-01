# KMP Pi Agent

KMP Pi Agent 以 TypeScript 版 Pi 为行为基线，使用 Kotlin Multiplatform 实现 Agent 循环、模型流、工作区工具和可恢复会话。先交付桌面 JVM CLI，再把同一运行时接入 Kotlin SDK、Compose Desktop、Android 和 iOS。

当前仓库包含 Kotlin/Gradle 构建基线、Pi 源码参考和实施文档。阶段 1 新建运行时模块，阶段 2 通过 Ktor 接入 HTTP 模型服务并交付 CLI。

## 开发文档

- [架构蓝图](docs/designs/kmp-pi-architecture.md)记录 TypeScript 对照、模块依赖、会话和平台边界。
- [分阶段实现](docs/specs/kmp-pi/README.md)列出阶段 0–6 的实现步骤、交付物和验收命令。
- [仓库整备](docs/specs/kmp-pi/00-repository-baseline.md)记录清理范围及 `pi/` 的固定检出方式。
- [工程规范](AGENTS.MD)和 [CHANGELOG](CHANGELOG.md)记录开发约定与版本历史。

## 验证构建基线

使用 JDK 21。在 Windows PowerShell 运行以下任务，项目清单当前显示根项目 `kmp-pi`。

```powershell
.\gradlew.bat clean build projects
```

在 macOS 和 Linux 上使用 `./gradlew` 运行相同任务。

## 许可证

项目许可证见 [LICENSE](LICENSE)。上游 Pi 的来源与固定版本见 [架构蓝图](docs/designs/kmp-pi-architecture.md)。
