---
layout: default
title: AI chat
---

# AI chat

Chat with models you host yourself or access over an API: `llama-server`, Basalt, vLLM, Ollama, CLIProxyAPI, OpenRouter, or the Anthropic and Gemini APIs. Each endpoint is a regular connection profile, so it can route directly, over a saved SSH profile, through any in-app userspace tunnel (WireGuard, Tailscale, NetBird, Yggdrasil, OpenVPN, AnyConnect, Cloudflare Access, or `stunnel`), or via a SOCKS4/SOCKS5/HTTP proxy with port knocking and fwknop SPA.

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

Set a default system prompt on the connection profile for instructions that apply to every new session on that endpoint, or override it for the active session from the top-bar **System prompt** button (`Apply to chat`, `Save to profile`, `Use profile default`, `Clear`) and the `/system` slash command. When a system prompt is active, Haven prepends a `system` message (or protocol-equivalent system instruction) to outgoing requests and tints the top-bar icon.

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
- `/mcp` opens the remote MCP tool-server attachment sheet for tool-calling turns.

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
