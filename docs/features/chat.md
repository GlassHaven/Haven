---
layout: default
title: AI chat
---

# AI chat

<p align="center">
  <img src="../hero-ai-chat.jpg" width="300" alt="Haven Chat running Muse Glimmer 1.5 30B over SSH and rendering a ComfyUI MCP poster inline" />
</p>

Chat with models you host yourself or access over an API: `llama-server`, Basalt, vLLM, Ollama, CLIProxyAPI, OpenRouter, or the Anthropic and Gemini APIs. Each endpoint is a regular connection profile, so it can route directly, over a saved SSH profile, through any in-app userspace tunnel (WireGuard, Tailscale, ZeroTier, NetBird, Yggdrasil, OpenVPN, AnyConnect, Cloudflare Access, or `stunnel`), or via a SOCKS4/SOCKS5/HTTP proxy with port knocking and fwknop SPA.

## Endpoints

An AI profile stores a host, a port, an optional path prefix (for servers mounted under a sub-path such as `/api`), an optional default system prompt, and an optional API key encrypted at rest. Four wire protocols are selectable on the profile:

| Protocol | Wire format | Example servers |
| --- | --- | --- |
| OpenAI | `/v1/chat/completions` + SSE | `llama-server`, Basalt, vLLM, OpenRouter, CLIProxyAPI |
| Ollama | native `/api/tags` + `/api/chat`, NDJSON | Ollama |
| Anthropic | Messages API `/v1/messages`, SSE | `api.anthropic.com` |
| Gemini | `generateContent`, `x-goog-api-key` | `generativelanguage.googleapis.com` |

Connecting verifies the endpoint by fetching its model list before opening the chat tab. Plain-HTTP LAN or loopback-tunneled endpoints are allowed when `http://` is entered explicitly; TLS is used otherwise. OpenRouter `:flavour` chips (`:free`, `:online`, `:nitro`, `:floor`, `:extended`, `:batch`) appear only when the profile host points at `openrouter.ai`.

## System prompts

Set a default system prompt on the connection profile for instructions that apply to every new session on that endpoint, or override it for the active session from the top-bar **System prompt** button (`Apply to chat`, `Save to profile`, `Use profile default`, `Clear`, plus the one-tap **Preset: Video Director** template) and the `/system` slash command (`/system preset director`). When a system prompt is active, Haven prepends a `system` message (or protocol-equivalent system instruction) to outgoing requests and tints the top-bar icon.

## Reasoning effort and live thinking

When an OpenAI-compatible `/v1/models` response advertises `reasoning.supported_efforts` (and optional `reasoning.default_effort`), the model bar shows an `Effort: <tier>` dropdown (`none`, `low`, `medium`, `high`, `xhigh`, or the server default). You can also set or clear an override on any endpoint with `/effort`:

- OpenAI-compatible endpoints send `reasoning_effort`.
- Ollama sends `think` (`false` for `none`, `true` otherwise).
- Anthropic sends `thinking: { type: "enabled", budget_tokens }` (`low` = 1,024, `medium` = 4,096, `high` = 16,384, `xhigh` = 32,000, lifting `max_tokens` above the budget).
- Gemini sends `generationConfig.thinkingConfig` (`includeThoughts: true` and `thinkingBudget`).

Streaming reasoning deltas (`delta.reasoning_content` or `delta.reasoning` on OpenAI SSE, `message.thinking` on Ollama, `thinking_delta` on Anthropic, and `part.thought` on Gemini) render in a live `Thinking…` block while the model reasons, then collapse into a tap-to-expand `Thought` disclosure header once reply text begins. Prior thinking blocks stay out of follow-up request payloads so multi-turn context remains compact.

## Slash commands

Type `/` in the composer to run local session controls instead of sending a prompt:

- `/clear` clears the current transcript and disconnects any attached MCP tool servers.
- `/save` toggles encrypted local persistence for the current conversation.
- `/system [<text>|clear|reset]` opens the system-prompt sheet, sets a session override, clears the prompt for this chat, or resets back to the profile default.
- `/effort [<none|low|medium|high|xhigh|default>]` sets or resets the reasoning-effort tier for the session.
- `/memory [auto|ask|readonly|off|lock]` opens the Personal Memory Vault sheet, switches the profile's memory policy, or locks a biometric-protected vault immediately.
- `/remember [<title> :: ]<note>` saves a memory directly into the current profile's encrypted vault (enabling auto-save if the vault was off).
- `/mcp [haven [on|off|lazy|categories]]` opens the MCP tool-server sheet or toggles Haven's built-in on-device MCP tools directly from the composer.

## Personal memory vault

Each AI connection profile has its own isolated **Personal memory** vault (the top-bar brain icon or `/memory`) so personal context, preferences, and ongoing relationship history built with a private local model are never shared with external cloud profiles:

- **Encrypted at rest and in backups:** every memory's title, one-line hook, and full body are encrypted in SQLite with Android Keystore-backed Tink AEAD (`ENC:`), swept automatically if the connection profile is deleted, and re-encrypted inside `.enc` backups.
- **Optional biometric lock:** enabling **Biometric lock** on a profile's vault requires biometric authentication (`BiometricGate`) before memories can be viewed, edited, injected into prompts, or queried by the model; tapping **Lock vault now** (or `/memory lock`) clears the session unlock immediately.
- **Two-tier Hot Index + on-demand recall:** pinned core memories are included in full on every turn, while up to 60 recent unpinned memories are injected as a compact topical index (`Personal`, `Relationship`, `Preferences`, `Context`, `Reference` with `<=180`-char hooks). The model recalls full bodies or older archived entries on demand via built-in `memory_read` and `memory_search` tools.
- **Three write policies:** **Auto-save (with notice)** lets the model curate memories via `memory_save` and `memory_delete` while showing a tappable `Remembered: <title>` / `Forgot: <title>` badge on the reply bubble; **Ask first** pauses for an explicit Allow/Deny dialog showing the exact memory text; **Read-only** disables model writes while keeping recall active.

## On-device Haven MCP tools and external MCP servers

Open **MCP tool servers** (the top-bar cable icon or `/mcp`) to attach tool servers to the active chat:

- **Haven (this device)** turns on Haven's local loopback MCP endpoint if it is off, pairs the in-app `haven-chat` client automatically with a device-bound Bearer token, and dials `127.0.0.1` directly even when the AI profile routes through an SSH forward or userspace tunnel. Because exposing all 264 Haven tool schemas at once would consume roughly 72k tokens per turn, the card offers two scoping modes: **Selected groups** (category chips defaulting to Connections, Terminal, and Files with compacted descriptions) and **Lazy discovery (all tools)** (two meta-tools, `haven_list_tools` and `haven_call_tool`, covering all enabled Haven tools in roughly 600 tokens). Standard per-tool consent prompts still apply.
- **Controlled network access and sandboxed code execution:**
  - `web_fetch` (in the default **Connections** group) performs read-only HTTP(S) `GET` requests behind Haven's non-bypassable egress consent sheet (`Allow once`, `Allow session`, `Deny`) and post-DNS SSRF filter (blocking loopback, RFC 1918 LAN, link-local, and CGNAT/mesh addresses on initial and redirect hops, with zero DNS queries issued on `Deny`).
  - `run_in_uml` (enable the **Linux guest** chip or **Lazy discovery**) executes shell and Python/C scripts inside a real arm64 User-Mode Linux kernel (`libvmlinux.so`) on an ephemeral Copy-On-Write ext4 overlay (`persistent: false` by default) with an isolated scratch `/host` directory. `network` defaults to `"offline"` (air-gapped kernel with no NIC), or can be set to `"egress_consent"` (outbound proxy traffic confined strictly to Haven's `EgressGateProxy` with per-host approval) or `"online"` (`passt --no-map-gw`, keeping host `127.0.0.1` unreachable).
  - `run_in_proot` accepts `sandbox: true` (private per-job `/tmp` and stripped `/sdcard`, Shizuku, OCI, `/system`, and custom binds) plus `network: "offline"` or `"egress_consent"` (`--net-policy=lockdown;strict_loopback`) for fast cooperative guest tooling.
- **External MCP servers** attach any streamable-HTTP (`http://` or `https://`) MCP 2025-06-18 server with an optional Bearer token (including remote services such as ComfyUI reachable over a saved SSH local port forward).
- **Inline MCP tool images, videos, and tool-round budget:** when an MCP tool returns `{ "type": "image", "data": "<base64>", "mimeType": "..." }` or a `video/*` binary resource (`{ "type": "resource", "resource": { "mimeType": "video/mp4", "blob": "<base64>" } }`), Haven attaches the image or playable MP4 video card directly to the assistant bubble (with poster thumbnail, inline playback, external viewer button, and long-press **Share video**) while keeping raw base64 out of follow-up LLM context. Each user turn allows up to 20 tool-call rounds; if a turn uses its full budget, Haven runs one final tool-less summary completion and displays a `Tool budget used (20/20 rounds)` indicator on the bubble.

## Vision and clipboard

Attach up to 4 images per message from the gallery, camera, or system clipboard (**Paste image**). Staged images are resized and re-encoded before upload. Long-pressing a message bubble offers **Copy text**, **Copy thinking** (when the turn includes a thinking block), and **Copy image**; finished assistant replies also show a one-tap **Copy last reply** button.

## Saved conversations

Transcripts are ephemeral by default and vanish when you switch profiles or close the session. Toggling **Save conversation** (or `/save`) persists the transcript to the app database encrypted at rest with Android Keystore-backed Tink AEAD, covering conversation titles, message text, thinking blocks, model IDs, and image attachments. Turning the toggle off deletes the stored rows.

## Agent access

Haven's MCP server can manage and query AI endpoints directly:

- `create_connection`, `update_connection`, and `list_connections` accept `connectionType=OPENAI` with `protocol`, `openaiPathPrefix`, `openaiSystemPrompt`, and `aiRouteType` / `aiRouteProfileId` (routing the AI profile through a saved SSH connection or userspace tunnel).
- `openai_list_models` returns the cached model list including `supportedReasoningEfforts` and `defaultReasoningEffort`.
- `openai_chat` runs consent-gated one-shot completions with optional `systemPrompt`, `reasoningEffort`, `maxTokens`, `temperature`, and single-image vision inputs.

See [mcp-tools.md](../mcp-tools.md).

---

[← All features](../FEATURES.md)
