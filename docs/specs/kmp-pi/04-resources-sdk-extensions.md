# 阶段 4 · 项目资源、Kotlin SDK 与扩展

将资源发现、运行钩子和 MCP 接到 `AgentSession`。CLI 与嵌入式调用使用同一套规则。上游依据为 `pi/packages/coding-agent/src/core/resource-loader.ts`、`core/sdk.ts`、`core/extensions/` 及 `docs/configuration.md`、`docs/skills.md`、`docs/mcp.md`。

## 资源发现

1. 新增 `:pi-resources`。宿主传入用户配置目录、工作区和信任状态。设置合并顺序为默认值、用户配置、受信任的项目配置、显式运行参数。每项有效设置可查询来源。
2. 读取用户上下文及从工作区根到 cwd 的指令文件。在同一目录按 `AGENTS.override.md`、`AGENTS.md`、`AGENTS.MD`、`CLAUDE.md`、`CLAUDE.MD` 的顺序取首个存在项。提示词记录文件来源，宿主将目录指令作为上下文文本。
3. 从许可目录读取 `SKILL.md` 和 prompt templates。发现时从 frontmatter 取 Skill 名称、说明和路径，并给出重名或无效格式诊断。运行时只将 Skill 描述放入基础提示，选中时加载完整内容。模板在用户输入进入会话前展开。
4. 通过经校验的资源路径和稳定排序生成资源快照。在一次运行开始时固定快照。修改设置或信任状态后，下一次提交读取新快照。项目文件提供的资源无法授予工具权限。

项目侧 `.pi/` 配置、模板、Skill 和扩展的装载以宿主信任决定为前提。非交互模式从已保存的决定或显式设置获取项目授权。

## SDK 和生命周期

在阶段 3 的 `AgentSession.attach` 基础上扩展 Kotlin SDK 工厂。SDK 配置包含 provider、会话存储、工作区、注册工具、资源解析、权限委托，以及可选的自动压缩预算与单次超限恢复开关。SDK 复用 `promptWithSessionEvents`、`steer`、`followUp`、`abortAndJoin`、`planContext`、`compact`、空闲时的 `setModel`（宿主提供 provider、模型、预算及超限恢复开关）和 `setLeaf`，以 `SessionSettled` 等待会话收尾，再提供关闭入口。通过 `project().runDiagnostics` 向宿主交还历史异常、终态未知及已保存的未消费队列；跨进程关联使用开始条目 ID，恢复不自动重放。关闭释放运行作用域、provider 会话、订阅和扩展资源。 [会话收尾事件](03-sessions-context-rpc.md#会话收尾事件) · [提示前自动压缩](03-sessions-context-rpc.md#提示前自动压缩) · [超限恢复与单次重试](03-sessions-context-rpc.md#超限恢复与单次重试) · [运行时模型切换](03-sessions-context-rpc.md#运行时模型切换) · [运行时分支选择](03-sessions-context-rpc.md#运行时分支选择)

首批扩展使用 Kotlin 注册接口，支持提供工具、命令，以及会话开始、输入转换、工具调用和工具结果钩子。按明确顺序执行钩子，拒绝和超时走类型化结果。执行前的宿主授权总是生效。扩展版本与 SDK 版本一起记录，宿主显式装配扩展。

## MCP 接入

将 MCP client 封装成工具注册适配器。首批支持 JVM stdio 和显式配置的 Streamable HTTP。通过固定测试服务验证握手、工具发现和调用，再发布适配器。配置中保存服务名、传输方式和允许工具，凭据由宿主提供。

- 工具名由服务和原始工具名生成确定的受限标识，启动时报告冲突。
- 请求按同一工具策略授权并传递取消和超时。服务断开时相关调用返回结构化失败。
- 工具列表更新在下一个模型请求的快照生效。会话关闭时关闭连接及本地服务进程。

## 验收

```sh
./gradlew :pi-resources:jvmTest :pi-runtime:jvmTest :pi-cli:test
```

- 用临时目录覆盖同目录覆盖规则、多级指令合并、越界资源、未知信任决定和重复 Skill 名。核对非交互授权状态下的行为。
- 同一输入走 Kotlin SDK 与 CLI，得到一致的模型请求和运行结果。记录扩展收到的调用顺序、拒绝及关闭行为。
- 用本地测试服务验证工具发现、并发会话的权限隔离、列表更新、调用失败和进程关闭。
