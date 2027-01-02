---
layout: default
title: AI chat
---

# AI chat

<p align="center">
  <img src="../hero-ai-chat.jpg" width="300" alt="Haven Chat running a 30B model over SSH and rendering a ComfyUI MCP poster inline" />
</p>

Chat with self-hosted models (`llama-server`, Ollama, vLLM, Basalt, CLIProxyAPI) or hosted APIs (OpenRouter, Anthropic, Gemini). Every AI endpoint is a standard Haven connection profile, so it can dial directly over HTTPS, tunnel through a saved SSH server, route over any in-app userspace tunnel (WireGuard, Tailscale, NetBird, Yggdrasil, OpenVPN, AnyConnect, Cloudflare Access, or `stunnel`), or use port knocking and `fwknop` SPA.

## Supported protocols

When creating an AI connection profile, choose the wire protocol, host, port, optional sub-path prefix (such as `/api`), optional default system prompt, and optional API key (encrypted at rest in Android Keystore):

| Protocol | Wire API | Typical targets |
| --- | --- | --- |
| **OpenAI** | `/v1/chat/completions` (SSE) | `llama-server`, vLLM, Basalt, OpenRouter, CLIProxyAPI |
| **Ollama** | `/api/tags` + `/api/chat` (NDJSON) | Self-hosted Ollama instances |
| **Anthropic** | `/v1/messages` (SSE) | `api.anthropic.com` |
| **Gemini** | `generateContent` (`x-goog-api-key`) | `generativelanguage.googleapis.com` |

Plain `http://` URLs are permitted when entered explicitly for loopback SSH forwards or private LAN/tunnel hosts; TLS is used otherwise. OpenRouter routing chips (`:free`, `:online`, `:nitro`, `:floor`, `:extended`, `:batch`) appear automatically when the host is `openrouter.ai`.

## System prompts and reasoning controls

- **System prompts:** Set a default system prompt on the profile, or tap the top-bar **System prompt** icon (or `/system`) to set a per-chat override, save back to the profile, clear, or apply the built-in **Video Director** preset.
- **Reasoning effort & live thinking:** On models that expose reasoning tiers (either advertised via `/v1/models` or overridden via `/effort none|low|medium|high|xhigh|default`), Haven maps your selected tier to OpenAI `reasoning_effort`, Ollama `think`, Anthropic `thinking.budget_tokens`, or Gemini `thinkingConfig`. Streaming reasoning tokens appear live in a `Thinking…` card and collapse automatically into a tap-to-expand `Thought` block once the answer starts, without bloating follow-up turn context.

## Composer slash commands

Type `/` in the message box for local session controls:

- `/clear`: wipe the current chat view and detach active MCP servers
- `/save`: toggle encrypted database persistence for this conversation
- `/system [<text>|clear|reset|preset director]`: inspect or change the active system prompt
- `/effort [<none|low|medium|high|xhigh|default>]`: set or reset reasoning effort
- `/memory [auto|ask|readonly|off|lock]`: open or configure this profile's Personal Memory Vault
- `/remember [<title> :: ]<note>`: store a note directly in this profile's vault
- `/mcp [haven [on|off|lazy|categories]]`: configure attached MCP tool servers

## Personal Memory Vault (per profile)

Tap the top-bar brain icon (or `/memory`) to manage an isolated memory store for that specific AI profile, keeping context built with a private local model separate from cloud API profiles:

- **Encrypted & optionally biometric-gated:** Memory titles, hooks, and bodies are encrypted at rest with Android Keystore AEAD (and re-encrypted inside `.enc` backups). Enabling **Biometric lock** requires fingerprint or biometric authentication before memories can be read, edited, or injected into prompts; **Lock vault now** (`/memory lock`) re-locks immediately.
- **Compact recall:** Pinned core memories travel in full on each turn, while up to 60 unpinned entries travel as a compact index so the model fetches full text on demand via `memory_read` and `memory_search`.
- **Write policies:** Choose **Auto-save (with notice)** (shows a tappable `Remembered:` / `Forgot:` badge on replies), **Ask first** (shows an explicit Allow/Deny dialog with the exact text), **Read-only**, or **Off**.

## MCP tool servers and sandboxed execution

Tap the top-bar cable icon (or `/mcp`) to give the model tools during a chat (up to 20 tool rounds per user turn):

- **Haven (this device):** Connects the chat directly to Haven's on-device MCP tools over `127.0.0.1` even when the LLM itself is reached over SSH or a VPN tunnel. Choose **Selected groups** (such as Connections, Terminal, and Files) or **Lazy discovery** (`haven_list_tools` + `haven_call_tool` to expose all 260+ enabled Haven tools in ~600 prompt tokens). Standard per-tool consent prompts still apply.
- **Safe web & Linux sandboxes:** `web_fetch` runs HTTP(S) `GET` requests behind Haven's per-host egress approval sheet (`Allow once`, `Allow session`, `Deny`) and SSRF filter (blocking loopback and private LAN IPs). `run_in_uml` and `run_in_proot(sandbox=true)` execute code inside isolated Linux environments with offline or consent-gated network policies.
- **External MCP servers & inline media:** Attach any streamable-HTTP (`http://` or `https://`) MCP server (such as a remote ComfyUI workflow server forwarded over SSH). Tool results returning images or `video/*` blobs render inline inside the reply bubble with playback and share controls while keeping raw base64 out of follow-up LLM turns.

## Vision, clipboard, and saved transcripts

- **Vision & clipboard:** Attach up to 4 images per message from camera, gallery, or **Paste image**. Long-press any message bubble to **Copy text**, **Copy thinking**, or **Copy image**.
- **Ephemeral by default:** Chat history disappears when you close the session unless you enable **Save conversation** (`/save`), which encrypts titles, messages, thinking blocks, and image attachments at rest in Haven's database. Turning **Save conversation** off deletes the stored transcript.

---

[← All features](../FEATURES.md) · [Agent transport (MCP)](../mcp-tools.md)
