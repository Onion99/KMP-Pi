# KMP Pi Agent

Kotlin Multiplatform implementation of [Pi](https://pi.dev), modeled directly on the TypeScript reference implementation under `./pi`.

All core libraries live in pure `commonMain` (Kotlin Multiplatform + Coroutines + Serialization + Ktor) and compile across **JVM**, **Android** (`com.android.kotlin.multiplatform.library`), **iOS** (`iosArm64`, `iosSimulatorArm64`, `iosX64`), **Desktop Native** (`macosArm64`, `linuxX64`, `mingwX64`), and **JS** (Node.js & Browser).

## Modules

| Module | Package | Responsibility |
| --- | --- | --- |
| [`:pi-schema`](pi-schema) | `dev.pi.schema` | JSON Schema Draft 2020-12 / 7 validator, `$ref` resolver, 3-pass LLM argument coercer, and Kotlin schema DSL builders |
| [`:pi-ai`](pi-ai) | `dev.pi.ai` | Unified message/content/usage model, transcript replay & tool-delta helpers, streaming `EventStream`, UTF-8 `SseDecoder`, context overflow detection, model catalog/registry, authentication (`~/.pi/agent/auth.json`, OpenAI ChatGPT/Codex OAuth PKCE & Device Code, Gemini/Vertex AI login), official JVM SDK adapters (`com.openai:openai-java`, `com.google.genai:google-genai`), and pure-KMP Ktor SSE adapters (`openai-completions`, `openai-responses`, `openai-codex-responses`, `anthropic-messages`, `google-generative-ai`, `google-vertex`, `faux`) |
| [`:pi-agent-core`](pi-agent-core) | `dev.pi.agent` | Core agent loop (`runAgentLoop` / `runAgentLoopContinue`), sequential & parallel tool execution, `beforeToolCall` / `afterToolCall` / `finishTurn` / `prepareRequest` hooks, truncated `length` tool safety, steering & follow-up queues, and reactive `Agent` (`StateFlow`) |
| [`:pi-mcp`](pi-mcp) | `dev.pi.mcp` | Multiplatform Model Context Protocol (MCP) client: JSON-RPC 2.0 framing, stateful (`2025-11-25`..`2024-11-05`) & stateless (`2026-07-28`) negotiation, `StreamableHttpTransport` (JSON + SSE + `Mcp-Session-Id` + auth retry), `StdioTransport` (JVM/Android/Node.js), `InMemoryTransport`, OAuth 2.1 discovery/PKCE/DCR, config validation, deterministic `mcp__<server>__<tool>` naming, schema normalization, and 20 KiB middle-truncation output limits |
| [`:pi-tui`](pi-tui) | `dev.pi.tui` | Multiplatform differential Terminal UI library: ANSI/CJK width & wrapping utilities, `StdinBuffer` & Kitty/xterm/legacy key parser, keybindings, fuzzy matching, autocomplete, `TUI` regular/fullscreen differential renderer with overlays & layout engine (`VStack`, `HStack`, `ScrollView`), `Editor`, `Input`, `Markdown` (tables/code/lists/quotes), `SelectList`, `SettingsList`, `Loader`, `Box`, `VirtualTerminal`, and system terminals |
| [`:pi-coding-agent`](pi-coding-agent) | `dev.pi.coding` | Built-in workspace tools (`read`, `write`, `edit`, `bash`, `grep`, `find`, `ls`), Pi v3 JSONL tree `SessionManager` (branching, labels, compaction boundaries), context compaction, settings/context/skills/prompt-template loaders, `McpConfigLoader` / `McpManager` (`mcp.json` + MCP tool & resource adapters), `AgentSession` runtime, Kotlin SDK (`createAgentSession`), `pi auth` & `pi mcp` CLI, and interactive TUI / print / JSON / RPC modes |

## Target Platforms

| Target | Ktor HTTP Engine | FileSystem & Process | Credential Store |
| --- | --- | --- | --- |
| `jvm` | CIO + official OpenAI/Google SDKs | `java.nio.file` + `ProcessBuilder` | `~/.pi/agent/auth.json` |
| `android` (`minSdk 24`, `compileSdk 35`) | CIO | `java.io.File` + `ProcessBuilder` | `AndroidFileCredentialStore` + `AndroidAuthHooks` |
| `iosArm64` / `iosSimulatorArm64` / `iosX64` | Darwin | POSIX `FileSystem` (subprocess sandbox-disabled) | `NativeFileCredentialStore` + `AppleAuthHooks` |
| `macosArm64` / `linuxX64` / `mingwX64` | Darwin / CIO / WinHttp | POSIX `FileSystem` + `popen`/`_popen` | `NativeFileCredentialStore` |
| `js` (Node.js & Browser) | JS (`fetch`) | Node `fs`/`child_process` (in-memory fallback in browser) | `NodeFileCredentialStore` (in-memory fallback in browser) |

## Direct CLI Installation (`pi` & `pitest`)

Install standalone `pi` (no Gradle overhead, ~250ms startup, with JLine 3 Windows/macOS/Linux raw-mode TUI) and `pitest` (1-word fast test runner) into `~/.pi/bin` and User `PATH`:

```powershell
# Build & install `pi` and `pitest` into ~/.pi/bin + User PATH
powershell -ExecutionPolicy Bypass -File .\scripts\install-pi.ps1

# Then open a new terminal and run directly from any directory:
pi                                  # Launch interactive TUI (raw mode)
pi --demo                           # Launch offline demo TUI (no API key needed)
pi --fullscreen                     # Launch alternate-screen fullscreen TUI
pi -p "Summarize README.md"         # Single-shot print mode
pi auth login openai                # Log in via OAuth or API key
pi mcp list                         # List MCP servers & tools
```

## Fast Dev & Test Workflow (`pitest`)

```powershell
pitest                  # Fast JVM tests across all 6 modules (~3-5s)
pitest tui              # Run :pi-tui + InteractiveMode integration tests
pitest mcp              # Run :pi-mcp + coding-agent MCP integration tests
pitest watch            # Continuous watch mode (auto-reruns on file save)
pitest watch tui        # Continuous watch mode for TUI tests
pitest -k TuiCore       # Filter JVM tests by class/method pattern
pitest pi-ai            # Run jvmTest for a single module
pitest android          # Run Android host tests across all 6 modules
pitest js               # Run Node.js JS tests across all 6 modules
pitest native           # Run Windows MinGW native tests across all 6 modules
pitest all              # Full cross-platform check (JVM + Android + Native + JS)
pitest install          # Rebuild & update global `pi` CLI
pitest demo             # Rebuild & launch offline demo TUI
```

## Authentication (GPT & Gemini)

Credentials are saved in `~/.pi/agent/auth.json` (compatible with TS Pi) and automatically refreshed for OAuth tokens:

```powershell
# OpenAI / GPT (ChatGPT OAuth via browser PKCE, or pass --api-key for API key)
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login openai"
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login gpt --api-key"

# OpenAI Codex (ChatGPT OAuth browser PKCE or headless device code)
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login codex"

# Google Gemini (API key) & Google Vertex AI (API key / gcloud ADC / service account JSON)
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login gemini"
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login vertex"

# Z.AI / GLM Coding Plan API key (Global api.z.ai or China open.bigmodel.cn)
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login glm"
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login zai"
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth login zai-coding-cn"

# Inspect auth status & check credentials
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth status"
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth check --provider openai --json"
.\gradlew.bat :pi-coding-agent:jvmRun --args="auth logout openai"
```

## MCP Servers (`:pi-mcp`)

Configure MCP servers globally (`~/.pi/agent/mcp.json`) or per project (`<cwd>/.pi/mcp.json`):

```powershell
# Add an HTTP Streamable MCP server or local stdio MCP server
.\gradlew.bat :pi-coding-agent:jvmRun --args="mcp add docs --url https://docs.example.com/mcp"
.\gradlew.bat :pi-coding-agent:jvmRun --args="mcp add fs -l -- npx -y @modelcontextprotocol/server-filesystem ."

# List connected MCP servers & tools, authenticate via OAuth, or remove
.\gradlew.bat :pi-coding-agent:jvmRun --args="mcp list"
.\gradlew.bat :pi-coding-agent:jvmRun --args="mcp login docs"
.\gradlew.bat :pi-coding-agent:jvmRun --args="mcp remove fs -l"
```

## Interactive TUI & Agent CLI (`:pi-tui`)

```powershell
# Launch interactive TUI mode (slash commands: /help, /model, /thinking, /mcp, /tools, /stats, /compact, /new, /quit; !bash)
.\gradlew.bat :pi-coding-agent:jvmRun --args="--mode tui"

# Inspect CLI help / models
.\gradlew.bat :pi-coding-agent:jvmRun --args="--help"
.\gradlew.bat :pi-coding-agent:jvmRun --args="--list-models"

# Run non-interactive print / JSON / RPC modes
.\gradlew.bat :pi-coding-agent:jvmRun --args="-p --model openai/gpt-6.2-sol 'Summarize README.md'"
.\gradlew.bat :pi-coding-agent:jvmRun --args="-p --model google/gemini-2.5-pro 'Explain pi-ai architecture'"
.\gradlew.bat :pi-coding-agent:jvmRun --args="--mode json --no-session 'List project files'"
.\gradlew.bat :pi-coding-agent:jvmRun --args="--mode rpc --no-session"
```

Use `/tree` to browse the session. The arrow marks the selection and `*` marks the active entry.
Left moves to the parent, Right to the first child, and Home and End jump to the first and last entries.
Press Enter to switch or Esc to close. Use `/tree --summarize` to summarize the branch you leave.

## Streaming providers

Custom providers should call `stream.send(event)` from a producer coroutine and attach its job
with `stream.attachJob(job)`. The producer suspends when 64 intermediate events are queued.
Synchronous `push` throws `IllegalStateException` if the queue is full.

To receive all events, start a single `collect` or `asFlow()` collector before awaiting
`result()`. If the queue fills while only `result()` is waiting, the stream releases intermediate
events and keeps the terminal event. Use `ApiRegistry.complete` when you only need the final message.

## Build & Verify

```powershell
# Full multiplatform build & test verification across all 6 modules (JVM, Android Host, MinGW Native, JS Node, Linux/iOS/macOS KLIBs)
.\gradlew.bat clean check

# Explicitly cross-compile iOS Arm64 KLIBs across all modules
.\gradlew.bat compileKotlinIosArm64
```
