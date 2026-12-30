# Pik Agent

Kotlin Multiplatform implementation of [Pi](https://pi.dev), modeled directly on the TypeScript reference implementation under `./pi`.

All core libraries live in pure `commonMain` (Kotlin Multiplatform + Coroutines + Serialization + Ktor) and compile across **JVM**, **Android** (`com.android.kotlin.multiplatform.library`), **iOS** (`iosArm64`, `iosSimulatorArm64`, `iosX64`), **Desktop Native** (`macosArm64`, `linuxX64`, `mingwX64`), and **JS** (Node.js & Browser).

## Modules

| Module | Package | Responsibility |
| --- | --- | --- |
| [`:pik-schema`](pik-schema) | `dev.pik.schema` | JSON Schema Draft 2020-12 / 7 validator, `$ref` resolver, 3-pass LLM argument coercer, and Kotlin schema DSL builders |
| [`:pik-ai`](pik-ai) | `dev.pik.ai` | Unified message/content/usage model, transcript replay & tool-delta helpers, streaming `EventStream`, UTF-8 `SseDecoder`, context overflow detection, model catalog/registry, authentication (`~/.pik/agent/auth.json`, OpenAI ChatGPT/Codex OAuth PKCE & Device Code, Gemini/Vertex AI login), official JVM SDK adapters (`com.openai:openai-java`, `com.google.genai:google-genai`), and pure-KMP Ktor SSE adapters (`openai-completions`, `openai-responses`, `openai-codex-responses`, `anthropic-messages`, `google-generative-ai`, `google-vertex`, `faux`) |
| [`:pik-agent-core`](pik-agent-core) | `dev.pik.agent` | Core agent loop (`runAgentLoop` / `runAgentLoopContinue`), sequential & parallel tool execution, `beforeToolCall` / `afterToolCall` / `finishTurn` / `prepareRequest` hooks, truncated `length` tool safety, steering & follow-up queues, and reactive `Agent` (`StateFlow`) |
| [`:pik-cli-backend`](pik-cli-backend) | `dev.pik.cli` | Local subscription CLI backend integration (`codex`, `claude`, `agy`, custom ACP), protocol drivers, dynamic model discovery, session binding, and process pool |
| [`:pik-mcp`](pik-mcp) | `dev.pik.mcp` | Multiplatform Model Context Protocol (MCP) client: JSON-RPC 2.0 framing, stateful (`2025-11-25`..`2024-11-05`) & stateless (`2026-07-28`) negotiation, `StreamableHttpTransport` (JSON + SSE + `Mcp-Session-Id` + auth retry), `StdioTransport` (JVM/Android/Node.js), `InMemoryTransport`, OAuth 2.1 discovery/PKCE/DCR, config validation, deterministic `mcp__<server>__<tool>` naming, schema normalization, and 20 KiB middle-truncation output limits |
| [`:pik-tui`](pik-tui) | `dev.pik.tui` | Multiplatform differential Terminal UI library: ANSI/CJK width & wrapping utilities, `StdinBuffer` & Kitty/xterm/legacy key parser, keybindings, fuzzy matching, autocomplete, `TUI` regular/fullscreen differential renderer with overlays & layout engine (`VStack`, `HStack`, `ScrollView`), `Editor`, `Input`, `Markdown` (tables/code/lists/quotes), `SelectList`, `SettingsList`, `Loader`, `Box`, `VirtualTerminal`, and system terminals |
| [`:pik-coding-agent`](pik-coding-agent) | `dev.pik.coding` | Built-in workspace tools (`read`, `write`, `edit`, `bash`, `grep`, `find`, `ls`), v3 JSONL tree `SessionManager` (branching, labels, compaction boundaries), context compaction, settings/context/skills/prompt-template loaders, `McpConfigLoader` / `McpManager` (`mcp.json` + MCP tool & resource adapters), `AgentSession` runtime, Kotlin SDK (`createAgentSession`), `pik auth` / `pik mcp` / `pik cli` / `pik loop` CLI, and interactive TUI / print / JSON / RPC modes |

## Target Platforms

| Target | Ktor HTTP Engine | FileSystem & Process | Credential Store |
| --- | --- | --- | --- |
| `jvm` | CIO + official OpenAI/Google SDKs | `java.nio.file` + `ProcessBuilder` | `~/.pik/agent/auth.json` |
| `android` (`minSdk 24`, `compileSdk 35`) | CIO | `java.io.File` + `ProcessBuilder` | `AndroidFileCredentialStore` + `AndroidAuthHooks` |
| `iosArm64` / `iosSimulatorArm64` / `iosX64` | Darwin | POSIX `FileSystem` (subprocess sandbox-disabled) | `NativeFileCredentialStore` + `AppleAuthHooks` |
| `macosArm64` / `linuxX64` / `mingwX64` | Darwin / CIO / WinHttp | POSIX `FileSystem` + `popen`/`_popen` | `NativeFileCredentialStore` |
| `js` (Node.js & Browser) | JS (`fetch`) | Node `fs`/`child_process` (in-memory fallback in browser) | `NodeFileCredentialStore` (in-memory fallback in browser) |

## Direct CLI Installation (`pik` & `piktest`)

Install standalone `pik` (no Gradle overhead, ~250ms startup, with JLine 3 Windows/macOS/Linux raw-mode TUI) and `piktest` (1-word fast test runner) into `~/.pik/bin` and User `PATH`:

```powershell
# Build & install `pik` and `piktest` into ~/.pik/bin + User PATH
powershell -ExecutionPolicy Bypass -File .\scripts\install-pik.ps1

# Then open a new terminal and run directly from any directory:
pik                                 # Launch interactive TUI (raw mode)
pik --demo                          # Launch offline demo TUI (no API key needed)
pik --fullscreen                    # Launch alternate-screen fullscreen TUI
pik -p "Summarize README.md"        # Single-shot print mode
pik auth login openai               # Log in via OAuth or API key
pik mcp list                        # List MCP servers & tools
```

## Fast Dev & Test Workflow (`piktest`)

```powershell
piktest                  # Fast JVM tests across all 7 modules (~3-5s)
piktest tui              # Run :pik-tui + InteractiveMode integration tests
piktest mcp              # Run :pik-mcp + coding-agent MCP integration tests
piktest watch            # Continuous watch mode (auto-reruns on file save)
piktest watch tui        # Continuous watch mode for TUI tests
piktest -k TuiCore       # Filter JVM tests by class/method pattern
piktest pik-ai           # Run jvmTest for a single module
piktest android          # Run Android host tests across all 7 modules
piktest js               # Run Node.js JS tests across all 7 modules
piktest native           # Run Windows MinGW native tests across all 7 modules
piktest all              # Full cross-platform check (JVM + Android + Native + JS)
piktest install          # Rebuild & update global `pik` CLI
piktest demo             # Rebuild & launch offline demo TUI
```

## Authentication (GPT & Gemini)

Credentials are saved in `~/.pik/agent/auth.json` and automatically refreshed for OAuth tokens:

```powershell
# OpenAI / GPT (ChatGPT OAuth via browser PKCE, or pass --api-key for API key)
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login openai"
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login gpt --api-key"

# OpenAI Codex (ChatGPT OAuth browser PKCE or headless device code)
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login codex"

# Google Gemini (API key) & Google Vertex AI (API key / gcloud ADC / service account JSON)
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login gemini"
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login vertex"

# Z.AI / GLM Coding Plan API key (Global api.z.ai or China open.bigmodel.cn)
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login glm"
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login zai"
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth login zai-coding-cn"

# Inspect auth status & check credentials
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth status"
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth check --provider openai --json"
.\gradlew.bat :pik-coding-agent:jvmRun --args="auth logout openai"
```

## MCP Servers (`:pik-mcp`)

Configure MCP servers globally (`~/.pik/agent/mcp.json`) or per project (`<cwd>/.pik/mcp.json`):

```powershell
# Add an HTTP Streamable MCP server or local stdio MCP server
.\gradlew.bat :pik-coding-agent:jvmRun --args="mcp add docs --url https://docs.example.com/mcp"
.\gradlew.bat :pik-coding-agent:jvmRun --args="mcp add fs -l -- npx -y @modelcontextprotocol/server-filesystem ."

# List connected MCP servers & tools, authenticate via OAuth, or remove
.\gradlew.bat :pik-coding-agent:jvmRun --args="mcp list"
.\gradlew.bat :pik-coding-agent:jvmRun --args="mcp login docs"
.\gradlew.bat :pik-coding-agent:jvmRun --args="mcp remove fs -l"
```

## Interactive TUI & Agent CLI (`:pik-tui`)

```powershell
# Launch interactive TUI mode (slash commands: /help, /model, /thinking, /mcp, /tools, /stats, /compact, /new, /quit; !bash)
.\gradlew.bat :pik-coding-agent:jvmRun --args="--mode tui"

# Inspect CLI help / models
.\gradlew.bat :pik-coding-agent:jvmRun --args="--help"
.\gradlew.bat :pik-coding-agent:jvmRun --args="--list-models"

# Run non-interactive print / JSON / RPC modes
.\gradlew.bat :pik-coding-agent:jvmRun --args="-p --model openai/gpt-6.2-sol 'Summarize README.md'"
.\gradlew.bat :pik-coding-agent:jvmRun --args="-p --model google/gemini-helium 'Explain pik-ai architecture'"
.\gradlew.bat :pik-coding-agent:jvmRun --args="--mode json --no-session 'List project files'"
.\gradlew.bat :pik-coding-agent:jvmRun --args="--mode rpc --no-session"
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
# Full multiplatform build & test verification across all 7 modules (JVM, Android Host, MinGW Native, JS Node, Linux/iOS/macOS KLIBs)
.\gradlew.bat clean check

# Explicitly cross-compile iOS Arm64 KLIBs across all modules
.\gradlew.bat compileKotlinIosArm64
```
