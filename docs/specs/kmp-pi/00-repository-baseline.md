# 阶段 0 · 仓库整备

本阶段出清旧应用和原生推理构建，确立面向 Pi Agent 的 Kotlin/Gradle 基线。阶段 1 将创建 `:pi-ai` 与 `:pi-agent-core`。

## 清理范围

| 移除项 | 处理 |
| --- | --- |
| `cpp/`、`.gitmodules`、`.bazelrc.user` | 移除 LiteRT-LM 源码检出、Git 子模块登记、原生二进制、补丁与 Bazel 配置。 |
| `composeApp/`、`iosApp/`、`shared/`、`ui-theme/`、`data-model/`、`data-network/` | 移除旧应用、Room 历史、原生桥接、专用数据模型和界面资源。 |
| `build-logic/`、旧工作流与发布说明 | 移除旧应用构建和发布配置，清理对应的本机 SDK 设置、IDE 映射和构建输出。 |
| 旧应用文档、图标与脚本 | 移除旧产品的设计、开发指南、营销素材和图标脚本。 |

旧文件移入工作区外的本机归档。归档中的 LiteRT-LM 检出包含原 Git 元数据和 `runtime/components/sampler_factory.cc` 的本地修改，另存独立补丁。

KMP Pi Agent 的 Git 历史与变更记录从阶段 0 开始。原仓库的 Git 元数据保存在本机归档的 `previous-project.git`。 [CHANGELOG.md](../../../CHANGELOG.md)

阶段 0 的本地基线提交 `bd2cb0e` 与 GitHub 的初始提交 `55c7ed4` 合并到 `main`。项目采用远端初始提交中的 MIT 许可证。 [LICENSE](../../../LICENSE)

## 阶段 0 构建基线

根项目名为 `kmp-pi`。Gradle Wrapper、Kotlin Multiplatform、序列化插件及版本目录组成基线。阶段 0 的根构建配置基础任务。当前模块与验收记录见 [阶段总览](README.md)。

## 上游复现

`pi/` 通过根 `.gitignore` 忽略，供各工作区独立检出。已有工作区可用 `git -C pi rev-parse HEAD` 核对。新工作区在根目录执行：

```sh
git clone --no-checkout https://github.com/earendil-works/pi.git pi
git -C pi checkout --detach cb4589849c018d39d096ebe8b1ccf61a90579f7c
```

阶段 1 起从这份基线提取最小的合成兼容性夹具。Kotlin 常规测试通过固定输入与预期输出自包含运行。

对照审查使用固定提交中的文件。已有检出位于其他版本时，可以用 `git -C pi show <固定提交>:<文件路径>` 读取对应实现。 [固定上游版本](../../designs/kmp-pi-architecture.md#上游基线)

## 验证

- Windows JDK 21 下，`gradlew.bat --offline clean build projects` 通过，项目清单只有 `kmp-pi` 根项目。
- 使用相同的构建配置与版本目录在临时 KMP 工程编译 `commonMain` 和 `commonTest`。JVM 测试覆盖协程 Flow 与 JSON 序列化往返，测试通过。
- 核对主仓库的阶段 0 根提交、子模块清单、`pi/` 的固定提交，以及工程文档中的本地链接。
- 合并后运行 `git rev-parse HEAD:LICENSE 55c7ed4:LICENSE`，确认两份许可证的 Git 对象一致。
