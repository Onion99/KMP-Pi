# 阶段 5 · 交互终端和多端宿主

将同一个 `AgentSession` 接入 JVM 交互模式与新的 Compose 客户端。交互行为参考 `pi/packages/coding-agent/src/modes/interactive/` 和 `pi/packages/tui/`。

## 终端与应用

1. 在 `:pi-cli` 添加交互入口，显示流式文本、工具进度、执行结果、输入队列和会话树。使用 SDK 提交、取消、恢复和切换分支。print、JSON 和 RPC 继续使用各自的输出适配器。
2. 新建 `:pi-app` 并配置 Compose Desktop、Android 与 iOS 所需目标。宿主组装 `AgentSession`，ViewModel 将会话快照和增量映射为只读界面状态。界面交付工作区选择、模型选择、消息、工具确认与文件 diff。
3. 在公共模块启用对应的 Android 和 iOS target。Desktop 访问选定项目目录。Android 和 iOS 访问应用目录或由用户授予的工作区，工具列表随平台权限变化。
4. 桌面和移动宿主复用 `:pi-provider-http`。宿主提供适用的 Ktor 引擎、模型配置和凭据访问实现。网络中断时显示结构化错误，会话历史与当前分支仍可浏览。

| 平台边界 | 实施 |
| --- | --- |
| 会话与文件 | 保持同一 JSONL 会话格式。宿主管理数据目录和工作区访问；权限撤销反映到下一次工具选择。 |
| 凭据 | 由各宿主注入，桌面可以从环境读取，移动宿主使用系统凭据存储。 |
| 生命周期 | 界面取消与会话卸载通过 SDK 关闭路径；挂起或进程终止后从日志恢复可提交状态。 |
| 测试 | 终端与 Compose 使用同一合成会话和本地 HTTP 夹具，分别验证展示和平台输入。 |

## 验收

```sh
./gradlew :pi-cli:test :pi-app:desktopTest :pi-app:assembleDebug
```

- 交互终端与 Compose 验证流式消息、工具确认、取消、切换分支、断网和应用重启后的会话恢复。
- Android 验证工作区授权、权限撤销、后台返回和停止。iOS 在 macOS runner 上构建并运行模拟器 smoke test。
- 至少完成一轮 HTTP 模型调用、工具结果回灌及最终消息的端到端检查。
