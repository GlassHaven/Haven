# Changelog

Release notes for Haven, newest first. Each `## vX.Y.Z` section is the body of
the corresponding GitHub Release; a release can't ship without its section
(enforced by `scripts/check-changelog.sh` in CI). The GitHub "Full Changelog"
compare link is appended automatically — don't add it here.

## v6.1.12

- Add a built-in SFTP server (`Files -> Share via SFTP`) across all 13 UI locales and all three Haven editions (`Full`, `Storage`, `Terminal`) without requiring PRoot or root: serve selected Android SAF folder grants (`SafTreeShareBackend`) or local directories (`ChrootedFileShareBackend`) over in-process SSHv2 (`curve25519-sha256`, Terrapin-hardened `kex-strict-s-v00@openssh.com`, `aes256-gcm@openssh.com` / `aes256-ctr` + `hmac-sha2-256-etm@openssh.com`, `publickey`-only auth for Ed25519, ECDSA, and RSA-SHA2) and SFTPv3 (`posix-rename@openssh.com` and `statvfs@openssh.com` for SSHFS `df`), reject interactive shell, `exec`, and port-forwarding requests, persist the `ssh-ed25519` host key in Tink (`SftpServerHostKeyStore`) for a stable host-key fingerprint across restarts, default shares to read-only with per-folder and per-key write toggles, enforce chroot / symlink / SAF-revocation boundaries, supervise active non-VPN Wi-Fi listeners via `SftpShareManager` and `SshConnectionService` (`Stop SFTP share` notification action) with optional auto-stop timers and one-tap live client key revocation (#1014, thanks del26).
- Add MCP tools `get_sftp_share_status`, `start_sftp_share`, `stop_sftp_share`, and `revoke_sftp_share_client`, and document `Share via SFTP` in the bundled `Files & cloud storage` User Guide (#1014).

## v6.1.11

- Add live `/proc` container process inspection for running OCI containers and Compose services: display the container's `/proc` process tree (`PID`, `PPID`, state, and command line) inside the `Logs` dialog, support `docker top <container>` in the shell, expose `includeProcesses` on MCP `list_oci_containers`, and resolve live container PIDs via public `Process.pid()` on Android 13+ (`API 33+`) before falling back to `UNIXProcess.pid` reflection so descendant `/proc` walks and `stopContainer` tracee cleanup work across Android 13–17 (#863, thanks DragonXen).
- Add an editable `Run <image>` dialog under `Desktop -> Manage -> OCI / Docker containers` across all 13 UI locales (pre-filled from `.haven-oci.json` with customizable container name, startup command, and `host:container` loopback TCP port relays), expose `ports` overrides on MCP `manage_oci_container(action="run")`, and update the bundled `Local Linux` User Guide (#863).

## v6.1.10

- Add an `OCI / Docker containers` lifecycle section under `Desktop -> Manage`: supervise containers and Compose services created by `docker run`, `docker compose up -d`, or pulled/built OCI images across all 13 UI locales, with per-container `Start`, `Stop`, `Kill` (`/proc` descendant tracee reaping), `Delete`, a rolling stdout/stderr `Logs` viewer, one-tap `Open shell`, and one-tap `Run <image>` inheriting `.haven-oci.json` `ENTRYPOINT`, `CMD`, `WORKDIR`, `USER`, `ENV`, and `EXPOSE` port relays (remapping ports `< 1024` up by `+2000` on unrooted Android) (#863, thanks DragonXen).
- Add MCP tools `list_oci_containers` (read-only container and Compose service inspection with optional `composeProject`, `state`, and `includeLogs` filters) and `manage_oci_container` (`run`, `start`, `stop`, `kill`, `restart`, `remove`), and update the bundled `Local Linux` User Guide (#863).
- Preserve pushed guest-translated `sockaddr_un` stack arguments across signal-interrupted (`ERESTARTSYS`) `connect(2)` syscalls under seccomp in `proot` (`proot-termux` `9238136`, backported from `termux/proot`).
- Pre-create out-of-tree FFmpeg `n8.0` source subdirectories before parallel `make -j` in `build-ffmpeg/build.sh` so `fftools/resources/graph.html.gz` and `graph.css.min` cannot race `$(OUTDIRS)` directory creation.

## v6.1.9

- Add a guided `Edition & install source` switcher under `Settings -> About` (`EditionSwitchDialog`): switches in place (`pm install -r`) between `Full`, `Storage`, and `Terminal` editions on the same signing key without losing data, guides cross-key migrations between F-Droid and GitHub Releases / Obtainium (`obtainium://add/...`) with non-exportable hardware SSH key and local container/VM warnings plus one-tap encrypted backup export, and exposes `channel`, `flavour`, and `primaryAbi` in MCP `get_app_info` (#834, thanks ich0x).
- Rewrite the 19 bundled on-device User Guide pages (`Settings -> About -> User guide` and `docs/`) for `v6.1.x` features and plain, phone-friendly prose: replace the internal developer log on `GPU acceleration` with a practical `virgl` vs. `Venus + Zink` guide, document the `Full`/`Storage`/`Terminal` editions and guided switcher, QEMU System VMs, daemonless OCI/Docker image pull/build/compose, `step-ca`/TOTP/`age` keys, remote backup sync (`HAVEN_BACKUP_V2` 600,000-iteration PBKDF2), and Mutiny desktop peering, and update menu paths and string counts.
- Fix `Pacman.ENSURE_KEYRING` matching `DisableSandboxFilesystem` as a prefix of `DisableSandbox` in `/etc/pacman.conf` and leaving `pacman` seccomp syscall sandboxing active under PRoot / `qemu-user` (#840).
- Backport upstream `termux/proot` AArch64 loader stack-pointer alignment on `execve` and `128 + signal` exit-status reporting when a tracee terminates on a signal (`proot-termux` `4069795f5`).

## v6.1.8

- Add a predefined `Space` (`"space"`, `␣`) keyboard toolbar key and a `^␣` (`Ctrl+Space` / `NUL`) macro preset, fold `Ctrl` on ASCII space (`0x20` to `0x00`) across `KeyboardToolbar` and `TerminalViewModel.applyModifiers` so `Ctrl` combines with both `Space` and single-character `{"send": " "}` custom keys, spend one-shot `Ctrl`/`Alt` via `clearStickyModifiers` instead of toggling 3-state lock mode on symbol and custom keys, and map `0x00` back to `Ctrl + Space` on VNC, RDP, and Wayland toolbars (#1032, thanks stephanritscher).
- Harden `libvterm` memory safety in `termlib` (`bdb0aa657`): backport upstream out-of-bounds, UTF-8 boundary, screen damage and rect clipping, SGR 38/48/4 subparameter bounds, `MOUSE_UTF8` buffer sizing, `DECRC` and 1-column double-width cursor clamping, and scroll-delta overflow guards, with `LibvtermBoundsTest` and host AddressSanitizer regression coverage.

## v6.1.7

- Fix external TV playback showing a black screen with subtitles only when the TV is already connected before opening a video: suppress the local phone `PlayerView` from the very first composition frame whenever an external `Presentation` display is targeted (`shouldProjectVideoToExternal`) so it cannot mount for one frame and steal `ExoPlayer`'s single video `Surface`, and re-assert the TV `SurfaceView` on `VideoExternalPresentation` (#961, thanks pixel4696).
- Fix `A−` / `A+` subtitle font-size scaling in the in-app Media3 video player: scale `SubtitleView` fractional text sizes around `SubtitleView.DEFAULT_TEXT_SIZE_FRACTION` (`0.0533f`), lower the minimum step from `12sp` to `7sp`, disable embedded font-size overrides when resized away from default, and sync `subtitleSizeSp` across both the phone `PlayerView` and the external TV `VideoExternalPresentation` (#961, thanks pixel4696).
- Add double-tap touch gestures on the TV-projection remote touchpad: double-tap the left or right zone to seek backward or forward by 10 seconds (with accumulating `−10s` / `+10s` badge feedback), double-tap the center zone to play or pause, and single-tap to show or blank the OLED remote controls (#961, thanks pixel4696).

## v6.1.6

- Extend headless MCP `connect_profile` and `HeadlessSshAuth` when Haven's UI task is dismissed (for example with `Hide from recent apps` enabled): accept encrypted software SSH keys whose passphrase is saved in Haven (unless biometric unlock is enabled on the key) on both pinned-key profiles and auto-offered saved keys, honor `tunnelOnly` SSH profiles without opening a remote shell, activate saved SSH port-forward rules automatically, and connect or reuse `TLS` (`stunnel`) profiles headlessly via `StunnelProfileSessionManager` (#1015, thanks onatio22).
- Emit progressive ~15 fps primary-screen terminal snapshots during sustained local or PRoot PTY bursts (`cat`, `jq`): add `scrollBurstFlushPending` and `altResizeFlushPending` latches in `termlib` (`85da6457`) so continuous `16 ms`-paced `EmulatorWriteBuffer` slices cannot starve due max-hold flushes, and use a `64 ms` max-hold / `32 ms` quiet window on the primary screen while keeping the `1.2 s` / `2.4 s` coalescing windows on alternate-screen TUIs (#928, thanks DragonXen).
- Update `org.connectbot.sshlib:sshlib` from `0.6.16` to `0.6.18`, `rustls` to `0.23.49`, `ironrdp-tls` to `0.3.2`, `x509-cert` to `0.3.2`, `bitflags` to `2.13.3`, `tailscale.com` to `1.106.8`, `yggdrasil-go` to `0.5.16`, and `google.golang.org/grpc` to `1.88.0-dev`.

## v6.1.5

- Cut ~1.4 s off interactive SSH login latency: `SshSessionManager.openShellAndAwaitReady` now signals first PTY output from `TerminalSession`'s ring mirror and returns after an 80 ms post-output drain window (preserving `ShellClosed` detection on immediately exiting login stubs) instead of waiting out the full 1500 ms settle timeout (#519, thanks frebib).
- Fix Eternal Terminal sessions dropping or failing silently after SSH bootstrap: hold `EtTransport` writer publication until `InitialResponse` completes and flush buffered pre- and mid-handshake `resize` dimensions afterwards so `TERMINAL_INFO` cannot precede `INITIAL_PAYLOAD` or get lost on initial layout, initiate periodic client `KEEP_ALIVE` probes without echoing server `KEEP_ALIVE` acknowledgements, handle `TERMINAL_CLOSE` (`11`) as a clean remote shell exit, route ET port `2022` through an ephemeral local forward and `TunnelLease` on the jump-host SSH session when `jumpProfileId` is configured, and record Phase-2 transport errors in `ConnectionLog` and `UserMessageBus` (#1016, thanks shemgp).
- Fix SSH certificate authentication on FIDO2 `sk-*@openssh.com` keys and preserve `verify-required` on resident key import: map `sk-*@openssh.com` to and from `sk-*-cert-v01@openssh.com` in `SshCertificateParser` and `CertificateWrappedIdentity` without doubling or dropping `@openssh.com`, and read CTAP2 `credProtect` (`0x0A`) so level `3` sets flag `0x05`, matching `ssh-keygen -K` (#1013, thanks btolfa).
- Fix MCP `connect_profile` silently dropping commands when Haven's UI task is dismissed (for example with `Hide from recent apps` enabled): expose `AgentUiCommandBus.hasSubscribers`, connect or reuse stored-credential plain SSH profiles headlessly in process scope via `HeadlessSshExec.connectTerminalSession`, and fail fast with a structured `no_ui_consumer` error when a profile requires UI interaction (#1015, thanks onatio22).
- Add a top-bar playback-speed selector (`0.25×` to `2×` via `VideoPlaybackSpeed`) to the in-app Media3 video player, synced across phone and external TV `Presentation` playback (#961, thanks pixel4696).
- Reject ambiguous duplicate terminal color scheme names in `set_preference` (sharing `findTerminalScheme` with `save_terminal_color_scheme` and `delete_terminal_color_scheme`) and key `TerminalPaneHost`'s scheme effect explicitly on `paneScheme` (#1029, thanks Nathan-D-R).
- Update `com.github.mwiede:jsch` from `2.28.9` to `2.28.10` and `com.google.zxing:core` from `3.5.4` to `3.6.0`.

## v6.1.4

- Add custom terminal color schemes with a 16-color ANSI editor: copy any built-in scheme, edit background, foreground, and all 16 normal and bright ANSI colors via HSB sliders or `#RRGGBB` hex codes against a live terminal preview, use custom schemes globally, in the light/dark auto-switch pair, or per connection, merge custom schemes across backup imports, and restore stock ANSI colors live in open terminals when toggling built-in scheme palettes off (#1028, thanks Nathan-D-R).
- Add MCP tools for terminal color schemes: `list_terminal_color_schemes`, `save_terminal_color_scheme`, and `delete_terminal_color_scheme`, and accept custom scheme keys and names in `get_preference` and `set_preference` (#1028, thanks Nathan-D-R).

## v6.1.3

- Defer `TLS (stunnel)` upstream handshakes until a forwarded-port client connects and sends data: remove the eager zero-byte handshake probes from `StunnelProfileSessionManager.connect()` and `syncCarriedSessions()`, wait for initial client payload before opening TLS on `-L` local forwards, `RAW_TCP` listeners, and standalone `TunnelPortForwardManager` stunnel rules, and buffer complete local SOCKS5 `CONNECT` and HTTP proxy requests without a 30 s idle local read timeout so idle sockets no longer trigger server-side backend timeouts and reconnect loops (#937, thanks excurso).
- Eliminate repeated server-side OpenSSL `error:0A000076: no suitable signature algorithm` rejections on `TLS (stunnel)` endpoints: preselect BouncyCastle JSSE whenever a configured custom CA or PKCS#12 certificate uses `Ed25519`, `Ed448`, `ECDSA P-521`, or `RSASSA-PSS`, serialize cold first handshakes on uncached endpoints, and cache `BCJSSE` preference across `probeServer()` and recreated `StunnelTunnel` instances (#937, thanks excurso).

## v6.1.2

- Fix the global `Require post-quantum KEX` and `Refuse RSA` settings being ignored on headless SSH (`HeadlessSshExec`), the MCP reverse tunnel (`McpTunnelManager`, including stored reconnect configs), and `Deploy SSH key` / auto-deploy (which also omitted per-profile `sshOptions`), and route `McpTunnelManager` through `SshConnectionFactory` so `ssh-mldsa*` endpoint keys and `HavenSshEngine sshlib` select `sshlib` (GHSA-8gfw-h6g6-vg42, thanks liuyi-academic).
- Render inline MCP tool images and inline Media3 video player cards in AI chat, add the `Video Director` system prompt preset, and surface a warning when a chat turn exhausts its MCP tool-call budget (`670aeb0a5`, `0fdb2a494`).
- Add built-in Haven MCP setup and encrypted personal memory vaults to the chat feature (`a52a297c4`).
- Add SSRF-guarded egress proxy, `web_fetch`, `run_in_uml`, and PRoot sandbox modes for the agent (`09d62ed8d`).

## v6.1.1

- Fix the "Attach certificate" menu item missing for FIDO2 `sk-` keys: the connection code already wrapped SK identities in `CertificateWrappedIdentity` and advertised the `sk-*-cert-v01` algorithms, but `CertificateMenuItems` was gated behind `havenHoldsPrivateKey`, excluding `sk-` keys (#1012, thanks author).

## v6.1.0

- Add per-profile and per-chat system prompts to AI chat: `OPENAI` connection profiles now store an optional default `openaiSystemPrompt` (included in encrypted backups), and the chat screen adds a top-bar `System prompt` sheet (`Apply to chat`, `Save to profile`, `Use profile default`, `Clear`) plus `/system`, `/system <text>`, `/system clear`, and `/system reset` composer commands.
- Add reasoning-effort discovery and controls to AI chat: parse `reasoning.supported_efforts` and `reasoning.default_effort` from `/v1/models`, surface an `Effort: <tier>` dropdown chip (`none`, `low`, `medium`, `high`, `xhigh`, or server default) and `/effort [<tier>|default]` command, and map the chosen tier to `reasoning_effort` (OpenAI-compatible), `think` (Ollama), `thinking.budget_tokens` (Anthropic), or `thinkingConfig` (Gemini).
- Stream model thinking blocks live in AI chat (`delta.reasoning_content` / `delta.reasoning`, Ollama `message.thinking`, Anthropic `thinking_delta`, and Gemini `part.thought`): display a live `Thinking…` block until answer tokens arrive, auto-collapse to a tap-to-expand `Thought` disclosure header, add `Copy thinking` to the message long-press menu, and persist thinking encrypted (`ENC:`) in `chat_messages.reasoning` (Room migration `100 -> 101`) when `/save` is enabled without re-sending prior thinking blocks in follow-up turns.
- Extend Haven MCP tools for AI profiles and completions: expose `aiRouteType`, `aiRouteProfileId` (with carrier auto-inference), and `openaiSystemPrompt` on `create_connection`, `update_connection`, and `list_connections`; report `supportedReasoningEfforts` and `defaultReasoningEffort` in `openai_list_models`; and accept per-call `systemPrompt` and `reasoningEffort` overrides in `openai_chat`.
- Hide OpenRouter `:flavour` chips (`:free`, `:online`, `:nitro`, `:floor`, `:extended`, `:batch`) in the AI chat model bar on non-OpenRouter endpoints unless a flavour suffix is already active on the selected model.

## v6.0.48

- Add subtitle font-size controls (A-/A+) to the Media3 video player, next to the Tracks button: the subtitle view's 17sp default had no UI to change it; sizes now step 12-32sp by 2sp via `SubtitleTextSize` (#961, thanks pixel4696).

## v6.0.47

- Fix stunnel pin verification accepting a copy of the pinned certificate appended after an attacker's leaf: `verifyPin()` now checks the pin against the leaf (`chain[0]`) only, for both `pin-sha256:` SPKI pins and whole-certificate SHA-256 pins (GHSA-v2m2-52p4-c224, thanks ich0x).
- Fix the global `Require post-quantum KEX` and `Refuse RSA` settings being ignored on Mosh and Eternal Terminal bootstrap connections: `moshEtBootstrapConfig()` and `bootstrapMoshEtSsh()` now apply `effectiveSshOptions()` instead of the profile's raw `sshOptions` (GHSA-8fv4-vg9v-6cmq, thanks ich0x).
- Fix wrapped-URL detection joining a trailing-slash URL with the next bullet item's first word (e.g. `http://host:8612/` absorbing `raw`): `UrlGridResolver.continuationStart()` now requires a non-bullet next row before treating a trailing delimiter as a wrap (termlib `397c90c8`).

## v6.0.46

- Fix the default Sway and nested-Wayland guest user (`haven` at `/root`) having no working passwordless `sudo` or `su`: `launchNestedWayland` now provisions the guest user through `ProotManager.provisionGuestUser` (writing `/etc/sudoers.d/haven`, `/etc/shadow`, `/etc/pam.d/su`, and the `S_ISUID` bits on `su`/`sudo`) instead of only appending `/etc/passwd` and `/etc/group` entries, so `sudo` and `su` work in nested Sway, Hyprland, Niri, and Cage sessions with no Guest user configured (#1010, thanks ich0x).
- Fix the file-browser selection bar wrapping the selected-item count vertically on narrow screens: the bar now uses a two-row layout so the count and actions no longer collide.

## v6.0.45

- Fix USB/IP export crashing release builds (`ClassCastException` in `usbfs-urb-reap`) by keeping `com.sun.jna.Library` and `com.sun.jna.Callback` interfaces and their members through R8 in `app/proguard-rules.pro` (covering `UsbfsUrbDispatcher$LibC` and `UsbfsIsoStreamer$LibC`), escaping `$` in `scripts/check-r8-kept-classes.sh`, and adding both interfaces to `scripts/r8-must-keep-classes.txt` (#1009, thanks btolfa).
- Fix two- and three-finger taps (such as right-click) being suppressed whenever zoomed in on VNC, RDP, SPICE, and GLKVM remote desktop sessions: `RemoteDesktopViewport` now gates multi-finger pan, pinch, three-finger pinch, and two-finger scroll behind `hasMultiFingerMotionPassedSlop(..., touchSlopPx)` so sub-slop finger jitter during a multi-finger tap no longer marks the viewport transformed before lift (#989, thanks onatio22).
- Halve the `terminal` variant APK download size (`80.21 MB -> 40.41 MB`, `-49.6%`; unpacked `lib/arm64-v8a/` `136.91 MB -> 59.71 MB`) and shrink `full` and `storage` release binaries: strip static `.symtab`/`.strtab` symbol tables from release `.so` outputs with NDK `llvm-strip --strip-unneeded` (preserving `.dynsym` and Go `.gopclntab`, while skipping `libvmlinux.so` and `libproot_loader.so`), gate on-device RapidOCR on `NativeFeatures.ocr` and exclude ONNX Runtime, RapidOCR `.onnx` models, foreign-arch `libqemu_*` loaders, and foreign-ABI `haven-usb` helpers from `terminal`, exclude unused `libc++_shared.so` and orphaned `:core:wayland` assets from `terminal` and `storage`, exclude unused `jcodings` `tables/Transcoder_*.bin` tables across variants, and note the lighter `storage` and `terminal` GitHub Release variants in the F-Droid listing metadata (#834, thanks mpeter50, ich0x).

## v6.0.44

- Add live H.264 video streaming (`/streamer/stream` decoded in hardware up to 30 fps with byte-exact YUV static-frame deduplication and automatic snapshot-polling fallback), per-connection and in-session relative mouse mode (`Auto`, `Absolute`, `Relative` over binary `/api/ws` frames or HTTP fallback, plus MCP `glkvmMouseMode`), `TCP_NODELAY` input sockets, and unzoomed two-finger drag scrolling to GLKVM desktop sessions (#1008, thanks Nathan-D-R).
- Fix wrapped-URL detection and OSC 8 hyperlinks in the terminal: unify 2D wrapped-URL resolution (`UrlGridResolver` in `termlib` `d102b9a6` and `SelectionToolbar`) across visual underlines, tap hit-testing, `getUrls()`, and SmartCopy (covering split-pane borders, wide-margin centered TUI boxes, mid-token wraps, single-quote boundaries, and balanced parentheses), forward raw OSC 8 hyperlink sequences to `termlib` instead of stripping them in `OscHandler` while fixing right-margin `at_phantom` column bounds and multi-row soft-wrapped OSC 8 segments, and gate the temporary `1024×64` alternate-screen PTY resize probe on potentially clipped URLs with prefix and tap-ordinal disambiguation (#1006, thanks slipstyle).
- Add an `Fn` toggle key to the keyboard toolbar (`ToolbarKey.FN`, default row 2 after `Alt`) opening a latched 2×8 `F1` to `F12` overlay alongside `Shift`, `Ctrl`, and `Alt` across terminal and desktop sessions (#1005, thanks AlphaDE); preserve IME paste text in `termlib` after context-menu paste so CyIME does not paste twice (#992, thanks xiaoqi7671); restore the background-only guard on OSC 9/777 terminal alerts and collapse repeated terminal bells, OSC alerts, `haven-notify` guest alerts, and mail-rule notifications into grouped `(×N)` updates.
- Add a built-in Media3 (`1.11.2`) media player across Local, Rclone, SMB, SFTP, Root, and SAF file browsers with automatic local HLS escalation (`HlsTranscodePlanner` stream-copy fast-path) and external HDMI / USB-C DisplayPort / wireless `Presentation` TV projection (#961, #790, thanks pixel4696); stream shared `content://` videos directly into the Convert dialog over the loopback bridge without pre-copying to disk, and add an optional guest-Linux FFmpeg toggle and one-tap `Install FFmpeg` button in the Convert dialog (#961).
- Add mTLS client certificate support (Android `KeyChain` or encrypted PKCS#12 `.p12`/`.pfx` bundles, plus TLS 1.3 post-handshake rejection checks in `Test TLS`) to `TLS (stunnel)` tunnels (#954, thanks onatio22), and add `Settings -> Tunnels -> Proxy bypass list` (`ProxyBypassRules` IPv4, IPv6, CIDR, hostname, wildcard, and `:port` exclusions across `TunnelResolver` and SSH `-D` forwarding, plus Telnet `Route through` routing) (#966).
- Wire software-key SSH agent forwarding (`SshlibAgentProvider` with `AgentSignConfirmation` and PII-redacted logs) and `tunnelPeerAddress` propagation on the `sshlib` engine, and update `connectbot/sshlib` from `0.6.13` to `0.6.16` (discussion #988, #983, #957, #518, thanks BlackDex, nikitax44, skeezmoe).
- Coalesce duplicate in-flight agent egress consent prompts with a 2-minute deny cooldown, auto-mute flooded `host:port` destinations (6 prompts / 60 s -> 10-minute mute) with per-host unmute in notifications and `Settings -> AI Agent`, and extend MCP parity across stunnel mTLS, `proxy_bypass_rules`, `play_file` `inApp`, `useGuestFfmpeg`, `externalDisplays`, and `suppressedEgressHosts` (#984).
- Suppress slow-link full-screen refresh floods (`FramebufferUpdatePacer`) and align the virtual touchpad cursor overlay on VNC sessions (#989, thanks onatio22); serialize concurrent PRoot distro downloads and select foreign-arch catalog distros before download starts (#840, thanks NAZY-OS); render the home-screen Connections widget inline via `RemoteCollectionItems` on Android 12+ and use creator BAL mode on widget `PendingIntent`s for Android 14 to 17 (#852, thanks LeoMerlino); skip user-requested `FORCE_STOPPED` swipes in the `"Android killed Haven"` banner and add a `Settings -> Diagnostics -> Background kill banner` toggle (#991, thanks orangecdf).
- Remove legacy Proton Mail bridge support while keeping generic IMAP/SMTP email, fix the USB recovery documentation link (#990, thanks ToBeUnkn0wn), and update `ironrdp` (`0.14`/`0.15`), `smallvec` (`1.16.7`), `tailscale.com` (`1.106.7`), `golang.org/x/crypto` (`0.62.0`), `org.json` (`20261213`), `org.tukaani:xz` (`1.13`), and `Apache MINA sshd` (`2.21.0`).

## v6.0.43

- Fix Telnet connections sending zero bytes and refusing window-size negotiation against servers such as BusyBox `telnetd`: `SocketTelnetLink.write()` now serializes outbound bytes onto a dedicated daemon writer thread created in `connect()` and stopped in `close()` instead of writing on the caller thread (which hit `NetworkOnMainThreadException` from `InputCoalescer` and `TerminalViewModel`), `TelnetSessionManager.policy` defaults to 80×24 so `DO NAWS` is accepted instead of rejected with `WONT NAWS`, and `TelnetIacFilter` emits `SB NAWS` right after `WILL NAWS` per RFC 1073 (#964, thanks RomanusDev).
- Fix auto-connected SSH jump hosts ignoring `HavenSshEngine sshlib` and `ssh-mldsa*` auto-selection: `ConnectionsViewModel.connectJumpHost` now routes through `clientFactory(resolveEffectiveEngineProfile(jumpProfile))` with the same FIDO, hardware-key, and OpenKeychain wiring and updated `sshOptions` as direct connects when `jumpClientFactory` is unset (discussion #988, thanks BlackDex). JSch targets still cannot tunnel through an `sshlib` jump session.
- Fix Mosh and Eternal Terminal SSH bootstrap forcing JSch even when `HavenSshEngine sshlib` is set or an `ssh-mldsa*` key is selected: `ConnectionsViewModel.bootstrapMoshEtSsh` now resolves `resolveEffectiveEngineProfile(profile)` and calls `clientFactory(engineProfile)`, `tunnelPeerAddress` moves onto `SshConnection`, and the pending-client fields, finish helpers, and `SftpViewModel` Mosh/ET SFTP fallback casts widen from `SshClient` to `SshConnection` (#983, thanks nikitax44). Tunneled Mosh with a hostname or MagicDNS target on `sshlib` still requires a literal IP (`SshlibConnection.tunnelPeerAddress` remains `null`).
- Fix VNC touchpad tap-and-drag clearing multi-selections in file managers such as Windows Explorer: `RemoteDesktopViewport` now defers the first tap for 300 ms via `TouchpadTapDeferredState`, cancels the pending click timer on a follow-up touch-down inside that window, drops the staged tap when a drag starts (in both relative-delta and virtual-cursor paths), flushes both taps in order on a double-tap lift, flushes overdue taps on a late non-follow-up touch, and cancels pending state on input-mode changes or multi-finger/long-hold gestures (#955, thanks onatio22).

## v6.0.42

- Fix GLKVM and terminal sluggishness, slow/sticky GLKVM typing, missing soft-IME held-key repeats, and two-finger viewport drag clicks: settle `RobotEyesIcon` once instead of running a continuous 90 Hz transition, replace 1 Hz active-window tickers with exact transition scheduling, reuse GLKVM framebuffers via `inBitmap` and `frameSeq`, pause inactive or backgrounded phone desktop polling (while keeping externally projected tabs active), stream GLKVM key taps, shortcuts, typing, and pointer/wheel HID events as low-latency binary frames over the open `/api/ws` session (falling back to stateless single-key `/api/hid/events/send_key` or atomic `/api/hid/events/send_shortcut` over REST without key auto-repeat or `kvmd` `send_shortcut` 50 ms step sleeps), add bounded held-key repeat and empty-buffer `deleteSurroundingText` underflow forwarding in `RemoteDesktopImeField` so holding Backspace or soft navigation keys repeats cleanly on desktop viewers, suppress mouse clicks and honor a multi-finger chord grace window during two-finger viewport drags, gate `termlib` accessibility overlays on active screen-reader services to eliminate background ContentCapture scanning, eliminate composition-phase snapshot reads and draw allocations in `Terminal` / `TerminalScreenState` / `TerminalLine`, and split `TerminalScreen` helper sections below ART's JIT compiler instruction limit.
- Add Telnet connections with detach-gap replay and clean tab-close session teardown (#964, thanks RomanusDev), native archive inspection and extraction (ZIP, WinZip AES, 7z, name-encoding selector, `archive-tools` pack fallback, and single-archive share-intake auto-open) (#959, #960, thanks pixel4696), SFTP multi-selection batch downloads to SAF document trees (#962, thanks xchara-2026), and OSC 7 directory handoff to the paperclip Send-a-file folder picker (#981, thanks jordanwoodson).
- Add Tailscale exit nodes to the tunnel editor (#985, thanks marcodallagatta): an exit-node dropdown filled by an explicit Fetch tap (the fetch briefly joins the tailnet as a temporary device), applied on the next connect, with connection profiles riding the tunnel inheriting the choice.
- Add an emergency-stop button to every agent consent sheet (#984): one tap denies all pending prompts and disables the MCP agent endpoint, so a flooding client cannot keep holding the phone behind repeated permission dialogs.
- Fix VNC toolbar and IME shifted keysym dispatch (#982, thanks showermat), RDP scroll-wheel axis forwarding, Gboard soft-IME Backspace repeat on remote-desktop viewers, a `termlib` one-tap-backspace runaway with FUTO Keyboard (#986, thanks slipstyle), and `termlib` single-quote URL boundaries (#791, thanks UlyssesZh); update `rclone` (`1.76.1`), `tailscale` (`1.106.5`), `sshlib` (`0.6.13`), `ironrdp` (`0.13`/`0.14`), and `apache-mime4j` (`0.8.16`).

## v6.0.41

- Add share intake (`ACTION_SEND` / `SEND_MULTIPLE`, any MIME type): sharing a file from any app into Haven copies it into the public Downloads folder (the same directory the Files tab's `Downloads` volume lists, so it appears immediately) and opens the Files tab there with a snackbar naming what was saved; name collisions become `name (1).ext` instead of overwriting, and on devices where Haven lacks "All files access" the copy goes through `MediaStore.Downloads` with `IS_PENDING` held for the duration of the write, so scoped storage is covered and no partial file is ever visible to other apps (#959, thanks pixel4696).

## v6.0.40

- Fix a `TLS (stunnel)` connection staying idle, with its own `Port Forwards` never bound, while another connection was routed through it via `Route through`: `StunnelProfileSessionManager` now follows the live tunnel, verifies the TLS handshake, binds the connection's enabled forwards on it, and reports the connection as connected for as long as that tunnel is up; disconnecting the row keeps it idle until the tunnel is next brought up, and tapping the row takes it over as a leased session (#956, thanks excurso).

## v6.0.39

- Fix NetBird tunnels against hosted management servers failing at startup with `read initial settings: invalid msg, required network map`: `nbbridge` `GrpcClient.GetNetworkMap` now decodes a `NetworkMapEnvelope` (`Version == ComponentNetworkMap`) via `networkmap.EnvelopeToNetworkMap` when the legacy `NetworkMap` field is nil, keeping legacy self-hosted server responses unchanged (#953, thanks durkadoctor).

## v6.0.38

- Add daemonless `Dockerfile` builds (`OciDockerfileBuilder`: single- and multi-stage `FROM ... AS`, `COPY --from`, `.dockerignore` glob filtering, `ARG`/`ENV` interpolation, `WORKDIR`, `COPY`, `ADD` local archive extraction and URL download, `RUN` inside PRoot/`chroot-ng`, `USER`, `EXPOSE`, `ENTRYPOINT`, and `CMD`), multi-service `docker-compose.yml` project execution (`ComposeFileParser` and `OciContainerManager`: separate-folder relative `build:` contexts, `.env` and `env_file:` interpolation, guest-aware `-b` bind mounts, `/etc/hosts` `127.0.0.1` service-name aliases, `depends_on` ordering, loopback TCP port relays, disk-backed rolling logs, and `/proc` descendant tracee reaping on `down`/`stop`), an in-guest `docker` / `docker-compose` / `haven-docker` CLI (`libhaven-oci.so` over a `SO_PEERCRED`-verified Unix socket), and MCP `build_oci_distro` and `compose_oci_project` tools (#863, thanks DragonXen).
- Route Eternal Terminal (`et-kotlin` `EtTransport`) port `2022` data connections through the profile's configured in-app tunnel (`Yggdrasil`, `WireGuard`, `Tailscale`, `NetBird`, `OpenVPN`, `AnyConnect`, `Cloudflare Access`, and `stunnel`) or `SOCKS`/`HTTP` proxy via `TunnelResolver.socketDialer(profile)` (`TunneledSocket`), normalize bracketed `[200:...]` IPv6 mesh literals across `TunnelResolver` and `YggdrasilTunnel`, and release acquired tunnel leases on ET bootstrap failure (#952, thanks durkadoctor).
- Update `androidx.compose:compose-bom` (`2026.12.00` / Material3 `1.5.0`) and `compileSdk` (`37.1`) (#951).

## v6.0.37

- Add an automatic BouncyCastle JSSE (`bctls-jdk18on`) TLS handshake and PKIX fallback in `StunnelTunnel` (`Test TLS`, `Fetch & pin cert`, `Transport -> TLS (stunnel)`, and `Route through`) when Android's platform BoringSSL/Conscrypt `SSLSocket` fails `ClientHello` signature-algorithm negotiation (`tls_choose_sigalg` / `no suitable signature algorithm`) against `stunnel` servers presenting `Ed25519`, `Ed448`, `ECDSA P-521` (`secp521r1`), or restricted `RSASSA-PSS` certificates, latching onto the fallback `SSLContext` for subsequent session-resumed streams while keeping native BoringSSL for `RSA` and `ECDSA P-256` / `P-384` servers (#937, thanks excurso).
- Add a separate `Certificate hostname (optional)` (`stunnel` `checkHost`) field alongside `Custom SNI (optional)` across `New Connection -> Transport -> TLS (stunnel)`, `Settings -> Tunnels`, and MCP `create_tunnel` (`stunnelVerifyHost`) so `ClientHello` SNI service routing and X.509 SAN/CN verification can be configured independently (#937, thanks excurso).
- Update `rustls` (`0.23.48`), `sha2` (`0.11.3`), `tailscale.com` (`1.106.4`), `google.golang.org/grpc` (`1.87.0-dev`), `androidx.biometric` (`1.4.0`), and `hilt` (`2.61`).

## v6.0.36

- Expose client-mode `stunnel` as a first-class connection transport (`New Connection -> Transport -> TLS (stunnel)`) on the `Connections` list alongside `Settings -> Tunnels` and `Route through`: add `StunnelProfileSessionManager` with immediate TLS handshake and certificate/pin verification on connect, foreground service keepalive, multi-rule `Local (-L)` and `Dynamic (-D)` dual SOCKS5/HTTP proxy `Port Forwards` with live hot-reload while connected, and `Route through` carrier nesting in the Connections tree (#937, thanks excurso).
- Add `Pin to top` / `Unpin` and biometric or device-credential `Lock against deletion` / `Unlock` (via long-press menu and left-swipe gesture, persisted in DataStore with zero Room schema migration and fail-closed `BiometricGate` fresh authentication) across `Connections`, PRoot distros, and QEMU System VM images, plus an explicit delete confirmation dialog for unlocked QEMU System VM disk images (#940, thanks qtgf520).

## v6.0.35

- Default `Settings -> Terminal -> Resize terminal for keyboard` back to `Auto` with inner-pane-aware multiplexer tracking: standalone alternate-screen TUIs (`vim`, `htop`, `mc`, `less`) automatically resize (`SIGWINCH`) above the soft keyboard while plain shells and primary-screen mouse-mode CLIs stay un-reflowed, and Haven-managed `tmux` / `byobu` sessions track session-scoped `#{alternate_on}` and `#{window_panes}` via stripped OSC title markers so single primary-screen `tmux` panes avoid `SIGWINCH` transcript rescrolls while inner TUIs and split panes auto-resize (#936, thanks excurso, AlphaDE).
- Add bidirectional local touch and two-finger viewport panning across keyboard-covered rows (`[0, coveredPx]`) in `termlib` when a terminal grid is un-reflowed (`Off` or single-pane `tmux` under `Auto`), letting users pan smoothly between row 0 and the bottom `tmux` status bar without triggering `tmux` copy-mode and snapping back to the cursor on typing (#936, thanks AlphaDE).
- Latch the pre-`SIGWINCH` snapshot across the initial SSH round-trip (`180 ms` cap) on alternate-screen resizes in `termlib` so remote TUIs and `tmux` redraw in one step without an intermediate locally-cropped frame, and extend high-velocity scroll-flood coalescing across mid-dump pauses (#936).

## v6.0.34

- Add a direct `Settings -> Tunnels` section that opens `TunnelsScreen` without editing a connection profile first, matching the existing desktop routing guidance across all 13 locales and making standalone local proxy and VPN tunnels (`WireGuard`, `Tailscale`, `NetBird`, `OpenVPN`, `AnyConnect`, `Yggdrasil`, and `stunnel`) reachable directly from `Settings` (#937, thanks excurso).
- Expand the published Guest Recipe Catalog (`docs/recipes/index.json`) with `intellij-idea` (SHA-256-verified streaming installer for JetBrains IntelliJ IDEA 2026.3.1 on `aarch64` and `x86_64` glibc guests with rootless PRoot JCEF sandbox override and non-reparenting WM env flag), `geany` (lightweight GTK3 IDE across `APK`, `APT`, `PACMAN`, and `XBPS`), and `sqlitebrowser` (`DB Browser for SQLite` across `APK`, `APT`, `PACMAN`, and `XBPS`) (#841, #734, #891, thanks sugerpersion).

## v6.0.33

- Auto-select the `sshlib` SSH engine when a connection profile uses a post-quantum or hybrid `ssh-mldsa*` key without an explicit engine override, add on-device `ML-DSA-44 + Ed25519` (`ssh-mldsa44-ed25519`) OpenSSH v1 key generation in `Keys -> Generate SSH Key` and MCP `generate_ssh_key` (`keyType="mldsa44-ed25519"`), keep `ssh-mldsa*` host-key and public-key algorithms enabled on `sshlib` when `Refuse RSA` is active, and surface actionable `sshlib` guidance if JSch encounters an ML-DSA key on a forced-JSch profile (#939, thanks federicofantini).
- Sync `reticulum-kt` with upstream `torlando-tech/reticulum-kt` (`53d72efb`): bound `Transport` packet-hashlist deduplication windows and Room SQL / file startup loads to the Android memory budget with O(1) window rotation (avoiding heap OOMs on large persisted hashlists), adopt firmware-clamped or PA-quantised `0..37 dBm` RNode TX power during radio validation while rejecting out-of-range configured values pre-handshake, and handle ratchet lookups cleanly when no Reticulum instance is active.

## v6.0.32

- Add an in-app Guest Recipe Catalog browser (`Browse catalog...` next to `Import recipe...` on both `App windows` and `Guest services` in `Desktop -> Manage`, plus `browse_guest_recipe_catalog` and selective `ids` / `useCatalog` / `setCatalogUrl` support on `import_guest_recipes` over MCP) backed by a validated `schemaVersion: 1` catalog index at `docs/recipes/index.json` (`https://glasshaven.github.io/Haven/recipes/index.json`, with `raw.githubusercontent.com` fallback and persisted custom `https://` catalog URLs), seeded with 6 GUI App Packs (`gimp`, `inkscape`, `libreoffice`, `mpv`, `audacity`, `kicad`) and 3 loopback Guest Service Presets (`redis`, `postgresql`, `syncthing`), with active-distro compatibility filtering, per-recipe shell script inspection before adding, and multi-select import (#891, thanks pixel4696).

## v6.0.31

- Add client-mode `stunnel` TLS tunneling (`Tunnels`, connection profile `Route through`, and `create_tunnel` `type=STUNNEL` over MCP) with custom TLS SNI decoupled from the dial host/IP, system CA / custom CA or self-signed leaf PEM / SHA-256 X.509 DER and `pin-sha256:` SPKI pinning, inline `Test TLS` and `Fetch & pin cert`, TLS 1.2 and TLS 1.3 session resumption across streams via a shared `SSLContext` and Conscrypt session tickets, a dual-protocol `127.0.0.1:<localPort>` listener accepting both SOCKS4/5 and HTTP `CONNECT` / forward-proxy requests in `SOCKS5` and `HTTP_PROXY` upstream modes, `RAW_TCP` passthrough mode, and optional carrier-tunnel or physical-network underlay binding (#937, thanks excurso).
- Skip pre-shell `exec` platform probes (`RemotePlatform.detect`) when `SessionManager.NONE` or a POSIX-only multiplexer is configured and on single-shell network-appliance SSH banners (`SSH-2.0-HUAWEI-*`, Cisco IOS, Comware, FortiSSH, RGOS, ZTE), and reconnect directly into a `shell` channel when an unknown server drops the transport during a pre-shell `exec` probe instead of failing with `"session is down."` (#938, thanks fsyxhua).
- Bind `Desktop -> Manage` distro terminal launches (`openShellForDistro`, `openTerminalInDesktop`, and headless `open_local_shell`) to the selected distro rootfs and label instead of matching a `LOCAL` profile pinned to another `prootDistroId`, refresh `ConnectionEditDialog`'s installed-distro picker when opened after an OCI pull, and log the resolved distro ID and rootfs directory name on local guest launch (#863, thanks DragonXen).

## v6.0.30

- Add daemonless OCI Distribution v2 and Docker Registry v2 image pulling (`Pull OCI / Docker image...` in `Desktop -> Manage` and `pull_oci_distro` over MCP) so public container images (`ubuntu:24.04`, `debian:trixie-slim`, `alpine:3.21`, `ghcr.io/owner/app:tag`, or `@sha256:...`) can be downloaded and extracted directly into guest rootfses without a container daemon or user namespaces, including multi-arch OCI index resolution, anonymous `Bearer` token exchange, cross-origin CDN redirect `Authorization` stripping, SHA-256 verification on manifests/config/layers, `.wh.<name>` and `.wh..wh..opq` whiteout handling, `/etc/profile.d/haven-oci-env.sh` environment generation, `/etc/os-release` package-family auto-detection, `.haven-oci.json` metadata (`ociImage` in `list_distros` and `inspect_proot`), and foreign-arch `qemu-user` execution (#863, thanks DragonXen).

## v6.0.29

- Add configurable loopback TCP port forwarding (`127.0.0.1:<hostPort>-:<guestPort>`, with single-port `5555` shorthand) for local QEMU system VMs (`x86_64` `pc`/`q35` and `aarch64` `virt`), including import-time configuration and a per-image `TCP ports` editor in `Desktop -> Manage`, `.ports` sidecar persistence, VNC port collision avoidance, and `portForwards` support across `list_system_vm_images`, `import_system_vm_image`, `start_system_vm`, and the new `update_system_vm_image` MCP tool (#934, thanks qtgf520).
- Upgrade `golang.org/x/crypto` from `v0.59.0` to `v0.60.0` in `rclone-android`, and retry Go / `gomobile` module downloads over HTTP/1.1 (`GODEBUG=http2client=0`) when `sum.golang.org` resets HTTP/2 streams during cold native builds.

## v6.0.28

- Add bulk SSH host import (reachable from the Connections top bar and `New Connection -> SSH`) supporting OpenSSH `~/.ssh/config` (`Host` aliases, first-match-wins wildcard defaults, `%h` hostname token expansion, `ProxyJump`, and `# group:` comments), `netcatty-mobile-export.json` / host-list JSON exports (`customGroups`, `mosh` protocol, and `hostChain` jump links), and headered or headerless CSV files, with preview checkboxes, duplicate skipping, and destination group selection (#933, thanks sysoncloud).
- Drain `rustls` decrypted plaintext incrementally inside `SharedTls::read` (preserving unread socket ciphertext across calls, retrying `EINTR` in the RDP session loop, and chunking `SharedTls::write` within `rustls` buffer limits) so high-throughput RDP streams such as `gnome-remote-desktop` H.264/AVC420 do not disconnect with `"received plaintext buffer full"` (#931, #932, thanks xchacha20-poly1305).

## v6.0.27

- Stream Arch Linux `pacman` download and install progress live over `stdbuf -oL` and deduplicate `libalpm` detached `.sig` download events so multi-package transactions count `1/N..N/N` instead of flushing in a single 4 KB chunk (#840, thanks ambergnulinux).
- Suppress PRoot idle reaping while rootfs or desktop setup is running, preserve interrupted foreign-arch catalog setups across background kills with a resumable `Retry this step` banner instead of reverting to `install distro first`, refresh Desktop Manager catalog state via `ProotManager.catalogRev`, and automatically migrate outdated Haven-seeded Sway and `fuzzel.ini` defaults on desktop start (#840, thanks ambergnulinux).
- Upgrade `github.com/pkg/sftp` from `v1.13.11` to `v1.13.13` in `rclone-android` (`GHSA-xgcg-wgmj-5rw3`).

## v6.0.26

- Run Kotlin compilation in-process by default in `gradle.properties` (`kotlin.compiler.execution.strategy=in-process`) and cap the default Gradle daemon at `5632m` heap + `1024m` Metaspace (keeping `-Xmx8192m` explicitly on GitHub Actions `.aab` bundle builds) so single-ABI release APK builds in 8 GB containerised environments such as F-Droid's `checkupdates-bot` GitLab CI do not spawn a separate `3 GB` `KotlinCompileDaemon` alongside R8 minification and get OOM-killed.

## v6.0.25

- Preserve Ubuntu 26.04 (`ubuntu-resolute`) `rust-coreutils 0.10.0` utilities and other hardlinked binaries across `apt upgrade` when `proot` and `chroot-ng` share a guest rootfs: support `chroot-ng` 1-hop `.l2s.<ino>` link groups and `/proc/self/exe` resolution in `proot`, normalise `/data/user/0` symlink aliases against `/data/data` in both `proot` and `buildChrootNgCommand`, keep guest-relative `/.l2s/` symlinks intact on `chroot-ng` lookups, restore `04755` setuid bits on Ubuntu 26.04's `/usr/bin/sudo.ws` and `/usr/lib/cargo/bin/sudo`, and install `whiptail` during APT distro baseline setup so `debconf` does not complain about missing `Dialog` / `DISPLAY` frontends during `apt` and `dkms` runs (#929, thanks ich0x).

## v6.0.24

- Keep multi-row and TUI-viewport-clipped URLs intact on tap, underline, and smart copy: recognise margin-saturated URL rows (including hostname-dot wraps) across narrow TUI padding, and briefly widen active alternate-screen sessions (`tmux`, `agy`, `claude`, `opencode`) off-screen to unwrap truncated links onto a single line before restoring the original terminal dimensions.
- Rotate any existing remote backup to `.prev` before overwriting on push, and stop automatic background sync from overwriting a remote backup whose `created` timestamp is newer than a recently restored local backup file.
- Drain PTY/SSH output into `TerminalEmulator.writeInput` in frame-budgeted slices (`64 KiB` / `6 ms` per `16 ms` interval) with `256 KiB` high-water backpressure on background reader threads so instantaneous local `cat` / `jq` bursts render progressively without triggering ANRs, and expand long-press / `WORD` / `LINE` selections across `libvterm` soft-wrapped rows (#928, thanks DragonXen).
- Forward the local HTTPS MCP listener (`127.0.0.1:8750..8759`) over `MCP over SSH` onto a dedicated `McpOrigin.TUNNELED` TLS loopback binder (`8760..8769`) when `Expose local HTTPS listener` is enabled so remote SSH clients can use `https://127.0.0.1:<httpsPort>/mcp` verified against Haven's local CA without inheriting loopback auto-trust, and prefer the forwarded HTTPS URL in `Copy MCP client config` and `Copy endpoint URL` when bound (#926, thanks arslandevpk).
- Replace the oversized 5-option `Address family` segmented button row in the connection profile editor with a compact dropdown matching `Identity` and `Bind local address` (#927, thanks Az-1-2).

## v6.0.23

- Add opt-in one-finger mouse drag for remote TUI mouse modes (`Settings > Terminal > One-finger mouse drag in apps`, off by default so one-finger swipe continues scrolling scrollback unless enabled; `GlassHaven/termlib#3`, thanks esuslik).
- Keep bottom-anchored DECSTBM scroll regions (`1..rows`) anchored when the terminal grows, fix `libvterm` `lineinfos` reallocation on resize without a callback, and preserve default foreground and background attributes across backfilled scrollback rows so RouterOS and similar status-bar TUIs do not lose or miscolour output on resize (`GlassHaven/termlib#4`, thanks mskvortsov).
- Honour `shmaddr` and `SHM_REMAP` / `SHM_RND` / `SHM_RDONLY` in `proot --sysvipc` `shmat()` so Xfce4 (`xfwm4`, `xfce4-panel`, `xfdesktop`, `xfce4-terminal`) and X11 MIT-SHM clients no longer abort on `qemu-user` `target_shmat: Assertion 'test == want' failed` in foreign-arch distros like `Arch Linux x86_64`, seed Sway/fuzzel/foot configs into non-root guest homes, avoid sending stored X11 VNC passwords to unauthenticated `wayvnc` sessions, verify `swaybg`/`wayvnc`/`foot` before marking Sway installed, and run desktop installs on the background scope (#840, thanks ambergnulinux).
- Resume interrupted guest Linux rootfs downloads via HTTP `Range` `.part` files, retain SHA-256-verified cached tarballs until `ROOTFS_READY_MARKER` completes, resume incomplete rootfs setup and desktop package installs in place without wiping `/var/cache/pacman/pkg`, and add `DisableSandbox` to `/etc/pacman.conf` under PRoot (#840, thanks ambergnulinux).
- Resolve `Copy MCP client config` and `Copy endpoint URL` in Settings from the live active endpoint (`MCP over SSH` remote forward, reverse tunnel, LAN listener, device-local HTTPS, or bound device-local HTTP port) instead of a hardcoded `http://127.0.0.1:8730/mcp` URL, and clarify in Settings that the HTTPS listener stays device-local rather than forwarding over SSH (#926, thanks arslandevpk).

## v6.0.22

- Cut RDP AVC420 (`KRDP` / `EGFX`) chroma plane packing overhead in `Avc420MediaCodecDecoder` by copying each source `DirectByteBuffer` row in a single bulk transfer before de-interleaving `NV12` / `NV21` chroma in memory instead of issuing per-sample JNI `ByteBuffer.get(int)` calls (`~124 ms` down to single-digit milliseconds per `4480x1754` frame).
- Decouple blocking socket reads from the `rustls::ClientConnection` lock in `rdp-transport` (`SharedTls`), wake `input_thread` immediately via `Condvar`, enable `TCP_NODELAY` on RDP and SSH SOCKS5 forward sockets, and separate coalesced `press + release` batches by `12 ms` so pointer clicks flush immediately without stalling behind idle socket read timeouts or getting dropped on Wayland/XDG-Portal servers.

## v6.0.21

- Raise the remote-desktop pinch-zoom ceiling to `20x` across RDP, SPICE, GLKVM, and VNC (including `TOUCHSCREEN` viewport navigation) so wide multi-monitor desktops viewed on portrait phones can zoom in two additional doublings beyond the prior `5x` limit.
- Allow manual zoomed viewport panning to pull remote desktop edges up to `30%` inward from the phone display bezel (ramping back to `0` at `1x` zoom and preserved across touchpad cursor follow) so small controls at far corners or edges can be positioned away from curved glass, rounded corners, and floating toolbars.
- Add `rdpUseNla` support to the `create_connection`, `update_connection`, and `list_connections` MCP tools for SSL/TLS-only RDP servers such as KRDP with PAM system-user login.

## v6.0.20

- Make jump-host and SSH-carrier sub-connections collapsible in the Connections tab via a quick tap on the trailing reorder handle (or the long-press menu), persisted across launches with a collapsed child count badge and automatic expansion while filtering (#925, thanks excurso).
- Nest SPICE-over-SSH and GLKVM-over-SSH profiles under their SSH carrier in the Connections tree when SSH forwarding is enabled.
- Add a SPICE `Image compression` setting (`Auto`, `LZ4`, `Auto LZ`, `Auto GLZ`, `QUIC`, `GLZ`, `LZ`, or `Off`) in both the SPICE profile editor and the live Desktop viewer action bar via `SPICE_MSGC_DISPLAY_PREFERRED_COMPRESSION`, plus `spiceCompression` support in backups and MCP connection tools (#607).

## v6.0.19

- Add optional per-signature confirmation for forwarded SSH software agent keys (`Settings > Security > Ask before forwarded key use`: `Off`, `Tap Allow or Deny`, or `Fingerprint or screen lock`, off by default) across foreground dialogs, `BiometricPrompt`, and background notifications (#922, thanks skytux).
- Add configurable wait time before refusing forwarded-agent signature requests (`30`, `60`, `120`, or `300` seconds) and show the parsed signature purpose (`log in as <user>` for RFC 4252 / host-bound SSH userauth, `sign data (label <namespace>)` for `PROTOCOL.sshsig`, or `not recognised`) with Unicode control/format display sanitisation (#924, thanks skytux).

## v6.0.18

- Default `Resize terminal for keyboard` (`terminal_keyboard_reflow_mode`) to `Off` and share the measured keyboard-hidden viewport height across terminal tabs so soft-keyboard toggles and tab switches keep a fixed PTY row count and shift the rendered canvas upward without sending `SIGWINCH`.
- Coalesce rapid multi-screen scroll bursts (`>= 2 * rows` within `80 ms`) in `termlib` even when no local `resize` fired (such as `tmux` `window-size latest` resizing a shared session on tab focus or a primary-screen CLI TUI reprinting its transcript), replace per-cell JNI `ScreenCell`/`ArrayList` allocations in `pushScrollbackLine` with packed primitive arrays, and pass `-T sync` on `tmux` and `rmux` attach when supported.
- Add SPICE `SPICE_IMAGE_TYPE_JPEG` (`105`) and `SPICE_IMAGE_TYPE_LZ4` (`109`) image decoding and `SPICE_MSGC_DISPLAY_PREFERRED_COMPRESSION` (`103`) runtime capability negotiation in `spice-kotlin` and `SpiceSession` (#607).

## v6.0.17

- Shape contiguous single-width terminal cells sharing style and script attributes as a single HarfBuzz `Canvas.drawText` run (`"calt" 1, "liga" 1, "clig" 1`) and enable `isSubpixelText` in `termlib` so custom fonts such as Maple Mono render OpenType contextual alternates, programming ligatures, and subpixel punctuation positions while keeping box-drawing, Braille, emoji, and Nerd Font Private Use Area glyphs pinned to individual column edges and falling back to per-cell coordinates on non-monospace typefaces (#853, thanks om2mo).

## v6.0.16

- Open a separate `UsbDeviceConnection` per USB interface in `UsbBroker` (routing interface- and endpoint-recipient `ep0` control transfers to the owning interface handle) and service USB/IP interrupt-IN and bulk-IN URBs via continuous kernel-queued `usbfs` `USBDEVFS_SUBMITURB` / `USBDEVFS_DISCARDURB` requests (`poll(POLLOUT)` + `USBDEVFS_REAPURBNDELAY`, falling back to chunked `bulkTransfer` when unavailable) so standing interrupt-IN polls no longer stall other interfaces or race short-packet boundaries (#854).

## v6.0.15

- Fix displaced touchpad bounds and dead single taps on SPICE `virtio` (non-3D) and other `SPICE_MOUSE_MODE_SERVER` PS/2 relative-mouse guests by forwarding unclamped sub-pixel touchpad deltas directly (`sendMouseDelta`), automatically switching `DIRECT` / `TOUCHSCREEN` sessions into `TOUCHPAD` mode while server mouse mode is active, clicking in place without sending a clamped `virtualCursor` jump, flushing parked motion ahead of button presses, and hiding the displaced client fallback cursor (#608, thanks empanadablues).

## v6.0.14

- Support DEC private mode 2026 synchronized output (`CSI ? 2026 h` / `l` and `DECRQM` `CSI ? 2026 $ p`) in `termlib` with a `250 ms` safety timeout and advertise `xterm*:sync` on `tmux`, `byobu`, and `rmux` attach so synchronized full-screen redraws keep the cached snapshot on screen instead of painting intermediate scroll frames.
- Preserve clipped/padded cached row cells across width-changing resizes instead of blanking `currentLines`, and coalesce post-resize alternate-screen input bursts across a `90 ms` quiet window (`1200 ms` max hold) so multi-chunk multiplexer `SIGWINCH` redraws do not scroll intermediate frames at display refresh rate.
- Defer `terminalEmulator.resize` while a two-finger pinch-to-zoom gesture is active until finger-up, and expand `Resize terminal for keyboard` into `Off / Auto / Always` (`terminal_keyboard_reflow_mode`) so `Off` shifts the rendered viewport upward on soft-keyboard toggles even in `tmux` and alternate-screen sessions without sending `SIGWINCH`.

## v6.0.13

- Keep the selected navigation tab across biometric lock and unlock instead of resetting to Connections or flashing page 0 while tab-visibility flows load (#923, thanks fredericklawrence).

## v6.0.12

- Update Bouncy Castle (`org.bouncycastle:bcprov-jdk18on`) from `1.84` to `1.87` to resolve `CVE-2026-8763` (`GHSA-9pwp-9qqc-pr26`, X.509 Name Constraints bypass via trailing dot in `rfc822Name` and `URI`) and `CVE-2026-13506` (`GHSA-qp49-qgx5-5m26`, lazy ASN.1 sequence nesting-depth bypass).

## v6.0.11

- Update `JSch` to `2.28.9` to enforce negotiated host-key algorithms in `KeyExchange.verify`, cap server-announced remote packet sizes, apply wildcard `@revoked` and negated `known_hosts` host patterns, write `KeyPair` private keys with mode `0600`, and restore `useSubjectCredsOnly` after GSSAPI init.
- Update ConnectBot `sshlib` (`ssh-proto`) to `0.6.11` to send SSH agent forwarding requests before opening the session channel, unblock channel writers, and validate SFTP replies.

## v6.0.10

- Add a SHA-256-verified prebuilt `/opt/qemu11` (`QEMU 11.1.3` + `virglrenderer` Venus socket bridge + PRoot surfaceless `egl-headless` patch) download fast-path for Ubuntu 26.04 LTS (`arm64`) in `Upgrade QEMU 11 + Virgl` and MCP `upgrade_system_vm_qemu` (`forceSourceBuild` overrides), installing only runtime shared libraries plus OVMF and `swtpm` while keeping source compilation (with Python 3.14 offline `mkvenv` wheel dependencies fixed) as the fallback on other distros (#829, thanks pixel4696).

## v6.0.9

- Parse OpenSSH-style `-D [bind_address:]port`, `-L`, `-R`, `-p`, `-l`, and `-N` flags in the Connections Quick Connect bar so one-off SOCKS5 and port-forwarding sessions connect without saving a profile, prompting only for the password when a username is given and showing active ephemeral forwards with a one-tap Disconnect row (#919, thanks ambergnulinux).
- Route NetBird (`nbbridge`) TCP underlay connections (management gRPC, signal gRPC, WebSocket relay, TURN-over-TCP, and SSH JWT OIDC device-flow requests) through an outer carrier tunnel's loopback SOCKS5 listener via `Route underlay through` and `netbirdUnderlayTunnelId` when the phone is off-LAN (#876).
- Add a built-in `Ollama` (`127.0.0.1:11434`) guest service preset in `Desktop -> Services` (`GuestServiceCatalog`) across Alpine, Arch, Debian/Ubuntu, and Void 64-bit Linux guests (#858, thanks sugerpersion and pixel4696).
- Note higher CPU and battery consumption on QEMU-emulated foreign-architecture Linux distros in the distro picker and download confirmation dialog across all 13 locales, and clarify the initial distro selector chip before first install (#912, thanks ambergnulinux).

## v6.0.8

- Fix RDP Kerberos CredSSP authentication failing on the final SPNEGO `mechListMIC` check against Windows servers (`invalid MIC token sequence number: expected N but got 0`) by patching `sspi` to upstream `Devolutions/sspi-rs#772`, and scrub uppercase/lowercase Kerberos realm names from verbose logs (#920, thanks bradin-mcclelland).

## v6.0.7

- Add RDP Kerberos authentication inside CredSSP / NLA (SPNEGO) with automatic `_kerberos._tcp.<realm>` DNS SRV discovery on the active network (including always-on VPNs), an optional manual KDC server override, fail-closed SOCKS5 routing for in-app tunnels, and proper `TERMSRV/<hostname>` SPNs over SSH forwards (#920, thanks bradin-mcclelland).

## v6.0.6

- Align terminal URL visual underlines in `termlib` with `TerminalScreenState`'s cached multi-line URL grid so lines after an explicit newline (such as `/1` in `https://example.com\n/1`) are no longer underlined when tap-to-open ends the link at the newline (#791, thanks UlyssesZh).
- Recover agent consent and presentation modal bottom sheets (`ConsentHost` and `PresentationHost`) from cancelled mid-hide animations so back-to-back prompts always animate back into view instead of appearing as a blank scrim until tapped.

## v6.0.5

- Coalesce non-escape multi-byte UTF-8 chunks in `InputCoalescer` alongside single-byte ASCII and CR inputs so multi-line Android keyboard clipboard pastes containing CJK or other Unicode characters land in one atomic PTY write instead of flushing mid-paste and interleaving with shell output (#911, thanks iptsh).

## v6.0.4

- Export `PROMPT_COMMAND` with `shopt -s checkwinsize` and a `PROMPT_SP`-style partial-line spacer (preserving `$?`) when launching custom `*bash*` executables in Android Shell profiles, and apply Haven's colored `PS1` with bash `\[...\]` non-printing delimiters when `Color prompt` is enabled without a custom `PS1` (#911, thanks iptsh).

## v6.0.3

- Advertise a companion `rdpdr` static channel with an initial empty `ClientDeviceListAnnounce` when RDP audio playback (`Play on device`) is enabled without a shared folder, and switch `AUDIO_PLAYBACK_DVC` and `AUDIO_PLAYBACK_LOSSY_DVC` to reusable DVC factories so Windows 10/11 can reopen the audio channel cleanly; also stream Settings `Capture logcat` directly into Android `MediaStore.Downloads` instead of shell-redirecting to `/sdcard/Download` so captured logs are no longer 0 bytes under scoped storage (#910, thanks CXwudi).
- Run the jump host profile's SPA (`fwknop`) and port-knock `preConnect` hook before dialing jump hosts and SSH tunnel carriers (#917, #918, thanks nikmosi).
- Emit a `PROMPT_SP`-style spacer in Haven's colored Android Shell prompt so partial-line command output wraps onto its own line before `PS1`, and update `termlib` so vertical scrollback reaches row 0 and the oldest scrollback lines while the soft keyboard is open (#911, thanks iptsh).
- Keep failed foreign-arch Local Linux distros visible in the distro picker instead of hiding them after a failed install, so users can retry installation (#840, thanks ambergnulinux).
- Avoid a double `v` prefix on MCP client pairing version strings, update `uniffi` to 0.33.0 and `tailscale.com` to 1.106.1, and stabilize async test timing in `ProotManagerInstallMarkerTest` and `MutinyLiveIntegrationTest`.

## v6.0.2

- Fix silent RDP audio on Windows 10/11 and GNOME Remote Desktop by echoing the full wire `wPackSize` in `TrainingConfirm` per MS-RDPEA 2.2.3.2, entering `Ready` immediately after format negotiation so `SetVolume` or `Wave2` packets (including `AUDIO_PLAYBACK_LOSSY_DVC`) arriving before or without `SNDC_TRAINING` do not mute the session, and routing RDPSND diagnostics to `android_logger` (#910, thanks CXwudi).
- Add trackpad-style two-finger scrolling with configurable sensitivity, inversion, and momentum across VNC, RDP, SPICE, and Wayland remote desktops (#899, thanks boyce-ywr).
- Compact the Connections list with right-aligned drag handles, merge quick-connect and filter into a single `Filter, or user@host` bar, tighten the Workspaces header, and support drag-reordering for connections nested under a jump host (#905, #906, thanks boyce-ywr).
- Fix SSH session-manager probing on Windows cmd/PowerShell hosts (#902), skip injecting session-manager commands while an alternate-screen program is active (#908), make the session-manager attach banner dismissible and tighten the Keys Switch row (#907), and match VNC auth-failure hints to the scheme that actually ran (#901, thanks boyce-ywr).
- Add subtle `KEYBOARD_TAP` haptic feedback on keyboard toolbar taps and hold-repeat starts with a Settings toggle across all 12 locales (#900, thanks iptsh), and an opt-in `Run root shell in init mount namespace` (`nsenter -t 1 -m`) setting under Settings -> Advanced for rooted Android shells (#909, thanks iptsh).
- Harden GLKVM HID typing and desktop MCP input: enable `slow=1` and a 30 ms delay floor on `/api/hid/print`, add native kvmd keymap lookup (`GET /api/hid/keymaps`) with keyboard-online and CapsLock-off preflight, cache structured `/api/hid/inactivity` 404s per session, fix negative wheel-notch pacing, release held keys and modifiers in `finally` blocks during interrupted desktop chords, and preserve completed HID action results when follow-up observation fails.

## v6.0.1

- Stop failed file paste queue entries from retrying in an infinite loop by tracking attempted rows per pass, keeping progress counters aligned on retries, and reporting completed rows from the paste queue instead of attempt counts (#903, thanks tdakkota).
- Route queued SSH file copies, listings, uploads, downloads, and move cleanups through `TransportSelector` so profiles configured for SCP or automatic SFTP/SCP fallback use the configured transport instead of forcing raw SFTP (#904, thanks tdakkota).

## v6.0.0

- Serve Haven's MCP endpoint over any inbound-capable userspace tunnel (`WireGuard`, `Tailscale`, `NetBird`, `Yggdrasil` with bracketed IPv6 URLs, `OpenVPN`, and `Cisco AnyConnect` / `ocserv`), adding `ListenTCP` and `LocalAddress` to `tsbridge` (`tsnet`), per-connection deadlines (`SetDeadlineMs`) across the 6 Go tunnel bridges, and `tunnelEndpointUrl` / `httpsEndpointUrl` reporting in `get_app_info`. Fresh installs keep tunnel MCP exposure off until enabled in Settings.
- Harden inbound tunnel MCP exposure with 4 controls: a 64-connection ceiling (`503`) and separate request-read / response-write timeouts on `TunneledConnection`, a source IP/CIDR allowlist (`Allowed tunnel peer IPs / CIDRs`) checked before reading TLS or HTTP headers, a single-slot `PairingGate` (`429`) paired with a live `Allow new MCP pairings` lock (`401` when locked), and `Tunnel TLS` (`Auto` uses `http://` on end-to-end encrypted overlays and enforces `https://` via `McpLocalTlsManager` with dynamic tunnel-IP SANs on `OpenVPN` and `AnyConnect`; `Always HTTPS` enforces TLS on every tunnel).
- Add bidirectional desktop terminal peering with Mutiny (`v1.0.0`) over Haven userspace tunnels (`Tunnel.dial`, without Android `VpnService`) or SSH local forwards: Tink AEAD-encrypted peer storage (`PairedMutinyPeerRepository`), 65-second `initialize` tap-to-pair (`MutinyPeerClient`), automatic non-secret pairing offers when Haven and Mutiny share a `tmux` session (`SharedSessionBeacon`), peer enrollment and revocation in Settings, Terminal overflow actions (`Open in Mutiny`, `Present to Mutiny…`, and `Mutiny sessions…` with multiplexer attach and an interactive Remote Pane Viewer/Driver), 6 MCP tools (`pair_mutiny_peer`, `list_mutiny_peers`, `revoke_mutiny_peer`, `get_mutiny_session_tree`, `handoff_session_to_mutiny`, and `present_to_mutiny`), and strings in 12 locales.
- Harden MCP session binding, framing, and local TLS persistence: bind `Mcp-Session-Id` to origin and credential hash with lookup expiry and revocation eviction, reject `Transfer-Encoding` and duplicate security headers, fail closed on invalid IP allowlists and corrupt custom PKCS#12 bundles, enforce safe multiplexer session names across shell templates, and store `McpLocalTlsManager` keys and chains in a provider-independent AEAD format (`HAVEN-TLS-V2`) so Android BoringSSL reloads `[leaf, ca]` chains cleanly across restarts.
- Add SSH RSA-2048 migration and post-quantum visibility/policy controls: display exact RSA key bit lengths and RSA-2048/weak badges in `Keys`, `known_hosts` verification, `list_ssh_keys`, and `list_known_hosts`; add a guided non-destructive `Rotate to Ed25519…` flow that generates a replacement key and repoints saved connections and identities; expose live negotiated SSH algorithms (KEX, PQ-hybrid status, host key, cipher, MAC, and strict KEX) plus a read-only `Check server crypto` audit (`sshd -T` and `/etc/ssh/ssh_host_*_key.pub`) in Terminal `Session security…`, `list_sessions`, and the `audit_ssh_crypto` MCP tool; and add opt-in global and per-profile `Refuse RSA algorithms` (`HavenRefuseRsa`) and `Require post-quantum KEX` (`HavenRequirePqKex`) toggles across both JSch and sshlib.
- Fix an OpenVPN native `stop_session` use-after-free on connect timeout in `rclone-android/go/ovpnbridge/openvpn3`, tighten DNS private-IP SSRF checks in `host/linux-sandbox/haven-sandbox-helper`, fix semver RC-vs-final comparison in `UpdateChecker`, and preserve MFA `Remember password` state across multi-round keyboard-interactive prompts.

## v5.94.92

- Sync status and navigation bar icon contrast with the active theme (`Light`, `Dark`, and `System Default`) inside `HavenTheme`, track opaque terminal background luminance across color schemes in `HavenNavHost`, unwrap `ContextWrapper` chains when looking up the host `Window` in `TerminalScreen`, `RdpScreen`, and `VncScreen`, and enable edge-to-edge system bar contrast in `TaskerEditActivity` (#898, thanks iptsh).

## v5.94.91

- Bind `Ctrl+L` (`^L`) to `clear-screen` automatically in `Android Shell` (both unprivileged and `Start as root (su)`) and `Shizuku` sessions via an `mksh` `ENV` startup file that still sources `/system/etc/mkshrc` first and `$HOME/.mkshrc` last (#896, thanks iptsh).
- Add `Color prompt`, `Custom prompt (PS1)`, and `Shell executable` options to `Android Shell` profiles (and `localColorPrompt`, `localCustomPs1`, and `localShellCommand` on MCP `create_connection`, `update_connection`, and `list_connections`), formatting the colored `mksh` prompt with `\001\r` non-printing ANSI delimiters and non-zero exit-code display while letting custom shells such as `zsh` or `bash` load their native startup files cleanly (#897, thanks iptsh).

## v5.94.90

- Confine long-press terminal text selection to drawn tmux, zellij, and herdr multiplexer panes (`detectPane` in `termlib`), preserving pane column bounds beside wide CJK sidebar glyphs, mapping `Mode: Word` and `Mode: Line` within the pane, joining multiplexer-wrapped lines, and adding a `Select Whole Screen` / `Select This Pane Only` overflow toggle across all 12 locales (`GlassHaven/termlib#8`, thanks boyce-ywr).

## v5.94.89

- Add opt-in `Start as root (su)` and `Starting directory` options to `Local` connection profiles in `Android Shell` mode (and `localShellRoot` / `localWorkingDir` on MCP `create_connection` and `update_connection`), running `cd` inside `su -c` before `exec /system/bin/sh -l` while keeping unprivileged shells unchanged by default (#894, thanks iptsh).
- Add a dedicated `SSH keepalive` toggle and `Keepalive interval (seconds)` field to the SSH connection editor (and `serverAliveIntervalSeconds` on MCP connection tools), synced two-way with `ServerAliveInterval` in `SSH options` while preserving Haven's 15-second default (#895, thanks iptsh).

## v5.94.88

- Read `/proc/<pid>/cmdline` and `/proc/<pid>/environ` directly in-process in Kotlin inside `DesktopManager` instead of spawning `sh`, `tr`, `awk`, and `grep` child processes, inject `DesktopManager` lazily in `ForegroundSessionParticipantModule.prootDesktops`, and skip startup `Xvnc` orphan cleanup when no Local Linux distro rootfs is installed (#893, thanks iptsh).
- Support optional `postInstallScript` hooks on community Local Linux `GuestAppPack` recipes (`install_app_pack` and `list_app_packs`), running with `/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin` in `PATH` right after distro package installation, `configWrites`, and `sha256sum -c` asset verification (#891, thanks pixel4696).

## v5.94.87

- Add a `Remember password` checkbox to `KeyboardInteractiveDialog` and mid-handshake SSH `password` prompts so multi-factor SSH profiles (such as `SSH key` + `TOTP` + `Password`) can save or clear the host login password in `Saved password` without conflating it with encrypted SSH key passphrases (#892, thanks iptsh).
- Give OTP keywords precedence over generic password matching (including localized Linux-PAM password and one-time-password prompts), scope `Confirm OTP before sending` strictly to rounds containing an OTP prompt, preserve inline `Saved password` and multi-factor `TOTP` chains when a connection or group SSH Identity has no stored password, and prompt normally instead of auto-submitting an empty string when `Saved password` is blank (#892).

## v5.94.86

- Bind WireGuard and Cisco AnyConnect / `ocserv` underlay sockets and endpoint DNS lookups directly to a chosen physical Android network (`Underlay network`: `Wi-Fi`, `Cellular`, or `Ethernet` in the tunnel editor and `wireguardUnderlayNetwork` / `anyconnectUnderlayNetwork` on MCP `create_tunnel`) via `<android/multinetwork.h>` (`android_setsocknetwork` and `android_getaddrinfofornetwork`), so LAN-only Wi-Fi or Ethernet gateways remain reachable when mobile data or another interface holds the phone's default route (#876).

## v5.94.85

- Route Cisco AnyConnect and `ocserv` gateways through another saved tunnel's loopback SOCKS5 listener (`Route underlay through` in the tunnel editor and `anyconnectUnderlayTunnelId` on MCP `create_tunnel`) so internal gateways remain reachable when your phone is remote, covering aggregate XML auth, CSTP TLS `CONNECT`, session reconnects, and sign-out (#876).

## v5.94.84

- Route Yggdrasil `tcp://` and `tls://` peers through another saved tunnel's loopback SOCKS5 listener (`Route underlay through` in the tunnel editor and `yggdrasilUnderlayTunnelId` on MCP tunnel tools) so LAN-only mesh peers remain reachable when your phone is remote, with automatic one-hop carrier acquisition/refcounting and TLS SNI preservation (#876).

## v5.94.83

- Fix physical keyboard dead keys in the VNC viewer by sharing `PhysicalDeadKeyComposer` across terminal and VNC sessions so `COMBINING_ACCENT` and standalone dead accents compose accented characters instead of falling back to US QWERTY ASCII keys, while preserving `AltGr` when resolving printable characters (#759, #774).
- Encode non-Latin-1 BMP and supplementary Unicode code points with X11's `0x01000000 | codePoint` KeySym prefix in `VncScreen.charToKeySym` and `VncClient.typeText`.

## v5.94.82

- Fix physical keyboard dead keys (such as Spanish `´` + `a`) emitting separate characters in terminal tabs by composing `COMBINING_ACCENT` and spacing dead accents in the Activity key interceptor before dispatching to the terminal (#759, thanks gitmoncode).
- Refresh feature documentation for Tasker/Automate HMAC plug-in actions, the Saved Connections widget, RDP redirection, and the Linux host egress sandbox.

## v5.94.81

- Add `/etc/os-release` distro and minimum `VERSION_ID` gating plus per-distro `extraPackages` to community Guest App Pack and Guest Service Preset recipes, filter incompatible recipes in `Desktop -> Manage` and MCP catalog listings, and document the `schemaVersion: 1` JSON recipe format (#891, thanks pixel4696).

## v5.94.80

- Add a resizable Saved Connections home-screen widget with protocol badges, optional per-widget connection group filtering, saved-order or recent-first sorting, automatic updates when saved connections change, and one-tap connect across cold start and biometric lock (#852, thanks LeoMerlino).

## v5.94.79

- Import community Guest App Pack and Guest Service Preset recipes from HTTPS manifest URLs (with optional SHA-256 manifest pinning) or local `.json` files under `Desktop -> Manage`, previewing the generated guest shell commands and supervised daemon commands before adding, with MCP `import_guest_recipes`, `export_guest_recipes`, `list_service_presets`, and `install_service_preset` support (#891, thanks pixel4696).

## v5.94.78

- Download and install Haven updates directly from the Settings -> About release-notes dialog on GitHub Release installs: automatically matches your CPU ABI and build flavour (full, storage, or terminal), verifies the APK against `SHA256SUMS` and Haven's release signing key, and installs via Shizuku or Android's system package installer (#874, thanks n1x0l4s).

## v5.94.77

- Show release notes inline in Settings -> About when a newer GitHub release is available, add a quiet badge dot on Settings and About instead of extra notifications, link F-Droid installs directly to Haven's F-Droid page, and document Haven's rolling-release cadence (#874, thanks n1x0l4s).

## v5.94.76

- Verify SSH host keys during key exchange before sending user authentication credentials on both the JSch and sshlib engines, and fail closed on unknown host keys during background auto-reconnect and auto-deploy (#813).
- Add `SECURITY.md` pointing vulnerability disclosures to private GitHub Security Advisories.

## v5.94.75

- Enforce Android private-keyboard mode across PasswordField, credential/PIN/token/key inputs, and remote-desktop and terminal compose bars so secrets are not fed into keyboard learning dictionaries.
- Add per-connection RDP microphone input redirection (#890, thanks CXwudi).
- Surface backgrounded agent egress consent on an urgent channel with direct Allow once, Allow session, and Deny actions (#889).

Revealing a password now switches the input type to `PasswordVisible` with autocorrect disabled while preserving `IME_FLAG_NO_PERSONALIZED_LEARNING` on `EditorInfo.imeOptions`. The repository also now includes the Linux host network-jail bundle (`host/linux-sandbox/`) for pairing desktop agent sandboxes with Haven's signed egress-consent gate.

## v5.94.74

- Add per-connection RDP sound and device redirection: choose remote audio routing (Play on this device, Play on remote PC, or Never), two-way text clipboard sync, single-folder sharing via Android's folder picker, location forwarding, and camera redirection (#890, thanks CXwudi).
- Emit the dropped-tab error message before marking an SSH session reconnected when a server enforces MaxSessions (#888).

## v5.94.73

- Fix SSH tabs dropping when a server lowers its MaxSessions limit while you have many tabs open: reconnecting now dials an overflow connection for the extra tabs instead of losing them silently, and any tab that still cannot reopen is named in an error message (#888).
- Fix the agent consent sheet appearing blank until you tap it: the sheet now draws as soon as the request arrives.

## v5.94.72

- Fix UML guest desktops failing to boot on some Android versions ("SIGSYS: blocked syscall 436 / start_userspace failed"): the guest kernel now handles the close_range syscall that those Android seccomp policies block, so the guest boots instead of dying at startup (#877).
- Add a controlled internet-egress consent tool for sandboxed agents: a root egress proxy can ask you to approve an arbitrary-host request on the phone (Allow once / Allow session / Deny), and the decision is cryptographically signed so a sandboxed agent cannot forge an approval.

## v5.94.71

- Fix hybrid post-quantum SSH keys (ssh-mldsa44-ed25519) importing but then falling back to password: the sshlib engine only offers these key types when the device's crypto providers can perform the composite signature, which most Android builds cannot. Haven now registers its bundled BouncyCastle when the platform lacks the service, so the key is actually offered to the server (#859).

## v5.94.70

- Yggdrasil mesh dial timeouts now explain the likely cause: the local node needs at least one working peer link, and LAN-only peer addresses are unreachable from a remote network. The error points at the fix (join that LAN, or add a public peer both ends can reach) instead of a bare timeout (#876).

## v5.94.69

- When a self-hosted NetBird management server cannot be reached, Haven now explains the likely cause instead of showing a bare timeout: a LAN-only management address is unreachable from a remote network, so the phone needs to be on that LAN or on a VPN that routes to it. Timeouts against the hosted NetBird service point at the phone's connectivity instead (#876).

## v5.94.68

- GLKVM remote-desktop agent tools are now mouse-jiggler aware: capture_desktop_tab and inspect_desktop_tab report the jiggler's state, whether the pointer position is last-sent (the jiggler can drift it), and seconds since the last HID input on upstream PiKVM. The OCR cache only dismisses tiny screen changes as jiggler wobble while the jiggler is actually running, so real small changes are no longer dropped when it is off, for example after a KVM reboot.

## v5.94.67

- Fix the false "Connection timed out" on slow cloud-storage first-connects: storage connections get a five-minute watchdog instead of the generic 20 seconds, and Cancel now stops a pending storage connect even when it is a token refresh rather than a browser sign-in (#839, thanks ghanan).

## v5.94.66

- Add a shortcut toolbar setting (Settings → Terminal): Always show, Always hide, or Auto, which hides the Ctrl/Alt/arrow rows while a physical keyboard is attached and usable. When the rows are hidden, a small handle at the bottom of the terminal brings them back for the session, and they return automatically while text is selected so copy/paste stays reachable (#870, thanks Ign1x).

## v5.94.65

- Make cloud storage first-connect more reliable: Haven now raises rclone's connect timeout and retry counts, so the initial Google Drive (and other OAuth remote) connection recovers from a brief network blip on its own instead of showing a timeout that a reconnect then clears (#839, thanks ghanan).

## v5.94.64

- Add NetBird SSH sign-in (JWT): for NetBird SSH servers that require authentication, a per-connection option signs in with your NetBird identity in a browser and uses the resulting token as the SSH password (#875, thanks Slayerx96).

## v5.94.63

- Add a "CJK compose mode by default" keyboard setting: new terminal sessions start in compose (中) mode so Chinese/Japanese/Korean input works without toggling 中 each session. The toolbar 中 key still overrides per session (#872, thanks Ign1x).
- Release builds now ship the arm64 assets immediately and fill the rarer armv7/x64 assets nightly for the latest release.

## v5.94.62

- Add a storage build: the terminal app plus rclone cloud storage (Filen, Mega, Google Drive and the other rclone remotes), without the desktop and media parts — a smaller option for remote-storage use (#848, thanks ghanan). Take the `-storage` APK from the release assets; the lean `-terminal` APK now correctly documents that it has SFTP files but not rclone cloud storage.

## v5.94.61

- Fix Left/Right arrow keys navigating the tab strip instead of moving the terminal cursor after switching sessions on Samsung keyboards: the keyboard rebind now forces focus onto the terminal editor on slow IMEs (#869, thanks Ign1x).

## v5.94.60

- Clarify the Secure keyboard mode description: it now notes that Chinese/Japanese/Korean composition is disabled in Secure mode, and points to the toolbar 中 (compose) toggle or Standard mode for CJK input (#872, thanks Ign1x).

## v5.94.59

- Fix Backspace, arrows and Enter being ignored or toggling fullscreen after switching between terminal tabs. The keyboard is now rebound to the newly-active session's editor once it is ready, rather than giving up before it attaches (#869, thanks Ign1x).

## v5.94.58

- Add Yggdrasil as a tunnel type: a decentralized, end-to-end-encrypted IPv6 mesh with no coordination server. Add peers manually in the tunnel editor, or use `create_tunnel` with type `YGGDRASIL`; SSH, SFTP and other backends then route over the mesh by its IPv6 address. Like the other tunnels it runs as an in-process proxy and does not take the system VPN slot.
- NetBird tunnels that use Rosenpass post-quantum key exchange now complete the handshake when the phone initiates it, as well as when the peer does (#662, thanks Slayerx96).
- Connect to servers that only offer the legacy SHA-1 `ssh-rsa` host key. When host key negotiation fails, the connection is retried once with `ssh-rsa` appended to the proposal, so modern algorithms stay first and unaffected servers never see the retry. A "Retry with legacy ssh-rsa host key" switch in the connection's Terminal options (on by default) turns this off, and a warning names the weakened handshake when it is used (#865, thanks zy8270).
- Preview Markdown files in a built-in viewer from the file browser (#850, thanks boyce-ywr).
- Fix a crash when starting a Tailscale tunnel on devices whose default log-state directories are unwritable: the tunnel now sets a writable log directory before starting (#866, thanks ikizu-aep).
- Answer OSC 10/11 foreground and background color queries so terminal programs can detect the active light or dark scheme (#867, thanks chmouel).
- Move the terminal fullscreen toggle into the tab strip so it no longer overlaps TUI corners (#868, thanks boyce-ywr).
- Fix an external keyboard's arrows, Backspace and Enter being ignored or toggling fullscreen in SSH sessions: the terminal editor is re-armed to take focus before the keyboard is raised (#869, #871, thanks boyce-ywr).

## v5.94.57

- Add a global default address family that new SSH connections inherit (Settings → Default address family), including IPv6-preferred / IPv4-preferred modes that fall back to the other family when the preferred one is unreachable. Existing connections keep their own setting (#855, thanks Az-1-2).

## v5.94.56

- Give guest notifications (posted by Linux guest programs via haven-notify) a Haven-branded terminal-prompt small icon instead of the generic system info icon (#851, thanks DragonXen).

## v5.94.55

- Add IPv6-preferred and IPv4-preferred address-family modes for SSH connections: try the preferred family first and fall back to the other if it is unreachable, rather than the hard only-modes that fail outright (#855, thanks Az-1-2).

## v5.94.54

- Show the connection a terminal tab belongs to under its session name, so a strip of tmux tabs no longer reads "default default default" with nothing saying which machine each one is (#862, thanks boyce-ywr).
- Import post-quantum SSH keys such as ssh-mldsa44-ed25519 that the default engine's key parser rejects; use them with the sshlib engine (#859, thanks Slayerx96).

## v5.94.53

- Add a Rosenpass (post-quantum key exchange) toggle for NetBird tunnels, for networks whose peers require it. It is in the NetBird tunnel editor, and on the agent surface as `netbirdRosenpass` in `create_tunnel` (#662, thanks Slayerx96).

## v5.94.52

- Fix USB/IP device forwarding stalling when the host keeps an interrupt endpoint polled (for example a forwarded SDR's RNDIS network function): idle IN polls now yield the shared connection lock and complete zero-length reads, so control and data transfers no longer time out (#854).

## v5.94.51

- Let Linux guest programs post Android notifications through a new `haven-notify` helper, so scripts and long-running jobs in the proot guest can alert you on the phone. Off by default; enable it under Settings, or attach it on demand from the agent MCP surface (#851, thanks DragonXen).

## v5.94.50

- Surface the guest storage-share toggle in the local shell's connection editor, so you can stop the guest reaching your shared storage without opening the desktop settings (#849).

## v5.94.49

- Refresh the system file picker's list of storage roots when sessions connect or disconnect, so newly connected remote storage appears without reopening the picker (#698).

## v5.94.48

- Omit non-shaping format controls such as U+FFF9 from terminal rendering so they no longer draw a missing-glyph box over the next cell.

## v5.94.47

- Add unprivileged ICMP and ICMPv6 Echo Request port knocking (`<size>/icmp`, `<size>x<count>:icmp`, `icmp+h`, and `icmp+ip`) across SSH, RDP, VNC, SPICE, GLKVM, SMB, and MCP tools (#846, thanks @NeshikRUS).
- Build `chroot-ng` 1.6.0 (`libchrootng.so`) from source on `arm64-v8a` with OPlus UID-probe, ART signal-mask, and `sudo` stat-remap patches as an opt-in seccomp `SIGSYS` container engine under `Desktop -> Manage -> Options & mounts` and MCP `proot_engine` (#573).

## v5.94.46

- Hold `/api/ws?stream=1` open with periodic `ping` frames during GLKVM and PiKVM sessions so `kvmd` wakes idle `ustreamer` instances without needing a browser tab open, retry cold-start `502`/`503`/`504` snapshot responses, and send `POST /api/streamer/set_params?gl_webrtc=0` once when GL.iNet `gl_webrtc=1` adaptive mode stalls `/streamer/snapshot` (#845, thanks @skug67).

## v5.94.45

- Add QEMU 11.1.3 and Virgl/Venus GPU acceleration (`gpuMode = std | virgl | venus` via Android's native `libvirgl_render_server.so` socket), a PRoot `EGL_PLATFORM_SURFACELESS_MESA` + `EGL_PBUFFER_BIT` patch for `-display egl-headless`, OVMF UEFI `pflash` firmware, and `swtpm` TPM 2.0 support across System VM import/boot, `Desktop -> Manage -> System VM`, and MCP tools (`upgrade_system_vm_qemu`, `import_system_vm_image`, `start_system_vm`) (#829, thanks @pixel4696).
- Add a 100 ms initial hold delay before latched `Swipe` selection activates, widen vertical command-line history swipe steps to `48 dp`, and widen horizontal character-cursor swipe steps to `18 dp` (#736, thanks @excurso).

## v5.94.44

- Execute tools from external streamable-HTTP MCP (`2025-06-18`) servers during OpenAI, Ollama, Anthropic, and Gemini chat completions, with encrypted `Bearer` token storage, portable decrypted backup export and re-encrypted import, an `/mcp` slash command, and a bounded 8-round tool execution loop (#807, thanks @n1x0l4s).
- Rename the `LOCAL` transport dropdown label from `Local Shell (PRoot)` to `Local Shell` and preserve Android's inherited `PATH` alongside `/system/xbin`, `/sbin`, `/su/bin`, and `/debug_ramdisk` in `Android` shell mode (#842, thanks @zol-c).
- Sync `wayland-android/virglrenderer` with 32 upstream `virgl/virglrenderer` commits covering guest integer-overflow bounds checks, Venus `vkr` SHM-fd resource allocation, and GLES `glReadPixels` cursor readback (#829, thanks @pixel4696).

## v5.94.43

- Add a `Guest Services` card under `Desktop` with Start, Stop, and Remove controls plus a one-tap MariaDB `127.0.0.1:3306` preset across Alpine, Debian/Ubuntu, Arch, and Void (`--no-defaults --user=root --innodb-use-native-aio=0` and `/root/.my.cnf`) (#734, thanks @sugerpersion).
- Add on-device ADB wireless pairing (`Ed25519` SPAKE2 and TLS 1.3 `PeerInfo` exchange) to `await_adb_pairing_code` and a non-root mTLS loopback bridge fallback in `expose_adb` (#575).

## v5.94.42

- Add a width-gated two-pane horizontal terminal split (`>= 600 dp`) via the tab context menu (`Split with...`) and tab-strip unsplit control, with independent PTY geometries, a draggable `0.2`..`0.8` divider (double-tap to reset to `50/50`), tap-to-focus IME routing, per-pane color schemes, and auto-collapse below `600 dp` or when either split tab closes (#141).

## v5.94.41

- Re-wrap soft-wrapped scrollback lines on terminal resize, split top-straddling wrapped chains cleanly across scrollback and the visible grid instead of dropping continuation rows, coalesce restored scrollback tails when widening, and wrap double-width CJK and emoji glyphs before `cols - 1` (#520, thanks @frebib).
- Support `armeabi-v7a` and `-PtargetAbi` filtering in `buildSpiceNative` for source-built SPICE native packaging (#493).

## v5.94.40

- Add per-distro default login user settings under `Desktop -> Manage`, provisioning the configured guest user and `sudoers` entry on terminal or desktop launch while preserving global user defaults (#567, thanks @sugerpersion).
- Support stock PiKVM (`kvmd`) devices on `GLKVM / PiKVM` profiles alongside GL.iNet Comet, adding `auth_token` session cookies, `/api/auth/check` unauthenticated setups, `/api/streamer` resolution state, and `/api/streamer/snapshot` fallback.
- Step single-touch latched `Swipe` drags continuously by one terminal row height (`charHeight`) on both vertical and horizontal axes without scroll-on-hold, and gate scroll-on-hold behind a double-touch gesture (#736, thanks @excurso).

## v5.94.39

- Migrate `archlinux-x86_64` PRoot guests off the broken `mirror.rackspace.com` default (`HTTP 403`) onto `geo.mirror.pkgbuild.com` with `fastly.mirror.pkgbuild.com` fallback, apply mirror configuration across foreign-arch distros and interactive/non-interactive PRoot sessions, and fail fast if keyring sync fails before system upgrades (#840, thanks @NAZY-OS).
- Bump `tailscale.com` to `v1.104.7` and `golang.org/x/crypto` to `v0.59.0` in the embedded Go bridge.

## v5.94.38

- Map PC Set-1 extended scancodes `0xE05B`..`0xE05D` (`MetaLeft`, `MetaRight`, `ContextMenu`) and lock scancodes `0x45`..`0x46` (`NumLock`, `ScrollLock`) in GLKVM sessions so the toolbar `Win` toggle and hardware Super/Windows keys forward chords such as `Win+L` to `kvmd`.
- Upgrade IronRDP crates to crates.io `0.12`/`0.13` (retiring the git patch pin while keeping VRDP frame repair and server redirection) and bump `rclone` to `v1.76.0`.

## v5.94.37

- Route PRoot DNS queries (including explicit `dig @server` and `+tcp` requests) over TCP through active SOCKS5 and HTTP CONNECT tunnels under `--net-policy=lockdown`, and filter unreachable LAN DHCP resolvers when proxied (#838, thanks @DragonXen).
- Delete orphaned `rclone.conf` sections when removing rclone connections, allow overwriting or repairing remotes in **Import rclone.conf**, and add a two-step **Reset rclone storage** action (#839, thanks @ghanan).

## v5.94.36

- Add a **Shizuku** local shell mode on `LOCAL` profiles (`shizuku://` quick-connect and MCP `open_local_shell`), spawning PTY sessions in Shizuku (`uid 2000` over ADB or `uid 0` over root) via `Shizuku.UserService` (#837, thanks @DragonXen).
- Bind `/usr/local/bin/shizuku` and `/usr/local/bin/rish` inside PRoot sessions over a peer-UID-verified socket so guest tools can run Android shell commands through Shizuku (#837).

## v5.94.35

- Enforce fail-closed socket filtering in PRoot when a per-distro proxy is active and redirect custom `ip:port` DNS resolvers (such as `127.0.0.1:5400`) at the syscall boundary so direct UDP/TCP DNS queries cannot bypass the proxy (#838, thanks @DragonXen).
- Update `connectbot/sshlib` to 0.6.9 for SSH channel-request replies and fold `termux/proot` v5.1.107.102 into the bundled PRoot fork.

## v5.94.34

- Coalesce SPICE primary-surface display updates at 60 Hz, ignore off-screen surface pixmaps, reuse one framebuffer Bitmap per resolution, and isolate frameSeq reads from the windowed toolbar (#607, thanks @empanadablues).
- Guard libvterm against excess CSI parameters and subparameters, clamp oversized CSI and OSC numbers before overflow, ignore REP before any graphic character, and reset scroll regions invalidated by terminal resize.

## v5.94.33

- Span retained scrollback rows on terminal Select All on the primary buffer while keeping alternate-screen Select All scoped to the visible grid (#805, thanks @del26).
- Add an optional local HTTPS loopback MCP listener (`https://127.0.0.1:8750/mcp`) under `Settings -> AI agent (MCP)` with persistent ECDSA P-256 root CA `.crt` export and custom PKCS#12 `.p12` server bundle import (#735, thanks @wzy603).

## v5.94.32

- Serialize local and UML guest PTY session attachment with MCP `open_local_shell`, replay buffered scrollback atomically when attaching the agent tee, drain queued main-looper `writeInput` updates before `open_local_shell` returns, and retain backing `AgentHandles` behind UI-opened tabs across Activity teardown (#555).
- Seed remote-desktop touchpad `virtualCursor` from late server `CURSOR_INIT` coordinates before user movement, preserve sub-pixel touchpad cursor state across configuration/fullscreen saveable restore, deduplicate SPICE cursor shape bitmaps across pointer moves, and log SPICE surface-size transitions and click events under verbose logging (#607, #608, thanks @empanadablues).

## v5.94.31

- Fix SPICE key-release scancodes (PS/2 Set-1 `0x80` break bit) and `0xE0` extended-key byte order, add a per-profile **Keyboard layout** picker on RDP and SPICE profiles, and add XKB-verified base scancode remap tables for Spanish (Spain and Latin America), Italian, Swiss German/French, Belgian French, Portuguese (Portugal and Brazil), and Swedish/Finnish (#606, thanks @empanadablues).
- Add configurable desktop touch click bindings under `Settings -> Terminal -> Gestures` (**Desktop long-press gesture**, **Desktop two-finger tap**, and **Desktop three-finger tap**, each selectable between `Right-click`, `Middle-click`, `Left-click`, and `Off`) across VNC, RDP, SPICE, GLKVM, and local app windows (#836, thanks @thegoodpackage).

## v5.94.30

- Show live download, archive extraction, and rootfs configuration progress during PRoot Linux setup and keep `SessionService` running in the foreground while PRoot setup, local desktops, and System VMs are active in the background (#831, #832, thanks @NAZY-OS).
- Add per-distro PRoot network routing (`Follow active tunnel`, `Direct`, `Haven tunnel`, `Custom SOCKS5`, and `Custom HTTP`) with `NO_PROXY`, loopback tunnel SOCKS5 listeners, and optional `proxychains4` wrapping (#835, thanks @DragonXen).
- Bundle the 19 Markdown user guide pages into app assets and add a searchable offline **User guide** reader under `Settings -> About` (#833, thanks @NAZY-OS).

## v5.94.29

- Fix soft-keyboard number row (`0`–`9`), shifted capitals, and symbols in RDP, SPICE, GLKVM, and VNC sessions without leaving `Shift` stuck on the remote host or duplicating AOSP `commitText` key echoes (#606, thanks @thegoodpackage).
- Add GLKVM HDMI EDID signal recovery and 2 px pillarbox crop hysteresis, return an explicit error when `send_desktop_clipboard` targets GLKVM or SPICE, raise `capture_desktop_tab` default `maxWidth` to 1920 with `scaleX`/`scaleY` metadata, and support `keys` chords in `type_desktop_text`.

## v5.94.28

- Register `UpdateNotifier`'s `ProcessLifecycleOwner` observer on the main thread so cold launch after `v5.94.27` no longer crashes during `HavenApp` background startup (#830, thanks @3in1sl).
- Honour latched `Swipe` arrow mode (`swipeArrowsMode`), including horizontal swipes and `Shift`+swipe, when a terminal app enables mouse tracking (`htop`, `lnav`, `vim` with `mouse=a`, `tmux`) (#736, thanks @excurso).
- Prompt for a GLKVM password (with **Remember password**) instead of sending an empty `passwd` that `kvmd` rejects with `HTTP 400 ValidatorError`, trim pasted `\r`/`\n` characters, mask GLKVM and SPICE password inputs, show `GLKVM`/`SPICE` status headers instead of `RDP`, and route GLKVM tunnel sessions over a local loopback TCP relay without idle-socket deadlocks or host DNS leaks.

## v5.94.27

- Trigger a remote right-click on stationary touch long-press in RDP, SPICE, and GLKVM **Direct** and **Touchpad** modes, matching VNC (#828, thanks @pixel4696).
- Encrypt `spicePassword` at rest via a single 13-field `ConnectionProfile.CREDENTIAL_FIELDS` descriptor table, preserve runtime `ephemeral` flags across `.copy(...)`, and extend encrypted backups across workspaces, sync profiles, age identities, step-ca configs, pinned TLS certificates, mail rules, `Set<String>` preferences, and 11 previously omitted `ConnectionProfile` columns.
- Route SPICE and GLKVM sessions fail-closed through configured tunnels, clean up remote-desktop sockets and tunnel leases on a non-cancelled scope in `DesktopViewModel.onCleared()`, honour `useAndroidShell` / `prootDistroId` and non-SSH protocols during group launch, register serial/desktop/VM sessions as foreground-service participants, and harden MCP loopback `Origin`/`Host` validation, `present_web` WebView settings, Tasker action HMAC tokens, and headless SSH key selection.
- Defer startup graph construction in `HavenApp` via `dagger.Lazy`, move orphan Xvnc and PRoot rootfs startup scans off the main thread, extract `:core:session` and Hilt `@IntoSet ToolProvider` multibindings (`McpServer` constructor `64 -> 9` parameters), and share a single `RemoteDesktopViewport` in `:core:ui` across VNC, RDP, SPICE, and GLKVM.

## v5.94.26

- Wire Sway and nested-Wayland launchers to the configured PRoot guest user, skip `fakeroot` on Mozilla browser app windows, seed `/etc/machine-id`, and disable Mozilla seccomp child sandboxes inside PRoot so Firefox starts under `qemu-user` emulation (#827, thanks @NAZY-OS).
- Build RDP, PRNS, and rclone native libraries for the requested `-PtargetAbi` instead of compiling unused ABIs (#826).

## v5.94.25

- Resolve the active Android user's emulated storage directory (`/storage/emulated/<user>`) dynamically for PRoot `/sdcard` bind mounts and SFTP local `Download/` saves so secondary Android users and work profiles (such as user 11) do not fail with `Permission denied` on `/storage/emulated/0` (#825, thanks @DragonXen).
- Update `sshlib` to 0.6.7, `androidx.biometric` to 1.4.0-beta01, `tailscale` to 1.104.5, `golang.org/x/sys` to 0.50.0, and `smallvec` to 1.16.5 (#819, #820, #821, #822, #823, #824).

## v5.94.24

- Fix Arch Linux `proot` GnuPG keyring locking (`archlinux-keyring` upgrades), extend emulated `qemu-user` desktop startup timeouts, and show a live package download/install progress bar during DE setup (#814, thanks @NAZY-OS).
- Recursively delete non-empty folders over SFTP and SMB without traversing symlink targets (#815, thanks @zol-c).
- Pass file MIME types on download and trigger `MediaScannerConnection` after local saves so new media appears in gallery apps (#816, thanks @zol-c).

## v5.94.23

- Add an opt-in **Root (/)** tab in **Files** (**Settings -> Advanced**), lazily starting an `app_process` worker via `su -mm` only when opened while keeping MCP tools and `DocumentsProvider` isolated (#799, thanks @zol-c).
- Isolate concurrent Firefox/LibreWolf app-window profiles (`-no-remote`), clear stale Mozilla profile locks before launch, and send `SIGTERM` before `SIGKILL` on stop (#812, thanks @NAZY-OS).

## v5.94.22

- Add `rmux` as a global and per-connection session manager option across SSH, Mosh, Eternal Terminal, and local PRoot shells, with `~/.local/bin` and `~/.cargo/bin` on `PATH` (#810, thanks @NAZY-OS).
- Refresh `archlinux-keyring` and update `glibc` and `gcc-libs` (`--needed`) in `Pacman.updateCmd()` and Arch upgrade hooks to avoid `libgcc`/`libstdc++` file conflicts and stale PGP keys on Arch rootfses (#808, #809, thanks @NAZY-OS).

## v5.94.21

- Add a searchable AI model picker with custom model entry and quick routing suffix chips (`:free`, `:online`, `:nitro`, `:floor`, `:extended`, `:batch`), inline composer slash commands (`/new`, `/clear`, `/model`, `/save`, `/history`), a saved-conversation history sheet, and encrypted backup/restore support for saved AI chats (#807, thanks @n1x0l4s).

## v5.94.20

- Support full `https://` endpoint URLs that include `/v1` (such as `https://openrouter.ai/api/v1`) and deduplicate pre-applied path prefixes in AI endpoint connections, use `https://` for bare hosts on port 443, and omit `:0` from the connection list and edit dialog when no port is set (#806, thanks @n1x0l4s).
- Preserve scrollback lines in `smartCopy` when a terminal selection spans negative scrollback row indices while the viewport is at the bottom (#805, thanks @del26).

## v5.94.19

- Add Apple Remote Desktop authentication (RFB security type 30) for macOS Screen Sharing when a VNC profile has a username (#801, thanks @boyce-ywr).
- Add a compose-then-send text bar to the VNC viewer toolbar and fullscreen overlay (#804, thanks @boyce-ywr).
- Add **Copy as one line** to the terminal selection toolbar (#803, thanks @boyce-ywr).
- Rebind the IME over a fresh `InputConnection` when returning to the terminal or raising the keyboard (#802, thanks @boyce-ywr).

## v5.94.18

- Show direct item counts (`1 item` / `N items`, respecting the `Show hidden files` toggle) on folder rows in the Files tab instead of the redundant `Directory` subtitle, loading local counts during listing and remote SFTP counts in a single batched SSH command (#800, thanks @zol-c).

## v5.94.17

- Run same-session SFTP file and folder moves (`rename` with `mv -f` fallback across mountpoints) and copies (`cp -Rfp` over SSH `exec`, falling back to stream transfer on SFTP-only hosts) directly on the remote server instead of downloading to local cache and re-uploading (#798, thanks @zol-c).

## v5.94.16

- Support selecting multiple files in **Attach → Send a file** (`OpenMultipleDocuments`), uploading the batch into one chosen SFTP/rclone destination folder and pasting their space-separated shell-quoted paths at the terminal cursor (#797, thanks @boyce-ywr).
- Repair stranded Compose interop focus (`repairBrokenFocusChain`) before host-side soft-keyboard shows (toolbar keyboard key, toolbar swipe-up, terminal double-tap, and tab auto-show) so soft-keyboard input continues reaching `tmux` mouse-mode sessions (#796, thanks @boyce-ywr).
- Append Homebrew binary directories (`/opt/homebrew/bin` and `/usr/local/bin`) to `PATH` on non-login SSH `exec` channel commands (`list`, `kill`, `rename`) in `SessionManager` so Homebrew-installed `tmux`, `zellij`, `screen`, `byobu`, `herdr`, and `psmux` are detected on macOS hosts (#795, thanks @boyce-ywr).

## v5.94.15

- Expand terminal selection Copy and Paste pills horizontally (`minWidth = 48.dp`, `12.dp` padding) and clamp the pill row by its measured width so localized labels such as Russian `"Копировать"` fit on one line (#794, thanks @del26).
- Compose physical keyboard spacing dead-key accents (`´`, `¨`, `ˆ`, `˜`, `ˇ`, `˘`, `˙`, `˚`, `¸`, `˛`, `˝`) via Unicode NFC when `COMBINING_ACCENT` is omitted, and preserve pending dead keys across `Shift` presses (#759, thanks @gitmoncode).

## v5.94.14

- Add host-side PRoot rootfs tar export (**Export rootfs…** and `export_distro`) and preserve file modes, PAX xattrs/timestamps, ownership, and hard links across import/export (#793, #505, thanks @pixel4696 and @linux-colonel).
- Support hardware mice and `SOURCE_MOUSE` trackpads in RDP, SPICE, GLKVM, and VNC viewers: hover motion, left/middle/right click and drag, scroll wheel, and buttonless trackpad motion (#660, #622, thanks @t184256).

## v5.94.13

- Add standalone tunnel controls (`Connect` / `Disconnect` and `Port Forwards`) in **Settings → Tunnels** with automatic localhost SOCKS5 proxy listeners (`127.0.0.1:<port>`, reachable at `10.0.2.2:<port>` in QEMU SLIRP VMs), `with-tunnel` / `Auto-proxy local Linux through tunnel` for PRoot shells and desktops, and direct TCP/UDP tunnel port forwarding without requiring an SSH, RDP, or Mosh session (#792, thanks @pixel4696).
- Add **Ubuntu 26.04 LTS (Resolute)** to the local Linux PRoot distribution catalog (`ubuntu-26.04`) and MCP `install_distro` tool (#162, thanks @pixel4696).
- Fix tap-to-position-cursor in boxed REPL prompts (such as `agy`) and `tmux` mouse-reporting sessions so tapping inside single-line or wrapped multi-line prompt boxes moves the cursor to the tapped cell instead of being swallowed by mouse mode or initial preference load.
- Place the **Import System VM** sheet `Cancel` and `Import` actions in the header row on compact-height screens (such as landscape phones) so the action buttons remain visible without scrolling (#558).

## v5.94.12

- Fix terminal URL detection (`UrlBlobDetector` and `TerminalScreenState`) so a URL followed by an explicit newline and a short unindented line starting with a slash path at column 0 (such as `https://example.com\n/1`) does not absorb the next line into the link (#791, thanks @UlyssesZh).

## v5.94.11

- Add Linux `usbfs` (`/dev/bus/usb/001/001`) emulation to `libhaven_usb.so` (raw USB descriptors, synchronous `USBDEVFS_CONTROL`/`USBDEVFS_BULK`, and asynchronous `USBDEVFS_SUBMITURB`/`USBDEVFS_REAPURBNDELAY` over dedicated IN/OUT proxy worker threads and `eventfd`) so unmodified `libusb-1.0` and native `usbfs` tools such as `adb`, `scrcpy`, and `fastboot` can access USB-OTG attached devices inside the local PRoot guest and desktop (`LD_PRELOAD=/usr/local/lib/haven/libhaven_usb.so`, #610, thanks @pixel4696).

## v5.94.10

- Keep external HDMI / USB-C DisplayPort / wireless `Presentation` projection running when exiting fullscreen mode and switching to other tabs (`Terminal`, `Connections`, `SFTP`, `Settings`, `Desktop → Manage`, or another desktop tab) so the external display continues streaming the pinned VNC/RDP desktop while using the phone for other tasks (#790).

## v5.94.9

- Forward attached OpenSSH certificates (`certificateBytes`, including Step CA-minted certificates) on software SSH keys when SSH agent forwarding is enabled, matching the FIDO2 and security-chip agent-forwarding paths.

## v5.94.8

- Fix `dosbox-staging` startup in UML guest app windows by configuring `output=texture` with `texture_renderer=software`, installing `mesa-dri-gallium` and `wayland-libs-egl` in the Alpine `dosbox` Guest App Pack, and exporting `HOME=/root`, `SDL_AUDIODRIVER=dummy`, and `ALSOFT_DRIVERS=null` in UML kiosk launch scripts.

## v5.94.7

- Add curated classic computer emulator Guest App Packs (**DOSBox** for x86 MS-DOS, **FS-UAE** for Commodore Amiga 500/1200 with built-in AROS Kickstart replacement, and **VICE (`x64sc`)** for Commodore 64) pre-configured with PulseAudio output and software rendering, and surface `GuestAppCatalog` packs as one-tap installs in **Desktop → Manage → App windows**.

## v5.94.6

- Move **Import rclone config…** into **New connection → Cloud Storage (rclone)** and remove the top-bar `⋮` overflow menu and global-looking Tunnels icon from the Connections screen, since tunnels are configured per-connection under **Route through** (#251, thanks @pixel4696).

## v5.94.5

- Add external display (`android.app.Presentation`) projection for VNC (local and remote) and RDP sessions: when an HDMI, USB-C DisplayPort, or wireless presentation display is connected, the remote desktop and cursor render on the external monitor while the phone canvas blanks to black (`#000000`) to save battery and continues acting as the trackpad and keyboard input surface, with a toolbar toggle (`Tv` icon) to switch between the external monitor and the phone screen (#790, thanks @pixel4696).

## v5.94.4

- Fix a `SecurityException` crash when launching **Attach → Take a photo** or camera QR/OCR scanning before `android.permission.CAMERA` has been granted at runtime.

## v5.94.3

- Fix a `BiometricPrompt` crash when authorizing `sudo` password autofill or hardware-backed SSH keys on devices with Class 3 biometrics enrolled.
- Surface `SSH_MSG_USERAUTH_BANNER` messages in the authentication dialog with clickable `http://` and `https://` links, a 5-minute timeout extension for URL banners, and verbose connection log capture (#781, thanks @zifken).
- Bind synthetic `/proc` files (`/proc/loadavg`, `/proc/stat`, `/proc/uptime`, `/proc/version`, `/proc/vmstat`, `/proc/sys/kernel/cap_last_cap`, `/proc/sys/fs/inotify/max_user_watches`) and export `ELECTRON_DISABLE_SANDBOX=1` across interactive shell, run-command, guest service, and desktop PRoot launches (#780, thanks @Infinite1290).
- Map right-side modifiers (`Ctrl_R`, `Alt_R`, `Shift_R`, `Super_R`) and lock keys (`Caps_Lock`, `Num_Lock`, `Scroll_Lock`) to their distinct X11 KeySyms in VNC sessions (#774, thanks @heredos).
- Encode IPv4 and IPv6 literal addresses with `ATYP 0x01` and `0x04` in SOCKS5 `CONNECT` requests instead of domain-name `ATYP 0x03`, and report a clear error when the proxy closes the socket at greeting (#777, thanks @FaintShadow).
- Dependency updates: `org.connectbot.sshlib` `0.6.6`, `org.apache.sshd:sshd-core` `2.20.1`, `com.microsoft.onnxruntime:onnxruntime-android` `1.24.2`, `golang.org/x/net` `0.62.0`, `tailscale.com` `1.104.4`, and Rust `log` `0.4.35` (#782-#789).

## v5.94.2

- Add a toolbar Viewport Navigation toggle (`OpenWith` four-way pan icon) in RDP `TOUCHSCREEN` mode so users can pinch-to-zoom (`1×` to `5×`), drag-to-pan, and reset the local viewport without leaving native touchscreen mode (#778, thanks @xchacha20-poly1305).

- **Local viewport navigation in RDP `TOUCHSCREEN` mode (`#778`, thanks `@xchacha20-poly1305`).**
  - Added `TouchscreenViewportNavToggle` in `RdpScreen` (both the bottom toolbar and the fullscreen menu) whenever `TOUCHSCREEN` mode is active.
  - While Viewport Navigation is toggled on, two-finger pinch zooms the local viewport (`1×` to `5×`) and one- or two-finger drag pans the zoomed viewport without forwarding any touches or clicks to the remote desktop, while the existing `Reset zoom` (`FitScreen`) button resets the viewport to `1×`.
  - Tapping the Viewport Navigation button again resumes forwarding all single- and multi-finger touches to the remote `MS-RDPEI` digitizer at the current zoom and pan offset.

## v5.94.1

- Fix a startup crash (`ClassCastException: Integer cannot be cast to Float`) after restoring a backup with whole-numbered float settings (#779, thanks @heredos), and expose connected Rclone remotes, local shell sessions, installed PRoot rootfses, and document rename in the Android Storage Access Framework provider (#698, thanks @heredos).

- **Backup restore float and long preference types (`#779`, thanks `@heredos`).**
  - Fixed `BackupService.import` to restore `FLOAT_PREF_KEYS` (`mail_font_scale`, `terminal_background_opacity`, `toolbar_key_scale`, `app_window_default_scale`, `desktop_touchpad_sensitivity`) and `LONG_PREF_KEYS` (`update_check_last_run_ms`, `last_viewed_agent_audit_timestamp`) under `floatPreferencesKey` and `longPreferencesKey` even when `org.json.JSONObject` serializes whole-valued numbers without a decimal point.
  - Updated `UserPreferencesRepository.floatSafe` (and wired it into `toolbarKeyScale` and `desktopTouchpadSensitivity`) to convert any stored `Number` via `.toFloat()`, so an already-restored DataStore self-heals on launch without clearing app data.
- **Storage Access Framework (`HavenDocumentsProvider`) Rclone, local shell, PRoot, and rename support (`#698`, thanks `@heredos`).**
  - Exposed connected Rclone remotes (`RcloneSessionManager`), active local shell sessions (`LocalSessionManager`), installed PRoot distros (`ProotManager.installedDistros`), and Haven's app-private home directory alongside SFTP and SMB connections in Android's system file picker and external editors.
  - Added `FLAG_SUPPORTS_RENAME` (`renameDocument`) across SFTP, SMB, Rclone, and Local roots.

## v5.94.0

- Native multi-touch touchscreen mode for RDP sessions via MS-RDPEI (`Microsoft::Windows::RDS::Input`), reachable from the toolbar input-mode toggle (`Direct` -> `Trackpad` -> `Touchscreen`) (#778, thanks @xchacha20-poly1305).

- **Native multi-touch RDP (`MS-RDPEI`, `#778`, thanks `@xchacha20-poly1305`).**
  - Added `RdpeiClient` (`Microsoft::Windows::RDS::Input`) in `rdp-kotlin` over `DRDYNVC` with `SC_READY_PDU` / `CS_READY_PDU` negotiation (up to 10 simultaneous touch contacts), `[MS-RDPEI] 2.2.2` variable-length integer codecs, `[MS-RDPEI] 3.1.1.1` per-contact state machine (`DOWN | INRANGE | INCONTACT`, `UPDATE | INRANGE | INCONTACT`, `UP`, `CANCELED`), and multi-contact `RDPINPUT_TOUCH_EVENT_PDU` framing, with automatic single-finger absolute pointer fallback when the server has not opened the RDPEI channel (such as pre-logon screens or non-RDPEI hosts).
  - Added `"TOUCHSCREEN"` to the RDP viewer's toolbar input-mode toggle (`DIRECT` -> `TOUCHPAD` -> `TOUCHSCREEN` -> `DIRECT`, indicated by a hand icon), forwarding multi-finger gestures directly to the remote digitizer rather than consuming them locally as viewport pinch-zoom or two-finger scroll, hiding the client mouse-cursor overlay, and cancelling active contacts cleanly on mode switch or gesture exit.

## v5.93.2

- Fix SSH key authentication on "Key: Any saved key" profiles that also store a saved password for `sudo` autofill, and build OpenVPN3 static libraries automatically when `rclone-android/tools/build-android.sh` is invoked standalone by F-Droid.

- **SSH key auth with stored `sudo` password.**
  - Fixed `ConnectionsViewModel.resolveAuthMethods`, `resolveAuthMethod`, `connect`, and `onTapConnect` in `ConnectionsScreen` so a profile configured with `AuthMethodSpec.Key(keyId = null)` ("Key: Any saved key") and a stored `sshPassword` (such as a `sudo` password saved by `v5.93.0`'s autofill) still fetches and offers saved SSH keys instead of falling back to password-only authentication.
- **Standalone `rclone-android` native build.**
  - Updated `rclone-android/tools/build-android.sh` to invoke `openvpn3-core/build-android.sh` automatically when `libopenvpn3_android_<abi>.a` is not yet built.

## v5.93.1

- Fix SOCKS5, SOCKS4, and HTTP proxy routing across SSH and non-SSH connections when adding or editing a proxy, reconnecting, or dialing an unauthenticated HTTP proxy (#777, thanks @excurso).

- **SOCKS/HTTP proxy routing (`#777`, thanks `@excurso`).**
  - Tear down existing non-headless `SshSessionManager` sessions when saving a profile whose proxy, tunnel, jump-host, or endpoint settings changed, and re-read the profile from `ConnectionRepository` on auto-reconnect instead of reusing the initial snapshot.
  - Require a non-blank Proxy Host before saving a proxy-routed connection, normalize `scheme://` and `host:port` proxy inputs in `TunnelDraft` and `TunnelResolver`, skip local LAN `HostRediscovery` scans on proxy/tunnel/jump-routed profiles, and use the manual `HTTP CONNECT` handshake in `ProxySocketFactory` for unauthenticated HTTP proxies.

## v5.93.0

- Hardware-backed biometric `sudo` and `doas` password autofill in the terminal, with auto-detected prompt banner, one-tap disable toggle, and `Sudo` toolbar key.

- **Hardware-backed biometric `sudo` / `doas` password autofill.**
  - Added `SudoPromptDetector` to scan terminal output streams (including inside `tmux` and `screen` across CSI cursor-positioning and status-bar redraws) for interactive `[sudo] password...:` and `doas (...) password:` prompts, surfacing a top-center `SudoPromptBanner` with **Fill**, **Turn off**, and dismiss controls.
  - Added `SudoPasswordUnlocker` and `BiometricGate.request(..., requireFreshAuth = true)` to gate each fill on a fresh `BiometricPrompt` bound to a StrongBox- or TEE-backed ECDSA P-256 `Signature` (`haven_sudo_hw_gate` with `userAuthenticationValidityDurationSeconds = -1`) before releasing the connection's Android Keystore-encrypted password (`ConnectionProfile.sshPassword` or attached `SshIdentity.password`) to the terminal session.
  - Added a customizable `Sudo` action key (`ToolbarKey.SUDO`) to `KeyboardToolbar` for on-demand fill on custom prompts, an in-terminal `SudoPasswordEntryDialog` when a key-authenticated profile has no saved password yet, an optional `Saved password (SSH / sudo)` field in the SSH connection editor, and a **Detect sudo password prompts** toggle in **Settings → Security & Privacy** (also reachable via one-tap **Turn off** on the banner and entry dialog).

## v5.92.0

- Userspace OpenVPN3 tunnel support (`OPENVPN`) for routing SSH, Mosh, SFTP, VNC, RDP, SPICE, SMB, rclone, and email connections through an `.ovpn` profile without Android `VpnService` or root (#695, thanks @VadimSurpin).

- **Per-app userspace OpenVPN3 tunnels (`#695`, thanks `@VadimSurpin`).**
  - Added `OpenVpnTunnel` in `:core:tunnel` and `ovpnbridge` in `:rclone-android`, linking upstream OpenVPN3 Core (`3.12`) with MbedTLS (`3.6.5`), Asio (`1.30.2`), and LZ4 (`1.10.0`) built from SHA-256-pinned source archives (`openvpn3-core/deps.lock` and `openvpn3-core/fetch-deps.sh`) and bridged via a `SOCK_DGRAM` `socketpair` into a userspace gVisor `netstack`.
  - Added OpenVPN tunnel creation, `.ovpn` file import, and optional `auth-user-pass` username/password fields in the Tunnels screen, a `+ New OpenVPN tunnel` quick-add option in the connection editor's tunnel dropdown, `BackupService` encrypted export/import support, and `type = "OPENVPN"` (`ovpnConfigText`, `ovpnUsername`, `ovpnPassword`) on the `create_tunnel` MCP tool.
  - Wired pushed `dhcp-option DNS` servers (`tun_builder_set_dns_options` -> `OvpnTunnelSetup.AddDnsServer`) into the tunnel's gVisor `netstack` resolver, added `listenUdp()` (enabling Mosh over OpenVPN) and `listenTcp()` (inbound TCP listeners on the tunnel address), and handled mid-session OpenVPN3 reconnect netstack swaps and fatal-event dead-tunnel eviction in `TunnelManager`.

## v5.91.5

- Fix startup crash (`IllegalArgumentException: Max number of dynamic shortcuts exceeded`) on Android 8–9 devices when 5 or more connections and workspaces are saved by subtracting static manifest shortcuts from `ShortcutManagerCompat.getMaxShortcutCountPerActivity` before publishing dynamic launcher shortcuts (#775).
- Add a per-profile **Save rediscovered LAN address** toggle (`HavenHostRediscovery session|off|persist` in SSH Options) so #376 host-key rediscovery can connect via a matched local address for the current session without overwriting the profile's configured host (such as a WireGuard IP) (#776).
- Update `org.connectbot.sshlib:sshlib` to `0.6.3` (`sntrup761x25519-sha512@openssh.com` post-quantum KEX and `SshCertificate` public-key auth API), `androidx.datastore` to `1.3.0`, `okhttp` to `5.5.1`, and `tailscale.com` in the rclone bridge to `1.104.2` (#766, #768, #769, #770).

## v5.91.4

- Restore the `Win` (`Super`) modifier key on Desktop (`RDP`, `SPICE`, `GLKVM`, and `VNC`) shortcut bars and make it movable in the toolbar layout editor (#772).
- Keep the Desktop `KeyboardToolbar` mounted when opening built-in toolbar popups (`Text Input`, `Snippets`, and `Add Custom Key`) causes the main window's soft keyboard to hide, and restore soft-keyboard focus when the popup closes (#773).
- Forward printable hardware keyboard keys (`a..z`, `0..9`, `Space`, punctuation, shifted symbols, and Unicode) to VNC sessions when the desktop canvas holds focus, and request initial hardware-key focus on session open when a physical keyboard is attached (#774).

## v5.91.3

- Detect BT.709 limited-range HDMI pillarbox black (`RGB <= 22`, chroma spread `<= 8`) in `GlkvmGeometry.detectPillarbox` and expose `activeLeftPx` and `activeWidthPx` in `capture_desktop_tab` and `inspect_desktop_tab` so GLKVM pointer mapping aligns with the active video region.
- Add `returnScreenshot` and `settleMs` to `tap_desktop_tab`, `tap_desktop_text`, `type_desktop_text`, and `scroll_desktop_tab`, multi-point click sequences (`points`) to `tap_desktop_tab`, and `minX`/`maxX`/`minY`/`maxY` region bounds plus candidate match reporting to `tap_desktop_text` and `inspect_desktop_tab`.
- Preserve GLKVM, SPICE, email, AI route, and session command fields in `BackupService` export/import and report protocol-specific stored passwords in `list_connections`.
- Improve `GlkvmClient.typeText` Shift state coalescing and `TextRecognizer` multi-tile desktop OCR coverage.

## v5.91.2

- Fix Desktop viewer (`RdpViewer` and `VncViewer`) stealing focus and scrolling `HorizontalPager` to the Desktop tab when the soft keyboard is dismissed on another tab (such as Terminal).

## v5.91.1

- Unified Desktop and Terminal extended keyboard rows (`KeyboardToolbar` across RDP, SPICE, GLKVM, and VNC), GLKVM multi-character paste and reconnect fixes, `usbRedirPort` on `start_system_vm`, and UML guest kernel `uml-guest-10` with built-in `uvcvideo`, `snd-usb-audio`, and `cdc-acm` drivers (#613).

- **Unified extended keyboard rows on Desktop sessions.**
  - `RdpScreen` (used by RDP, SPICE, and GLKVM tabs) and `VncScreen` now render the shared `:core:toolbar` `KeyboardToolbar` composable with the same `toolbarLayout`, `navBlockMode`, `toolbarUniformGrid`, `toolbarMinKeyWidth`, `toolbarKeyScale`, `editModeControlsPlacement`, and `snippetLibrary` preferences as the Terminal tab, matching its column alignment, key widths, snippets sheet, and inline reorder editor.
  - Gated the RDP/SPICE/GLKVM extended key toolbar on `keyboardVisible || imeVisible` (matching VNC) and synced `keyboardVisible` when the system Back gesture dismisses the soft keyboard.
- **GLKVM paste stability, reconnect fix, and target keyboard layout propagation.**
  - Pasting or typing multi-character strings in a GLKVM session now runs as a single serialized `typeGlkvmText` job on `inputLane`, coalesces unmapped characters into a single `/api/hid/print` POST, pauses snapshot failure counting while HID input is in flight so slow pastes do not trip `MAX_CONSECUTIVE_FAILURES`, and cancels in-flight OkHttp calls immediately when a tab closes.
  - Cleared `_navigateToGlkvm` on navigation consumption so tapping a GLKVM profile a second time reconnects cleanly, guarded `disconnectTab` so closing a replaced tab does not clear the new tab's `desktopSessionRegistry` entries, and threaded the profile's `targetLayout` to `addGlkvmSession`.
- **`usbRedirPort` on `start_system_vm` and `uml-guest-10` kernel (`#613`).**
  - Added an optional `usbRedirPort` parameter to `start_system_vm` (`SystemVmManager`) that attaches a `-chardev socket,id=usbredir0,host=127.0.0.1,port=<port> -device usb-redir,chardev=usbredir0,bus=xhci.0` device to a local QEMU system VM.
  - Updated the bundled UML `arm64` guest kernel to `uml-guest-10`, adding `CONFIG_USB_VIDEO_CLASS=y` (`uvcvideo`), `CONFIG_SND_USB_AUDIO=y` (`snd-usb-audio`), and `CONFIG_USB_ACM=y` (`cdc-acm`) alongside `vhci-hcd`.

## v5.91.0

- Userspace SPICE `usbredir` server (`start_usbredir_export`, `stop_usbredir_export`, `list_usb_exports`) for attaching phone-connected USB devices directly to local or remote QEMU/KVM guests over TCP without root or `vhci_hcd`, including `usbfs` isochronous URB streaming and dynamic alternate-setting switching for UVC webcams and USB audio devices (#613).

- **Userspace SPICE `usbredir` server for QEMU/KVM USB forwarding (`#613`).**
  - Added `UsbRedirProtocol`, `UsbRedirServer`, and `UsbfsIsoStreamer` in `:core:usb`, exposed through the `start_usbredir_export`, `stop_usbredir_export`, and `list_usb_exports` MCP tools (default TCP port `4000`, matching `usbredirserver`). A local or remote QEMU/KVM machine can attach a phone-connected USB device directly in userspace with `-device qemu-xhci -chardev socket,id=usbredir0,host=<host>,port=4000 -device usb-redir,chardev=usbredir0` (or over an unprivileged `ssh -R 4000:127.0.0.1:4000` reverse forward with `loopbackOnly=true`) without loading `vhci_hcd` or running `sudo usbip attach`.
  - Negotiates `CAP_BULK_STREAMS`, `CAP_CONNECT_DEVICE_VERSION`, `CAP_FILTER`, `CAP_DEVICE_DISCONNECT_ACK`, `CAP_EP_INFO_MAX_PACKET_SIZE`, `CAP_64BITS_IDS`, and `CAP_BULK_LENGTH_32BITS`; supports USB mass-storage flash drives (32-bit bulk lengths + BOT `CLEAR_FEATURE(ENDPOINT_HALT)` STALL recovery), HID/FIDO security keys, and CDC/bulk devices.
  - Supports UVC webcams and USB audio devices via `TYPE_SET_ALT_SETTING` / `TYPE_GET_ALT_SETTING` (selecting alternate settings through `UsbDeviceConnection.setInterface` + `USBDEVFS_SETINTERFACE` and re-emitting updated `TYPE_EP_INFO` tables) and continuous kernel-queued `usbfs` isochronous URB rings (`USBDEVFS_SUBMITURB` / `USBDEVFS_REAPURB` / `USBDEVFS_DISCARDURB` on `UsbDeviceConnection.fileDescriptor`) for `TYPE_START_ISO_STREAM` / `TYPE_STOP_ISO_STREAM` / `TYPE_ISO_PACKET`, plus lazy interface claiming for endpoint-recipient control requests (`SET_CUR(SAMPLING_FREQ_CONTROL)`).

## v5.90.1

- One-tap X11 and PulseAudio forwarding toggles on SSH connections (#605), jump-host shell reopen race and passphrase deep-copy fix (#764), and Linux RDP slow-path input, multi-hop redirect chains, and IME diffing (#765).

- **One-tap X11 and PulseAudio forwarding toggles on SSH connections (#605).**
  - Added **Forward X11 display** (`HavenForwardX11 yes`) and **Forward PulseAudio** (`HavenForwardPulseAudio yes`) toggles to the SSH connection profile editor (and `forwardX11` / `forwardPulseAudio` fields on `create_connection`, `update_connection`, and `list_connections`), with one-tap copyable `export DISPLAY=localhost:10.0` and `export PULSE_SERVER=tcp:127.0.0.1:14713` snippets.
  - When **Forward X11 display** is enabled, connecting automatically resolves or starts an installed Haven X11/VNC desktop (now launched with `-listen tcp -ac` on loopback) or detects an external `:0` X server on port `6000`, registers a self-healing reverse tunnel (`-R 127.0.0.1:6010:127.0.0.1:<localX11Port>`), and exports `DISPLAY=localhost:10.0` in the remote shell and inside attached `tmux`/`zellij`/`screen` sessions.
  - When **Forward PulseAudio** is enabled, connecting automatically starts the phone's `AudioBridge` (which now loads `module-native-protocol-tcp` on `127.0.0.1:4713` feeding `haven_out` → Android `AudioTrack`), registers a self-healing reverse tunnel (`-R 127.0.0.1:14713:127.0.0.1:4713`), and exports `PULSE_SERVER=tcp:127.0.0.1:14713` in the remote shell.
- **Reopening a jump host's terminal tab no longer crashes or reports `"Incorrect passphrase provided."` (#764).**
  - Opening an additional session on a jump profile previously shared the `passphrase` buffer of the active jump session's `ConnectionConfig` by reference; closing that sibling tab zeroed the shared passphrase in place and caused subsequent jump-profile connects to fail with `Incorrect passphrase provided.`. `ConnectionConfig.AuthMethod.deepCopy()` now clones all passphrase and certificate buffers, and opening a terminal on a connected jump carrier that currently has no shell attaches directly to that session instead of dialing a second SSH connection.
  - Fixed two races between `TerminalViewModel.syncSessions()` and `SshTerminalEmulatorOwner` when closing and reopening a jump carrier's shell where a shell-less carrier bundle could be re-adopted while closing or a stale `storeConnectionConfig` emission could dispose the newly created native `TerminalEmulator` while the terminal screen was mounting it.
- **Linux RDP server input, multi-hop server redirection, IME text diffing, and per-variant DocumentsProvider authority (#765).**
  - Compositor-backed Linux RDP servers (such as GNOME Remote Desktop on Wayland) that do not advertise `INPUT_FLAG_TS_QOE_TIMESTAMPS` now use slow-path `TS_INPUT` PDUs instead of fast-path input PDUs, preventing dropped clicks and repeated keypresses, and the RDP connector now follows chains of up to 4 server redirections (`MAX_REDIRECT_HOPS`) so GNOME Remote Desktop greeter-to-session handoffs succeed.
  - `RdpScreen` now diffs soft-keyboard IME commits via prefix/suffix comparison (`diffRdpImeCommit`), preserves IME focus across canvas taps, adds an `Enter` button to the key toolbar, and scopes `HavenDocumentsProvider` authority to `${applicationId}.provider` so debug/variant builds can be installed alongside release builds.

## v5.90.0

- RapidOCR + 2D k-d tree spatial indexing for remote desktops (VNC, RDP, SPICE, GLKVM), new desktop MCP tools (`inspect_desktop_tab`, `tap_desktop_text`, `move_desktop_mouse`, `drag_desktop_tab`), collaborative user-interaction reporting, pulsing robot indicator on the Desktop tab, GLKVM horizontal mouse auto-calibration, a collapsed MCP capability tree (`mcp://haven/tools/<category>`) for agent context management (#755), and native WireGuard network-roam revival and single-dial self-healing.

- **On-device RapidOCR and a 2D k-d tree spatial index for remote desktops.** The bundled Tesseract AAR is replaced with RapidOCR (PP-OCRv5 mobile detection + recognition on ONNX Runtime), cutting APK size and speeding up full-frame desktop OCR. Detected text is grouped into `block`, `line`, and `word` bounding boxes and indexed in a 2D k-d tree (`OcrScreenIndex`).
- **Four new MCP desktop tools and richer keyboard/pointer control.** `inspect_desktop_tab` queries the cached k-d tree by coordinate (`(x, y)` containment + `k` nearest neighbors with rectangle-edge and center distances), by text substring/exact match (including a space-insensitive pass for tight font kerning and optional `(nearX, nearY)` proximity ranking), or as a full `block -> line -> word` tree. `tap_desktop_text` finds a label and clicks its `center`, `left`, `right`, `top`, or `bottom` anchor without a second round-trip; `move_desktop_mouse` and `drag_desktop_tab` add hover and press-drag-release gestures across VNC, RDP, SPICE, and GLKVM; and `type_desktop_text` now accepts special keys (`Enter`, `Tab`, `Escape`, `Backspace`, arrows, `F1`–`F12`) and modifier chords (`ctrl`, `alt`, `shift`, `meta`) on all four desktop protocols.
- **Shared-session user interaction tracking and Desktop robot indicator.** User clicks, pointer moves, scroll gestures, and keystrokes in the desktop viewer are recorded in a per-session ring buffer and reported in `inspect_desktop_tab` and `capture_desktop_tab` (`userInteractedSinceLastAgentAction`, `recentUserInteractions`), with each pointer position resolved through the 2D k-d tree to name the UI text under or nearest to the user's touch. While the agent is driving a desktop session, the pulsing red-eyed blue robot icon appears on the Desktop navigation tab, tab bar chip, top action bar, and fullscreen corner overlay.
- **GLKVM horizontal mouse coordinate fix and automatic pillarbox calibration.** Fixed a horizontal click offset on full-frame 16:9 targets caused by hardcoded 5%/90% margins, and added automatic detection of symmetric horizontal black pillarbox bars on decoded snapshots so both full-bleed 16:9 displays and pillarboxed 16:10 displays map USB HID absolute mouse coordinates accurately.
- **Collapsed MCP capability tree in `initialize.instructions`, expandable `mcp://haven/tools/<category>` resources, and per-tool descriptions in Settings (#755).** The MCP `initialize` handshake now returns a dynamic top-level summary and `<details>` tree of enabled tool categories (`Terminal`, `Connections`, `Files`, `Desktop`, `Linux guest`, `USB and serial`, `Keys and credentials`, `Mail`, `Cloud storage`, `Sensors and location`, `Agent and device control`) filtered by the user's switches, alongside `mcp://haven/tools` and `mcp://haven/tools/<category>` Markdown resources that expand full argument schemas and consent levels for one subsystem on demand. In Settings → Agent endpoint → MCP tools, expanding a category now also displays each tool's one-sentence summary above its consent level.
- **Native WireGuard tunnel revival on network switches, single-dial self-healing, and live system-VPN conflict teardown.** Because the MCP WireGuard carrier acquires its userspace `WireguardTunnel` at app launch (often while on home Wi-Fi), switching the phone from Wi-Fi to cellular previously left the cached tunnel bound to the dead Wi-Fi UDP socket (`TunnelManager.reviveAll()` only revived `AnyConnectTunnel`), and `WireguardTunnel.dial()` waited for two full 30-second timeouts before bouncing without retrying inside the dial call. `TunnelManager.reviveAll()` now proactively bounces live `WireguardTunnel` handles on network changes (`WireguardTunnel.revive`), `WireguardTunnel.dial()` splits long timeout budgets so a stale socket bounces after the first timeout and immediately retries on the fresh handle within the same connect attempt, and `TunnelManager.acquire()` plus `McpServer.refreshWireguardCollision()` now tear down an already-cached userspace `WireguardTunnel` when a system VPN (`com.wireguard.android`) later comes up on the same interface address.

## v5.89.61

- **Settings → MCP tools opens with all categories collapsed by default (#755).** Instead of expanding all ~230 tool switches on launch, the screen now opens as a compact list of the 12 subsystem categories (`Terminal`, `Connections`, `Files`, `Desktop`, `Linux guest`, `USB and serial`, `Keys and credentials`, `Mail`, `Cloud storage`, `Sensors and location`, `Agent and device control`, `Other`). Each category header displays its `enabled / total` count (plus `N off` when partially or fully disabled) and a master switch that turns the entire category off or on in one tap; tapping the category row expands or collapses its indented per-tool switches underneath.

## v5.89.60

- **Closing a terminal tab on a jump host or tunnel carrier keeps the underlying connection alive for dependent sessions (#764).** Closing the tab on a session that is also carrying a jump hop, port forward, or tunnel for another connection previously tore down the SSH connection and dropped the dependent session with it. Closing the tab now closes only the shell channel and terminal bundle while the carrier has active dependents, and tears the carrier down automatically once its last dependent closes.
- **Disconnecting a connection or exiting a shell closes sessions, carriers, and in-flight reconnects immediately.** Several paths could leave a session open or prevent a disconnect from finishing:
  - When two interactive tabs were open to the MCP tunnel endpoint profile, the near-carrier watcher picked whichever session came first in map order instead of staying on the current carrier, causing the two tabs to repeatedly kill each other's `sshd` and reconnect every few seconds. The carrier now stays pinned to its active session, strips conflicting reverse forwards from sibling sessions, and records endpoint `sshd` PIDs per remote port.
  - Teardown tasks shared the same thread pool as blocking reconnects and local port-forward retry sleeps, so disconnecting while a reconnect was in flight queued behind the dial and could let the finished reconnect overwrite the removed session back to connected. Reconnects now run on a separate interruptible executor, abort and disconnect the new client if the session was removed mid-dial or mid-setup, and skip local or remote port forwards already held by another connected session.
  - Exiting an SSH, Mosh, or Eternal Terminal shell cleanly (`exit` / `Ctrl-D`), dismissing the session picker, or disconnecting a desktop session (VNC, RDP, SPICE, KVM) now closes the underlying client and session state instead of leaving a disconnected entry or bootstrap SSH connection open.

## v5.89.59

- **Box-drawing rules, bullets, and status rows in tmux and TUI apps no longer wrap across two lines or eat the following space (#749).** Under the default Auto+Wide ambiguous-width setting, measuring a monospace font like Hack returns an empty exception list because every ambiguous glyph fits in 1 cell, and background preference emissions re-sent `Auto+Wide` without the profiled table. Native `libvterm` treated an empty custom table as "no custom table" and fell back to 2-column Wide widths for all East Asian Ambiguous characters (`─`, `○`, `●`, `·`, `→`). That made 63-column horizontal rules wrap onto 126 cells and overwrite prompt/status rows during spinner redraws, while 1-column cursor steps after bullets overwrote the second half of the glyph and ate the space. Empty custom tables now keep 1-column widths active, the profiled table is cached across sessions, and unchanged preference emissions are filtered out.
- **Multi-row terminal updates no longer tear between rows, and switching tabs keeps the soft keyboard and terminal size steady (#749).** Snapshot rebuilds now hold the native lock across the whole row batch so incoming SSH output cannot land between two rows of the same TUI frame, and OSC 8 hyperlink segments are drained in the same lock acquisition as row damage. Switching between open terminal tabs no longer closes the soft keyboard during view teardown or bounces the PTY row count (`29 -> 50 -> 29`).

## v5.89.58

- **The download is about 85 MB smaller (#762).** The UML kernel and the Go library were shipped with their debug information attached, because the build's automatic strip pass only covers libraries it compiles itself — prebuilt ones are packaged as they arrive. Both are now stripped in the scripts that fetch and build them. The kernel library goes from 79 MB to 9 MB and the Go library from 153 MB to 124 MB on disk, and since both are stored uncompressed in the APK that saving lands directly on the download. Behaviour is unchanged: the stripped kernel boots a guest and the stripped Go library serves the same features, verified on device.

## v5.89.57

- **The MCP tool switches are grouped by category, and a whole category can be toggled at once (#755).** Settings → MCP Tools now lists the switches under headings (terminal, files, desktop, sensors, and so on), each with a master switch and an "N off" count, instead of one long flat list.
- **A custom proot bind whose Android path no longer exists is skipped instead of silently failing (#760).** Android re-randomises its install directory on every app update, so a bind pointing under it broke on the next update and then warned on every guest launch while doing nothing. Stale binds are now dropped before the guest starts, named in the launch log, and marked in red in the custom-binds dialog.

## v5.89.56

- **Four more sources of terminal row corruption fixed (#749).**
- **Following the v5.89.55 row-fetch fix, an audit of the row-assembly path found four more seams that produce the same intra-row corruption** — merged words, eaten spaces, transposed characters — and all four are fixed: stale combining marks from the reused row buffers bleeding onto a shorter row; the on-device text shaper and the terminal's own width table disagreeing on emoji and joined sequences and eating the following space; scroll regions (as used by tmux, vim and htop status bars) overwriting the undamaged rows below the region; and a resize racing a row rebuild, which could write a stale-width row into the new snapshot or crash the rebuild. Device-verified: a full-screen repaint against interleaved fast scrolling stays byte-identical over 12 rounds, and the scroll-region footer case keeps its rows.

## v5.89.55

- **The terminal no longer permanently corrupts rows during fast scrolling and fast redraws (#749).**
- **Rows that merged, transposed or dropped characters mid-line are fixed (#749).** Fast scroll up/down, and full-screen repaints from TUI apps, could leave individual rows permanently wrong — two words spliced together, characters transposed, leading spaces eaten — while the rows stayed on their correct lines, and no repaint healed them. The row cache was rebuilt one style run at a time, and each run was fetched from the terminal's native model under its own lock; when incoming data arrived between two fetches, the cached row was assembled half from before the write and half from after it. The whole row is now read under a single lock hold, so every cached row is one consistent snapshot. This also brings the terminal's keyboard-behaviour fixes from the same fork update: tapping the terminal now reopens the soft keyboard after the Back key dismissed it.

## v5.89.54

- **Fixes for jump-host connections: the session count and the passphrase dead-end (#757, #729).**
- **A failed jump-host attempt no longer leaks a phantom active session (#757).** The count in the ongoing notification went up with every failed connection and named sessions that were never established. A connect with a jump host registers the new session as "connecting" before dialing the jump leg; when the jump leg failed authentication, the error handler showed the password prompt but never unregistered that connecting session, and the retry registered a fresh one — so every failed attempt added one phantom "active" session with its label shown. The failure path now removes the half-registered session before re-prompting, so the count stays honest through failed attempts and retries.
- **"Incorrect passphrase provided" now prompts instead of dead-ending (#729).** On a terminal connect through a jump host, the target host's typed password was passed into the jump leg and reused as the passphrase for the jump's encrypted key, so a key-authenticated jump failed with that raw error before its own prompt could appear. The jump now resolves its own credentials — the stored key passphrase, or its own saved password for a password-auth jump — and a wrong or stale stored passphrase opens the jump's prompt like any other bad password instead of stopping on the raw error.

## v5.89.53

- **Fixes for the terminal keyboard, the ongoing-session notification, and the keep-screen-on setting (#756, #757, #758).**
- **The keyboard no longer ignores its setting when you switch sessions (#756).** With "Show keyboard when a terminal opens" turned off, the soft keyboard still rose every time you opened or switched to a terminal tab — the setting was only honoured on the very first terminal of an app run. It now applies every time the terminal view is created. The toolbar keyboard key and double-tap still raise the keyboard on demand, exactly as before.
- **The ongoing notification follows sessions that end in the background (#757).** The "N active sessions" notification was rebuilt when a session started but not when one ended, so with the app closed a session that exited on its own (typed `exit`, or a dropped connection) left the notification naming sessions that had already closed. The connection service now re-posts the current set whenever any session starts, ends, or changes state. It deliberately does not tear the notification down when the set momentarily empties — a session waiting to reconnect would otherwise lose its keep-alive — so a transient drop briefly reads "Connecting…" instead of vanishing.
- **Keep screen on applies only to the terminal tab (#758).** The flag was set on the app's one window and cleared only when the terminal screen was torn down, but the bottom navigation keeps the terminal page alive in the background when you move to another tab, so the flag stayed set and kept Settings and the other views awake too. Leaving the terminal tab now clears it; returning sets it again.

## v5.89.52

- **Switch individual MCP tools off (#755).** The agent endpoint exposes many tools, and an agent pays for all of them on every call — a small model gets lost in the list and a large one burns input tokens on tools you never wanted it to use. Settings → Agent endpoint → MCP tools now lists every tool the endpoint serves, each with a switch: a tool you turn off leaves the agent's tool list entirely (not just denied — gone, which is where the saving is), and a direct call to it fails with a message pointing back at that switch. The endpoint master switch, pairing and the consent prompts all still apply on top; this only subtracts. The list appears once the endpoint has started, and each row shows what enabling the tool costs you (asks every call / once per session / no prompt).
- **SSH keys that live in the phone's security chip.** Keys → Generate can now create the keypair inside the device's secure chip (StrongBox when it has one, otherwise the TEE) instead of as a software key. The private half never leaves the chip — it can't be exported, copied, or backed up, not even by Haven — and every sign-in with it asks for your fingerprint or face, right when the server accepts the key; declining stops that connection instead of trying the next credential. These keys are always ECDSA P-256, work with OpenSSH CA certificates like any other key, and are skipped by headless paths that can't raise a biometric prompt (agent tunnels) — a factory reset or re-enrolling your biometrics destroys them, and the encrypted-backup export now says how many hardware-backed keys it left out. The `generate_ssh_key` agent tool grew a `hardwareBacked` flag, and `list_ssh_keys` reports the backing per key.

## v5.89.51

- **A terminal bell notifies when you're not looking (#753).** When a program rings the bell (`^G`) while Haven is in the background — a finished build, a long command, a prompt waiting for input — Haven now posts a notification naming the tab it came from, so you can come back to the right session. Nothing appears while you're looking at the terminal (shells ring the bell for ordinary things like backspace at an empty prompt, and a toast per bell would be noise). Turn it off in Settings → Terminal → Bell notification. OSC 9 / OSC 777 notifications were already delivered this way and are unchanged. Tapping the notification brings Haven back to the front.
- **New: GLKVM connection type — remote-control a GLKVM / PiKVM unit from Haven.** A `GLKVM` profile talks to a GL.iNet GLKVM (a PiKVM kvmd fork) over its HTTPS API and opens as a desktop tab: the target's HDMI capture as the live picture (snapshot polling — full-resolution stills, a few frames a second — not a smooth video stream), and your touches, drags, wheel and hardware keyboard as real HID input, so a phone without USB reach can drive the machine out-of-band. The target needs no agent. Auth is the device's web-UI user and password; TLS to the unit is pinned on first connect (the same trust-on-first-use store as the other desktop viewers), and profiles route through any tunnel the same way everything else does, so the unit is reachable remotely without the vendor app. Text typing honours the target machine's keyboard layout (UK/US setting on the profile), so `\`, `@` and `"` land where the target expects. An agent drives it through the desktop-tab MCP verbs (`capture_desktop_tab`, `tap_desktop_tab`, `scroll_desktop_tab`) and `type_desktop_text` — the one desktop protocol that accepts typed text (table-covered characters go out as real position keystrokes; accents fall back to the device's US-layout printer). What it is not, yet: no H.264 video (the device exposes it only through an external Janus server — planned), no MSD file transfer.
- **WireGuard tunnels take a back seat when the official WireGuard app is connected with the same config.** Haven's tunnel is a userspace device, and WireGuard servers keep one session per peer key — with the same config loaded in both apps, the two devices steal the session from each other, flapping both connections (surfaced here as repeated `dial … deadline exceeded`, reported by the maintainer working remote via the official app). Haven now refuses to start its own device when a system VPN already holds the tunnel's address, and profile connects dial directly instead, riding the official app's routing; the tunnel resumes on its own when the system VPN leaves. Independent of that: repeated dial timeouts now bounce the userspace device, which re-resolves the peer endpoint and re-binds after a network roam or a dynamic-DNS endpoint move — previously the tunnel stayed dead until an app restart.
- **Trackpad sensitivity follow-ups (#696).** The sensitivity popup now opens from the top toolbar when the desktop is not fullscreen (in the VNC viewer it was being rendered inside the fullscreen branch, so the toolbar button flipped a flag nothing read). And in the corner-docked fullscreen overlay, where the controls stack vertically, the speed control no longer widens the strip — it sits below the input-mode toggle instead of beside it.
- **Terminal toolbar: adjustable key scale (#641).** The keyboard toolbar's key size is a setting now (Settings → Terminal → Toolbar key scale).
## v5.89.50

- **Connect straight from a link without saving anything (#751).** Tapping an `ssh://`, `rdp://` or `vnc://` link (or a `haven://connect` one) that matches no saved profile now offers **Connect without saving** in the pre-filled editor: Haven dials the host as a one-off session and never writes the profile to your connections list — the password prompt drops its Remember tick, since there is nothing to remember into. The quick-connect bar works the same way: it connects what you typed instead of silently saving it first.
- **AnyConnect: the SMS / token code step completes on Cisco ASA gateways (#750).** After the password, an ASA asks for the code in a field named `answer` ("Response:") but reads the reply only from `<password>`, as openconnect does by renaming that field (also `whichpin` and `new_password`, while `verify_pin`/`verify_password` are not sent). Haven sent `<answer>`, so the gateway never got the code and sign-in hung until "Client.Timeout exceeded while awaiting headers". The answer to a sign-in prompt now also goes out on a fresh connection, and a single sign-in request may take up to 90 s, so push approvals (Duo `push`) have time to complete.
- **AnyConnect sign-in dialogs read correctly (#750).** The SMS / token step showed a bare `%s`: Cisco gateways send the challenge text as a template (`<message param1="…">%s</message>`), which Haven now fills in as openconnect does (an unfilled placeholder is dropped, never shown). The password prompt no longer repeats the gateway's "Please enter your username and password." above a single password field; the dialog names the account instead ("alice @ Corp VPN").

## v5.89.49

- **Choose how ambiguous-width characters are measured (#744).** East-Asian and other "ambiwidth" codepoints are 1 cell wide in some fonts and 2 in others, and when Haven's assumption disagrees with the remote program's, columns drift. A new Settings → Terminal row offers four modes — Narrow, Auto+Narrow (default), Wide, Auto+Wide — the Auto modes measure the font itself and fall back to the fixed width. Changing it re-syncs every open session.
- **AnyConnect: sign in to newer Cisco gateways that still answered "HTTP 404" (#750).** Haven identified itself as `Open AnyConnect VPN Agent`, openconnect's default before 9.20. Newer Cisco servers answer the initial XML sign-in with a misleading 404 unless the User-Agent *starts with* `AnyConnect` (openconnect #665, !497). Haven now sends `AnyConnect-compatible`, verified against the reporter's gateway. The v5.89.48 Content-Type change was not the cause of this 404, but matches openconnect and stays.

## v5.89.48

- **View-only mode for VNC sessions (#723).** A new eye toggle in the Desktop screen's action row turns the active VNC tab read-only: mouse, keyboard and remote-clipboard writes are dropped while it is on, and the screen keeps updating live. Tap it again to take control. Useful for watching a machine without risking a stray tap.
- **Held horizontal swipes inside full-screen apps now follow the page, like vertical ones (#736).** With the Swipe key latched, holding left or right inside vim/htop/less sent the arrow your finger pointed at, while holding up or down had been flipped to the page-slide direction. The two axes now use the same rule: inside a full-screen app a horizontal hold slides the view the way the page moves (hold left = view right), and at a bare prompt it still walks literally. The automatic (unlatched) horizontal swipe is unchanged — it stays with the tab pager.
- **AnyConnect: sign in to Cisco ASA gateways that answered "gateway returned HTTP 404" (#724).** Haven now labels its sign-in requests as XML (`application/xml`), as openconnect does; ocserv accepted the old form-encoded label, but an ASA treats such a POST to `/` as a web-portal page request and answers 404. Gateways that ask every client for a certificate before showing the login form now get one retry declining it (`<client-cert-fail/>`, as openconnect sends), instead of Haven giving up. A remaining 404 names the address and points at the Server field.
- **Horizontal padding around the terminal grid (#745).** A new Settings → Terminal row (0–24 dp, default 0 = edge-to-edge as before) insets the terminal from the screen edges. The padding shrinks the measured width, so the column count is recalculated and the resize reaches the remote program; the strip is painted with the terminal background, so it reads as one surface.
- **Fixed: the "session manager did not start" banner no longer false-positives on a custom session command (#731).** When a connection uses its own Session command, Haven can't verify the attach with the built-in list probe (on a Windows OpenSSH host the POSIX probe fails through cmd/PowerShell even when tmux attached fine), so the banner appeared over a working session. Verification is now skipped whenever a custom command is set. The banner also gained a dismiss button — previously it only cleared on re-attach.
- **Fixed: zooming out in RDP/VNC no longer leaves a black edge (#738).** Pinching in and back out with your fingers off-centre left the picture shifted inside its own letterbox — one edge black, the opposite bar doubled — and dragging past the content edge did the same. The pan is now clamped so the content always covers the viewport, on pinch, drag, and the touchpad camera-follow.

## v5.89.47

- **Swiping inside full-screen apps follows the page, not the finger (#736).** With the Swipe key latched, swiping up sent ↑ everywhere — right at a shell prompt, where it walks history, but inverted inside vim, htop or less, where a swipe up should bring the next page. Haven now tells the two apart by the alternate-screen buffer: inside a full-screen app a latched swipe follows the page-slide direction (swipe up = next page), and at a bare prompt it keeps walking history. The Swipe key stays the manual override; held swipes follow the same rule.
- **Fixed: abandoned terminal sessions leaked native memory (#369, upstream termlib).** The JNI layer held a global reference to the terminal's callbacks, which rooted the Kotlin↔native object cycle: an emulator dropped without a clean close() — transport death, a tab closed mid-connect — was never reclaimed until the app exited. The reference is now borrowed per call, so abandoned sessions are collectible.

## v5.89.46

- **Shift+swipe now sends the modified arrow, like Shift+arrow (#736).** The swipe-to-arrows path never saw the toolbar's Shift latch, so apps that change behaviour on Shift+arrow (lnav's smaller horizontal step) ignored Shift+swipe. A swipe with Shift lit now sends exactly what the Shift+arrow button sends (`ESC[1;2A` and friends), including during hold-to-repeat.
- **The swipe step scales with font size (#736).** The per-arrow travel was a fixed distance, so a large font flashed through history far faster per swipe than a small one. The travel now grows with the font, keeping one arrow a constant fraction of a screenful; at the default font size the feel is unchanged.

## v5.89.45

- **Per-connection session command for hosts the built-in tmux/screen command can't run on (#731).** The connection editor has a new *Session command (advanced)* field: it replaces the session-manager start command for that connection only, with `{name}` standing for the session name — e.g. `wsl -e sh -c "tmux new-session -A -s {name}"` for a Windows OpenSSH host, where the built-in POSIX command fails and the session silently drops to a plain shell. Blank keeps the global setting (Settings → Session persistence).
- **The terminal now says why a session-manager attach dropped you into a plain shell (#731).** When tmux/screen (or zellij/byobu/herdr) is configured for a connection but its start command fails on the host — not installed, or a POSIX command on a Windows OpenSSH server — you used to land in a bare prompt with no explanation. After connecting, Haven checks the host for the named session and shows a banner naming the cause: the manager didn't start, or the session didn't attach. A slow-but-working attach is never flagged.
- **A missing security key no longer hangs an agent-forwarded SSH session (#732).** With agent forwarding on, a remote host asking Haven to sign with a FIDO2 key you weren't carrying blocked the whole connection until the server gave up, which read as a hang. A forwarded sign request for a key that isn't connected (and can't be tapped) now fails that one request immediately, so the connection carries on with your other keys; any key wait is also now capped at 60 seconds instead of waiting forever.
- **Closing the last tab's session on its own now returns you to Connect (#728).** When the last terminal session ended by itself — you typed `exit`, or the transport dropped — the app stayed on an empty Terminal screen. It now returns to the Connections list, like closing the last tab by hand does. A connection that fails right after starting still stays put so you can read the error, which is the flicker the earlier fix removed: the bounce only fires once the session had actually been up for a moment.

## v5.89.44

- **Fixed: a profile pinned to a FIDO2 security key (YubiKey) failed to connect with "no FidoAuthenticator configured" — #732.** The interactive SSH path wires the authenticator up, but the Mosh/Emergency Terminal bootstrap, the jump-host leg, and the headless connect paths (MCP `run_command`, the MCP tunnel carrier) build their own `SshClient` and missed it, so a SK-pinned profile could not connect there at all.
- **Fixed: the #518 logging-guard test broke full unit-test builds ("Property has implicit dependency").** Declaring the guard's whole-tree inputs overlapped the native build tasks' outputs, which live under `src/` (`core/local/src/main/jniLibs`, `core/prns/src/main/jniLibs`, the haven-usb/wayvnc asset dirs); Gradle's validation failed any build that scheduled both. The guard's inputs are now scoped to the `.kt` files it actually reads — the stale-green protection (a scanned source change re-runs the guard) is unchanged.
- **A selection now anchors where you first touched (upstream connectbot/termlib 65dac511).** The selection handle placed on first touch could drift from the point under the finger; the anchor now uses the true coordinates. The upstream reflow regression test is also picked (a99ca6f63; the #533 heap-underflow code fix was already at the fork).
- **libproot.so: the termux/proot master sync (46 commits).** Guest-side fixes now shipping: `sendto`/`sendmsg`/`sendmmsg` destinations are translated, so guest UDP programs reach proot-mapped hosts; System V shared memory is backed by memfd where `/dev/ashmem` is closed, so SysV-IPC programs run in guests without it; `open_tree`/`move_mount` are translated and the fd-based mount API hidden; an empty path at `AT_FDCWD` resolves against the guest cwd; `fchmodat2` is translated (glibc 2.39+ uses it for `fchmodat(..., AT_SYMLINK_NOFOLLOW)`), and `fake_id0` applies `chmod` modes to the real file, follows POSIX ACLs, keeps `-1` from resetting the chown group, and reports 32-bit IDs from getresuid/getresgid; `/proc/<PID>/exe` now reports a faked hard link's name for a program executed through one (the case the multi-call uutils coreutils hit); descriptors opened `O_NOFOLLOW` on a faked hard link are named after the link; `uid_map` reads pass to the kernel and `SO_PEERCRED` translates across proot instances; and several seccomp event / fork-registration / arm64 mmap-placement robustness fixes.

## v5.89.43

- **Fixed: with "Swipe sends arrow keys" and "Hide app tab bar in terminal" both on, nothing explained the way out (#730).** With a session open, latched swipe-arrows keeps every swipe for arrow keys and the hidden tab bar removes tab switching, so the toolbar's Swipe key — absent from the default layout — is the only exit. Settings → Terminal now shows a note under the switch when that setup exists: it names the exit path, and an *Add Swipe key* button appends the key to your toolbar layout. An explicit button rather than a silent layout rewrite — the layout is user configuration.

## v5.89.42

- **AnyConnect: SMS codes, and staying connected like Cisco's client (#727).** When the gateway asks for something the tunnel doesn't store — a code sent by SMS or e-mail, or the password if you left it empty — Haven shows a sign-in dialog over whatever screen is open, plus a heads-up notification (tap it after reading the SMS) so a prompt raised in the background isn't missed. With the new *Stay connected* option (on by default) the tunnel outlives your last SSH session, keeps Haven's foreground service and notification up ("VPN: <name>"), and is reused by the next connection without signing in. Turned off, the tunnel closes but the gateway session stays resumable: reconnecting within the gateway's idle timeout needs no new code, and Haven never starts a sign-in (or spends an SMS) while the gateway is unreachable. On a network change or return to the foreground the tunnel probes the gateway and reconnects within seconds instead of waiting 30–90 s for dead-peer detection. The Tunnels list shows *Connected* and a *Sign out* button for live AnyConnect tunnels; editing the account or deleting the tunnel signs its session out. Sessions are kept in memory only, so the gateway's own maximum session time and an app restart still require signing in again.
- **Fixed: a jump-host connect's password prompt labelled itself for the forwarded host (#729).** "Remember password" then filed the jump's password on the wrong profile, so the jump leg kept asking. The prompt is labelled for the jump now, its "Remember password" entry lands on the jump, and the forwarded host's connect carries on as before.
- **Toolbar swipe mode is a Terminal setting (#730).** The toolbar's Swipe key can latch and send arrow keys with hold-to-repeat while another key is held; whether it does that is now a switch in Settings → Terminal, next to tap-to-position.

## v5.89.41

- **Connection launcher shortcuts (#699).** A long-press on the launcher icon offers "Connect <name>" entries for the most-recently-used saved connections (five slots, alternating with the existing workspace shortcuts so neither category pushes the other out). A tap dials the profile straight away — the same connect an MCP `connect_profile` uses — landing on the Connections tab where the session list shows it come up. OpenAI and email profiles are skipped.

## v5.89.40

- **Toolbar keys can be scaled up (#641).** The toolbar config dialog gains a key-scale slider (100%-200% in 5% steps) next to the minimum-key-width one. The factor multiplies the density the toolbar's body is resolved against, so key heights, icons, spacing and glyph text grow together instead of only stretching keys wider; the minimum-key-width setting keeps working in the scaled unit. Applies to the terminal toolbar and to the wayland desktop toolbar, which follows the same setting.
- **Material You's ANSI palette follows the theme (#139).** When the Material You scheme's palette is applied (the opt-in toggle), it is now derived from the wallpaper-driven dynamic colours instead of a fixed fallback: black/white/grey slots come from the theme's surface roles, cyan takes the theme's accent, and the red/green/yellow/blue/magenta slots keep recognisable standard hues so SGR semantics (diffs, mutt, git) survive. Re-derives on wallpaper and light/dark changes.

## v5.89.39

- **Route a profile through a Cisco AnyConnect or ocserv VPN, without the Cisco app.** Tunnels gains an AnyConnect type: Haven logs in to the gateway itself (Cisco's XML auth: username/password, auth-group selection, and a TOTP code or a fixed answer such as `push` for the second factor) and carries the tunnel (CSTP over TLS) into a private userspace network stack, the same per-app model as the WireGuard, Tailscale and NetBird tunnels. Only profiles routed through it use the VPN; the rest of the phone is unaffected and the system VPN slot stays free. After a network change the session reconnects with its cookie, or logs in again if the gateway expired it, while open SSH sessions wait it out; a rejected login is never retried, so it can't lock the account. Self-signed gateways can be pinned with `pin-sha256:` (an untrusted certificate's error shows the value to paste). Not supported yet: SAML/SSO, client certificates, HostScan/posture, DTLS.
- **Fixed: the pre-push hook failed every clean push from a worktree.** Git hands the hook its own `GIT_DIR`, so the hook's per-submodule `git -C` calls kept talking to the parent repo and flagged all nine submodules as having uncommitted changes (which fails the push). The submodule checks now strip `GIT_DIR` and inspect the submodule's own checkout.
- **Trackpad cursor speed is adjustable (#696).** While trackpad mode is on, a speed button next to the input-mode toggle opens a 0.2×–3× slider for how far the cursor travels per finger distance. Same multiplier for VNC and RDP, kept in float space so slow fine-positioning drags don't lose movement to rounding.

## v5.89.38

- **Every terminal renders its text again after 5.89.37 (#721, thanks DragonXen).** The ambiguous-width change (#719) left `mk_wcwidth`, the function that returns a character's column width, without a return statement on its normal path; the compiler gave back whatever happened to sit in the return register (0 in practice), so every printable character was measured zero cells wide: the cursor never advanced and every terminal, SSH included, drew only a cursor on a blank screen. The width tail is restored. While fixing it, the new CJK variant was found not to consult its ambiguous-width table at all (the #719 setting changed nothing in 5.89.37); the lookup is added, and with the setting on, ambiguous characters such as `→` and box-drawing pieces are now actually 2 cells wide.

## v5.89.37

- **East Asian ambiguous-width characters can be drawn double-width (#719, thanks the reporter).** Geometric and other ambiguous-width symbols overlapped neighbouring glyphs when a CJK font (e.g. Sarasa Mono) advanced them two cells while the terminal reserved one. A new terminal setting, East Asian ambiguous width, renders those characters two cells wide to match such fonts.
- **Cancelling a UML desktop start mid-boot releases the guest (#686).** A start cancelled while the User-Mode Linux guest was booting left it running and holding the rootfs lock, so the next boot panicked. The cancelled start now tears the guest down before returning.
- **Re-authenticating an rclone remote no longer races the sign-in port (#697, thanks UlyssesZh).** After a sign-in was stopped, the next attempt could fail because the loopback redirect port was still in TIME_WAIT; the flow now waits for the port to free before binding. A re-auth whose remote could not be removed now aborts with an error instead of continuing against a half-torn-down remote.
- **Tailscale peer discovery can be turned off (#654).** A new setting stops Haven reading the Tailscale peer list over the local API during network scans. It is on by default; turning it off does not affect Tailscale itself.
- **Debian 13 (Trixie) and Debian 12 (Bookworm) `apt`, `sudo`, `su`, and locale fixes (#721, thanks NAZY-OS).** `ProotManager.extractTarball` now parses POSIX PAX extended headers (`typeFlag == 'x'` / `'g'`) before directory-name normalization and consumes payload bytes on skipped entries; previously a PAX extended header in `debian-trixie` whose 100-byte ustar name ended on `/` (`.../PaxHeaders/`) was mistaken for a directory entry and desynchronized the tar stream before `/usr/share/dpkg/cputable` was extracted. Truncated APT installs missing `/usr/share/dpkg/cputable` are now detected as incomplete so they re-extract cleanly. In `libproot.so` (`fake_id0`), `getresuid`/`getresgid` now write full 32-bit `uid_t`/`gid_t` values instead of 16-bit halves (which left upper UID bits intact on Android profiles with UID >= 65536 and broke `/usr/lib/apt/methods/http` privilege drop with `Could not switch saved set-user-ID`), and `socket(AF_NETLINK, ..., NETLINK_AUDIT)` returns `-EPROTONOSUPPORT` so `sudo` does not fail with `unable to send audit message: Operation not permitted`. Guest user provisioning also configures `/etc/apt/apt.conf.d/99haven-nosandbox`, enables passwordless `su` via `/etc/pam.d/su` and `/etc/shadow`, and falls back to `C.UTF-8` until `en_US.UTF-8` is generated.
- **Toolbar Paste button moved away from Tab and wired in VNC (#720, thanks 1043509986).** `PASTE` in `ToolbarKey.DEFAULT_ROW1` is now separated from `TAB_KEY` (`Tab`, `/`, `Text input`, `Paste`) to prevent accidental pastes when tapping `Tab`, and the `Paste` key on the VNC key bar now pastes the Android clipboard.
- **Fast UML-backed single-app Cage windows and simplified Desktop Manage screen.** Single-app windows launched from the App Library now run inside the persistent User-Mode Linux (`uml`) guest (`cage -s -- <app>` + `wayvnc`), reusing the warm kernel and shared `/var/cache/apk` across app windows, while the Desktop Manage tab combines status and primary actions into a single top card.

## v5.89.35

- **Arch Linux x86_64 emulated desktops install, uninstall, and keep their panels (#718, thanks NAZY-OS).** Adding a foreign-arch catalog distro (`archlinux-x86_64`, `void-x86_64`) now strips the tarball's top-level directory (`stripComponents = 1`) and runs the distro's post-extract setup (`pacman -Syu` and `locale-gen`) and baseline packages, preventing `libgcc`/`libstdc++` file conflicts when installing a desktop; `Pacman.looksLikeStaleDb` also catches file conflicts for existing un-upgraded rootfses. Uninstalling a desktop on Arch now uses `pacman -Rsu --noconfirm` so shared base dependencies (`dbus`, `xfconf`) do not abort removal, and writes an empty `root/.haven-desktop` marker instead of deleting the file and falling back to `usr/bin/xterm` probing. On launch, X11 desktops fall back to `dbus-launch --sh-syntax` when `--exit-with-x11` is disabled at compile time (Arch's `dbus` package) and set `GLYCIN_DISABLE_SANDBOX=i-know-the-risks` so `gdk-pixbuf2` 2.44+'s `glycin` image loader does not abort `xfce4-panel` and `xfdesktop` by spawning `bwrap` inside PRoot.
- **VNC desktops support two-way clipboard copy and paste (#718).** Local X11 desktops now start `vncconfig -nowin` alongside `Xvnc` to bridge X11 clipboard selections with RFB `ServerCutText`/`ClientCutText`, incoming remote clipboard updates copy to the Android clipboard, and the VNC viewer toolbar and fullscreen menu include a Paste button to send the Android clipboard to the desktop.
- **Local Linux shells and desktops can run as a non-root user with sudo (#718).** Desktop → Manage → Options & mounts adds a Guest user setting: setting a username provisions `/home/<user>` (uid 1000) with passwordless `sudo` in `/etc/sudoers.d/<user>` and launches local shells and X11 desktops under PRoot `-i 1000:1000` (`sudo` is now included in baseline packages for Arch, Debian, and Ubuntu).

## v5.89.34

- **The cursor stays on the prompt when the keyboard hides and shows.** When the terminal grew in height and pulled lines back out of scrollback to fill the top of the screen, the screen buffer shifted down without advancing the cursor's row to match, leaving the cursor stranded above the prompt and subsequent typing overwriting earlier lines (#712).
- **Switching tabs or rotating no longer scrambles another tab's grid or drops the keyboard.** Resizing the active tab broadcast its grid size to every open tab, even when the active tab was in a full-screen app (like `tmux` or `vim`) shrunk by the keyboard and the other tabs were in the primary shell (#713). Switching tabs also forced the keyboard closed and reopened it, causing an extra shrink-grow resize cycle (#714), and rotating or switching to a tab that mounted with the keyboard already open could pin its primary-screen height to the keyboard-shrunk size (#715). Each tab now resizes only its own session, keeps the keyboard open across tab switches, and resets its height ceiling on rotation and tab switches.
- **Long-press word selection selects the word you touched, including in scrollback.** Starting a word selection passed already-shifted coordinates back into the scrollback adjuster and double-shifted the row, while slight finger movement during a handle drag could fire the tap handler and clear the selection (#716). The toolbar's word expansion also read from the live bottom screen instead of the scrolled viewport (#716). Word selection now stays on the touched line and expands from the visible scrollback row.
- **Scrolling back stays pinned while output streams past the scrollback limit.** Once scrollback reached its row limit, each new line evicted the oldest one while keeping the total count constant, so the scrolled viewport drifted down by a line on every new line of output; dragging while an animation streamed could also snap the view back to the bottom (#717, upstream PR connectbot/termlib#381).
- **Kitty inline images leave the cursor on the last row of the image.** Placing a multi-row Kitty image advanced the cursor one extra row below the image instead of onto its final row, which shifted following text and scrolled the screen early when an image reached the bottom row (aligns with `tmux` PR #5445; upstream PR connectbot/termlib#380).

## v5.89.33

- **The experimental SSH engine no longer drops command output.** A profile opted into the experimental engine (the `HavenSshEngine sshlib` option) could lose a command's output — particularly stderr — when the remote closed the channel, because output still buffered at that moment was discarded. The engine is now on sshlib 0.5.1, which preserves buffered output through teardown (#692).

## v5.89.32

- **Google Drive and other OAuth sign-ins work on a second attempt.** Authenticating an rclone remote (Google Drive, and any provider using the browser sign-in) binds a loopback server on the fixed redirect port, which was only released when the sign-in call finished. Cancelling or timing out a sign-in left that server bound, so the next attempt either attached to the stale, already-authenticated one or failed with a port conflict. The active flow is now stopped on cancel, on timeout, and before a new flow starts, freeing the port between attempts (#697, thanks UlyssesZh).

## v5.89.31

- **Connecting through a tailnet no longer stalls on an unreachable address.** When a hostname resolved to several addresses over the tailnet, Haven dialled only the first; if that one was black-holed the connection hung instead of trying the others. Every resolved address is now tried in turn, each with its own share of the timeout, so a dead address is given up on in time to reach a live one (#691).

## v5.89.30

- **Coloured prompts with Nerd Font icons no longer paint a stray character.** A prompt or command output carrying an icon above U+FFFF (many Nerd Font / Powerline glyphs) could show one extra character after it — the terminal read one cell past the end of the styled run and painted whatever the previous run had left in the reused buffer. The run length is now counted in screen columns rather than UTF-16 code units, which also fixes double-width characters being under-counted (#693).
- **Dictate uses your default speech app.** The Dictate key always popped the app picker, even when a default voice-input app was set, because it forced the chooser. It now launches the recognizer directly: with one installed it opens straight away, and with several the OS "Just once / Always" choice is remembered instead of asking on every tap (#694).

## v5.89.29

- **Tunnels to hosts on a Tailscale console nameserver connect.** A Tailscale connection to a hostname served by a global or split nameserver configured in the Tailscale admin console failed with "no such host" before dialling — the console's nameserver is only reachable through the tailnet, but the dial path looked the name up with the phone's own DNS. Hostnames are now resolved through the tailnet's resolver first, falling back to the previous lookup for anything it doesn't serve, so MagicDNS names, IP addresses and public hosts are unchanged (#691).

## v5.89.28

- **The preview SSH engine keeps command output again.** The experimental second SSH engine (Settings → SSH engine) could lose a command's stderr when the server closed the channel quickly — the output-loss regression that sshlib 0.4.2 had fixed came back in 0.5.0. The engine is pinned back to 0.4.2 until upstream resolves it (#692).

## v5.89.27

- **A jump server behind Tailscale or WireGuard connects.** A profile that reaches its jump host over a Route-through tunnel failed to connect, while connecting to that same jump profile directly worked. The direct path resolves the profile's tunnel before dialling; the jump leg dialled with no proxy at all, so a jump server reachable only over the tailnet was never routed through it. The jump leg now uses the jump profile's tunnel, and auto-reconnect re-resolves it the same way (#690).

## v5.89.26

- **Rotating back no longer strands a duplicate prompt at the top row.** With the soft keyboard up, rotating portrait → landscape → portrait measured the window at its full height for one frame — the new configuration's height arrived before the keyboard's inset re-dispatched — so the terminal briefly resized to a phantom row count (40 rows where the settled grid is 23). The server repainted its prompt for that oversized grid, and the later shrink left the repaint pinned to the top row above the real prompt. The phantom grow is now held back until the inset re-arrives; a genuine keyboard hide still resizes immediately (#687).

## v5.89.25

- **Fixed a crash on launch.** v5.89.24 could crash on startup with a null-pointer exception while building the terminal screen's view model. The lock added to serialise the session reconcile was declared after the block that starts the session watchers, and the first watcher fires while the view model is still being constructed — before the lock exists. The lock is now declared before the watchers start (#688).

## v5.89.24

- **UML desktops start reliably.** A run of fixes to the UML guest desktop path, each from a device run that got further than the last: the guest's `/host` share is now mounted by the app before the desktop recipe runs (busybox init runs the inittab mount line without a shell, so its `&&`/`||` chain never fired and the recipe was never visible); the console-prompt wait strips ANSI before matching (busybox ash trails its prompt with an unanswered cursor query, so the wait never saw a prompt); the window manager is waited for before `xterm` launches (it mapped before openbox grabbed the WM, giving a black screen with a live cursor); Xvnc now fails fast with its log tail when it dies, and clears a stale display lock left by a torn-down run; sway gets a config without Xwayland (the guest has no Xwayland binary, so sway's default aborted); and wayvnc gets its address and port as separate arguments (it took them positionally and died resolving the combined string). A failed start also no longer leaves the guest holding the shared rootfs lock, which had made the next start panic in the guest kernel until the app was restarted (#686).
- **Desktop tab leads with one Start.** The screen opened on the proot section with the fast UML path as a footnote. A card at the top now starts whichever backend you last chose, names it on the button (Start · Quick (UML) / Start · Full (proot)), offers a one-line switch to the other, and lists running desktops from either backend with Stop. First run defaults to Quick when the UML payload is present.
- **Typing into a VNC desktop keeps every character.** Input dropped and repeated characters and could leave a dangling Shift on the wire: the hidden text field was reset to a sentinel after each commit, so the next commit's delta was computed against the sentinel instead of the text the IME held, slicing a growing buffer at a fixed offset. The field now mirrors the IME and the delta is a prefix/suffix diff, so append, backspace, autocorrect and mid-string edits all yield the exact change; commits are serialised so two shift sequences can no longer interleave.
- **A second Reticulum session gets its tab.** Connecting a second session counted it in the notification but never opened a tab, and every later sync logged it as connected-but-not-ready. The tab sync read the session list, then suspended to fetch per-session settings, and the session collectors could fire a second pass across that gap; a pass whose snapshot predated the new session resumed and deleted the tab a concurrent pass had just created. The reconcile now runs under a lock so a pass can never act on a stale snapshot (#601).
- **Screen-reader overlay no longer crashes on wide text.** The accessibility overlay sliced semantic ranges as UTF-16 offsets into the line text, so a line with wide or combining characters mis-sliced and a stale or out-of-range segment could crash it. Ranges are now bounded by cell columns.

## v5.89.23

- **UML desktops on the Manage screen.** The UML guest mirrors the proot desktop stack: Desktop → Manage has a UML section with Install/Start rows for X11 and Wayland. Install boots the guest headlessly and installs its recipe (X11: Xvnc, openbox, xterm; Wayland: sway, wayvnc, foot); Start boots the guest with the display on a passthrough port and opens a normal VNC tab at 127.0.0.1:<port>; Stop powers the guest down. Ports are sticky per kind and come out of the same pool as the proot desktops', so they can't collide.

## v5.89.22

- **Reticulum TCP reconnect stays live.** A dropped TCP session reconnected on the app's retry loop, but the reconnected interface came online without its read loop: the session looked connected, no inbound data arrived, and nothing said why — it stayed deaf until the interface was re-added by hand. The upstream reticulum-kt fix is merged with the fork's backoff kept: the read loop is started with the reconnected interface, and leaked interface resources are reaped as interfaces churn. Device-tested with a real server kill: the app reconnected on its own, made a fresh session link, and a shell round trip worked over the new socket.
- **GPS logging no longer crashes on Android 8/9.** The GNSS measurement recording path called GnssClock.getElapsedRealtimeNanos, an API 29 call, behind a guard the OS doesn't check — an Android 8 or 9 device taking GPS logs threw in the measurement callback. The call is now properly version-gated and falls back to the system clock.

## v5.89.21

- **Huawei devices keep the normal keyboard in the terminal.** The default keyboard recipe includes the visible-password input hint, and Huawei's system IME (both the Android and HarmonyOS builds) answers that hint by forcing its locked minimal keypad, with no IME switch and no CJK input (#684). On Huawei devices the default now drops only that hint, so the ordinary keyboard comes back. One trade-off: Gboard's silent autocorrect can apply again there; Raw mode and Custom mode remain ways to steer this per device.
- **Terminal tools over MCP tell a stale session id from a dead tab.** When a session reconnects its ids churn, and tools reading scrollback or driving the terminal used to answer "open a terminal tab on this session", sending the agent in circles under a dead id. They now say the id is gone and point at list_sessions for fresh ids.

## v5.89.20

- **Renaming an attached session explains itself.** Long-press rename on an attached tmux session used to return silently when the session record was gone, its cached name was unset, or the profile had no rename template; the dialog appeared to do nothing. Each guard now reports what failed.
- **The rename dialog refuses a name tmux already has.** The label is sanitized before it reaches tmux, so a name like "my.session" arrives as "my-session" and can collide with an existing session. The dialog checks the sanitized name against the server's session list and blocks the rename instead of letting tmux reject it.

## v5.89.19

- **Chat and model profiles report their connection state.** A profile for an OpenAI-compatible server never showed as connected: no status dot, tapping the row dropped you at the password prompt instead of the chat, and Disconnect never appeared. Their sessions now count like any other transport, so the row shows status and Disconnect while a chat is open.
- **A queued post-login command submits on Windows.** The command was sent with LF, which a Windows console pty doesn't take as Enter — it sat unsubmitted until you pressed Enter yourself. It now sends CR, the byte a real Enter press produces; POSIX shells fold it back to a newline, so they behave as before. (#680)
- **The terminal identifies itself to programs that ask.** The terminal now answers the XTVERSION query with Haven's version (for example Haven(5.89.19)), so tmux and similar programs can name-match the outer terminal.
- **Terminal fix.** An Alt chord on a non-ASCII keyboard layout was written as two separate chunks, which let a program at the other end see a lone Escape followed by the character; the chord is now delivered in one write.
- **Dependency updates.** sshlib 0.5.0; Tailscale 1.104.0 in the rclone bridge; wrapper-validation action 6.4.0.

## v5.89.18

- **A setting to keep the soft keyboard down when a terminal opens.** By default a terminal still raises the keyboard as soon as it opens; turning the new setting off leaves it hidden until you tap the input area or the keyboard key. (#675)

## v5.89.17

- **Inline images in the terminal.** SSH programs that speak the Kitty or iTerm2 graphics protocol — image viewers, chart tools, preview generators — can now display raster images inline where the cursor is. Each image asks first: a consent dialog with Deny, Allow, and an always-allow latch for the session. Terminal settings carry the policy (Off / Ask / Always, Ask by default), and it is readable and writable over MCP as `terminal_inline_images`. (#583)
- **Dependency updates.** Tailscale 1.102.5 in the rclone bridge; uniffi 0.32.2 and smallvec 1.16.2 in the RDP native code.

## v5.89.16

- **Saved tunnel configs are editable.** Until now the Tunnels screen could only add or delete a row (#666). Rows now carry an Edit affordance that reopens the add dialog with the stored fields filled in — the tunnel type is locked once set, and saving overwrites the row in place, keeping its id, type and creation date.
- **An unanswered consent prompt reports "denied" again.** A race between the consent manager's own timeout and the transport wrapper below it could report the internal "timed out" error (-32012) and skip the DENIED audit row when the system was slow to schedule the manager's timer. The manager now owns the whole wait budget, so an unanswered prompt always returns -32000 with its audit row, and the on-device prompt window is back to the full 55s instead of 49.5s.
- **Direct SSH connections run on sshd 2.20.0.** Dependency update; the exec, port-forward, shell and SFTP contract suites were re-run against it.

## v5.89.15

- **Shift+arrows and the other shifted toolbar keys work.** The keyboard toolbar's Shift only reached Tab: the arrows, Home/End, PgUp/PgDn and the rest went out with their modifier bits zeroed, so Shift+Left sent a plain left arrow and apps like Codex ran their own shortcut instead (#665). Every key the toolbar dispatches now carries Shift, which stays on until you tap it off again, the way the letter keys behave.
- **Mosh rebinds no longer throw "recvfrom failed: EBADF"** (#421). The rebind's old socket is retired instead of being closed under an in-flight receive; it closes at the next receive instruction, when the receive side is provably out of it.
- **Agent terminal shells survive tab teardown** (#555). A teardown that left the process alive now re-adopts the shell cleanly instead of failing with "No registered terminal tab" while the PTY, input path and scrollback were all still there.
- **Tool schemas are accepted by strict OpenAI-compatible providers** (#664). Three array parameters declared no element type, and providers that reject the whole toolset on that (Groq) made every Haven tool unusable; they now declare their items.
- **Text selection holds up under finger wobble and stays inside the viewport.** Upstream's wobble and edge-handling selection fixes are in, and the selection pill row clamps by its full width and vertically within the screen (#661).

## v5.89.14

- **Terminal macros in the long-press selection menu.** Selecting text by long-press now shows a Macros button next to Copy, Paste and Open (#661). It opens the snippet library the keyboard toolbar edits and sends the tapped snippet to the session as keystrokes — snippets with a trailing Enter execute, the rest land at the prompt unexecuted.

## v5.89.13

- **The tab bar works past three tabs.** On a narrow screen, a fourth tab collapsed the strip into a horizontal scroller where one long title could fill the whole bar and nothing scrolled to the selected tab — closing a tab made the others reappear. Past three tabs the strip is now a single chip for the active tab that opens a dropdown listing every tab; the active row is set in bold and carries a close button, and long-pressing the chip still opens the per-tab actions menu.

## v5.89.12

- **Paste suggestions in the keyboard reach the terminal.** IMEs that offer paste through the input connection's context-menu actions (GBoard's paste suggestion strip) had those actions silently dropped. Paste and paste-as-plain-text now run the same paste handler the terminal's context menu uses.
- **psmux joins the session managers.** Saved psmux connections get the same auto-attach, session list, kill and rename handling as tmux/screen/Herdr (#658, thanks @Bearmancer). The feature docs list which session managers are covered and note that on a stock Windows OpenSSH host the default shell is cmd or PowerShell, so POSIX-shell session managers only apply where a POSIX sh is the configured login shell.

## v5.89.11

- **The cursor stays where the program put it when the terminal grows.** A rows-only resize that popped scrollback lines back onto the screen walked the cursor down with the restored history, so a cursor-tracking TUI (opencode) repainted rows away from where its model held the cursor and stranded a stale frame block mid-screen. The cursor now ends on the cell the program believes it is on, with or without scrollback.
- **Keyboard toggles on the guest console repaint cleanly.** A rows-only grow no longer backfills from scrollback on the guest console: opencode's line-diff renderer skips lines the backfill reflows under it, so popped history showed up as stray blocks. The grow anchors at the top and the app's own resize repaint fills the blank rows.

## v5.89.10

- **Enter works in the guest agent TUI, and ctrl-c no longer kills the guest.** The guest console's host-side pty ran in cooked mode, so the terminal's carriage return was translated into a newline before the TUI ever saw it (Enter inserted a line break instead of submitting), and ctrl-c was delivered as SIGINT to the guest kernel process itself, killing the guest. The guest console pty is now raw (local shells keep their cooked mode) and the launcher sets raw tty on the guest side too. Guest rootfs bumped to uml-transport `uml-guest-8`.
- **The guest's share folder mounts on every boot again.** The rootfs's init table mounted `/host` at sysinit with stderr discarded, and the mount silently failed there on every boot (the same command run by hand succeeds) — guests came up with an empty `/host`, so the endpoint backup couldn't be restored after a re-stage. The discard is gone and a failed mount now prints `HOSTFSFAIL` on the console (uml-guest-8).
- **The guest agent survives long sessions.** A session mid-task grew past the 1 GB memory cap and the kernel OOM-killed opencode (device, 2026-09-20). The cap is now 2 GB; UML only touches pages the guest actually uses, so an idle guest costs the same as before.
- **A terminal the agent opened keeps its alt-screen state when it becomes a tab.** Sessions claimed by the agent before a tab existed were adopted with the alternate-screen and application-cursor modes hardcoded off, so a full-screen program's (vim, less) swipe gestures misrouted and stale scrollback could paint over the live screen. The session registry now carries the live mode flows and adopting tabs consume them.
- **The guest agent TUI starts reliably.** The rootfs image grew to 1 GiB (512 MiB filled up and broke the TUI's graphics library load) and ships that library preplaced; the guest's DHCP bring-up step was restored after the guest-5/6 rebase dropped it, so guests boot with a route again; and the console prints a note while the TUI's first frame loads.
- **The agent endpoint survives a rootfs update.** After the first-run prompt the endpoint file is backed up to the share (in-guest, values never cross the console) and restored after a re-stage, so re-staging no longer re-asks for the key. Existing goose-format share backups are migrated too.
- **Escape hatch when the TUI owns the console.** Creating `agent-shell` in the guest's share folder (Files → uml share) drops the next boot to a login shell instead of the agent.
- **The guest agent's first-run prompt no longer crash-loops on model ids with spaces.** The one-time endpoint prompt on a fresh guest saved the model id unquoted, so an id like "Qwen 3.8 Max" failed to source, the launcher died on the missing variable, and init respawned it into a loop that ended the guest. Values are now written single-quoted, and a malformed endpoint.env (hand-edited, unquoted) is dropped and re-prompted instead of looping.
- **Mosh screens no longer freeze for seconds during scroll bursts.** When a burst of terminal output arrived as diffs built on a state the client had already passed (its acknowledgement of that state was lost), the client skipped them and sent nothing back until the next 3-second keepalive — the server spent that whole window retransmitting a diff that could never apply (#421). A skipped diff now triggers a prompt, rate-limited resend of the acknowledgement carrying the client's actual state, which is what moves the server onto the right base.

## v5.89.9

- **The guest terminal opens onto a coding agent.** UML guest profiles now boot straight into the opencode TUI instead of a bare shell. The guest rootfs ships opencode preinstalled (uml-transport `uml-guest-5`); on first run it asks once for your AI endpoint — base URL, API key and model id — on the console. The key is read with echo off and stored only in the guest's `/root/endpoint.env` (chmod 600), and handed to the agent through an environment-variable indirection, so no config file ever holds it. Quitting the TUI drops to a shell; logging out respawns the agent. `touch /root/no-agent` in the guest to skip it and get a plain login shell.
- **Guests get enough memory to run the agent.** The guest memory cap was 384 MB, fine for a shell but an out-of-memory death for any coding agent TUI (opencode needs over 512 MB to start). The cap is now 1 GB — UML only touches pages the guest actually uses, so an idle guest costs the same as before.

## v5.89.8

- **Linux guests boot again.** v5.89.7 relinked the guest kernel for the TCP stall fix and dropped a post-link step the previous kernel had: Android's app sandbox force-kills two syscalls the guest's libc issues at startup (`set_robust_list`, `rseq`), so the guest process died with signal 31 about 100 ms after launch — no console output, no network log, nothing to debug from. The shipped kernel binary is now neutered for those calls (uml-transport `uml-guest-4`), a scan gate fails any kernel that ships without the step, and a fresh guest boots on device.

## v5.89.7

- **Linux guests come up with a working network on every boot.** The guest rootfs configured its `vec0` interface with a single `ifup -a` whose errors were silenced, and on some boots its DHCP lost the race against the passthrough helper not yet accepting on the socket — the guest booted with no interface and nothing on the console saying why. A `haven-net` sysinit step now retries DHCP a few times and prints a visible warning if the interface never comes up.
- **Guest TCP no longer stalls under sustained agent load.** passt's raw-Ethernet input path could overwrite frames still queued in its packet pool; each datagram now drains into its own slot (uml-transport `uml-guest-3`). Upgrading re-stages the guest rootfs, which clears guest user data.

## v5.89.6

- **Editing a saved Cloudflare-routed connection no longer strips its Cloudflare settings.** The edit dialog pre-populated its fields once, at a moment when the saved tunnel config hadn't loaded yet, so a saved profile came back as a plain SSH profile — and saving it deleted the embedded tunnel and the captured JWT. Opening Edit and saving without re-doing the sign-in was the one-way trip to a broken profile. The fields now apply the saved tunnel when its load completes (#643).
- **Cloudflare sign-in starts from a clean session.** Each sign-in now clears every cookie the WebView holds for both the app hostname and the team domain, not just the app domain's `CF_Authorization` — stale team-domain sessions were surfacing Cloudflare's "Invalid login session" interstitial on repeat sign-ins and made users tap through a recovery link (#643).

## v5.89.5

- **Play in Browser: fixed files that would not stream.** A stream that ends early — seeking a non-faststart MP4 to its trailing moov atom does exactly this — left its queued SFTP responses and a dead read-side thread on the shared control channel, so every later request on that channel returned zero bytes and the player gave up with "moov not found". Each openInputStream stream now runs on its own SFTP channel, retired on close.
- Failed HLS transcodes are now written to the connection log (a failed job previously left nothing to read there), and SFTP stream failures name the exception class — jsch throws `SftpException("")` on a desynced channel, which logged as an empty message.

## v5.89.4

- **Cloudflare Access sign-in: the v5.89.2 fix for self-hosted applications never actually ran.** The probe that fetches the login redirect from the Access edge does blocking network I/O, and it was called from the sign-in screen's main-thread scope — Android killed it and the code swallowed the failure, so sign-in silently fell back to the constructed login URL and self-hosted apps kept showing "Unable to find your Access application" (#643). The probe now runs on a worker thread, and a probe that finds nothing is logged instead of swallowed.

## v5.89.3

- The Connections screen's peer-discovery scan no longer probes Tailscale's LocalAPI (`100.100.100.100`) when the Tailscale app isn't installed. That address only exists on the app's own TUN interface, so without it installed every scan fired a doomed connect attempt that firewall apps reported as Haven phoning out (#654). With Tailscale installed, discovery works exactly as before.

## v5.89.2

- **Cloudflare Access sign-in now works with self-hosted applications (#643).** Haven asked the Access edge for a login page it constructed itself, but the pair of values naming *which* Access application protects a hostname exists only in the redirect the edge hands back, so self-hosted apps answered "Unable to find your Access application" while the same hostname loaded fine in a browser. Sign-in now requests the protected hostname directly, redirects off, and loads the redirect target the edge returns — the way a browser does. A redirect that has already bounced to the identity provider, or anything not an http(s) login URL, is refused rather than handed to a WebView holding your cookies; anything unusable falls back to the old constructed URL.

- **SSH keys can be generated again after an install-channel switch (#655).** Switching between F-Droid and a GitHub release changes the APK signature, and Android throws away the Keystore entries belonging to the old one. Stored SSH keys become undecryptable, which is expected and unrecoverable — but generating a *new* key failed too, because generation writes through the same dead master key. Settings now detects the dead keyset and offers a repair (only on a permanent failure — a transient one, like a locked device, still means your keys are recoverable). The repair dialog says plainly that stored keys must be imported or generated again.

- Dependency updates: Kotlin 2.4.20, Compose BOM 2026.09.00, navigation-compose 2.10.1, Go `x/crypto` 0.57.0, Tailscale 1.102.4, and rustls 0.23.44 / smallvec 1.16.1 / uniffi 0.32.1 in the RDP native build.

## v5.89.1

- Fixed attaching from a local shell tab. Take photo or Send file from a local tab dead-ended: the Files tab pre-selected the device's own filesystem as the destination, which can't accept uploads, so no destination was offered and no path was pasted. The pick banner now lands on the first connected remote instead, and the upload rides the active protocol as usual — SFTP for a connected SSH host.

## v5.89.0

- **AI chat routes through SSH and Reticulum.** An OPENAI profile gains an AI-route setting next to its endpoint: Direct (default), Via SSH, or Via Reticulum. Via SSH opens a local port forward through a connected SSH carrier profile — jump-host auth and prompts included — and the chat's HTTP dials the loopback forward while URL rewriting stays off, so TLS hostname verification still runs against the real endpoint name. Via Reticulum forwards over a connected Reticulum carrier the same way; the carrier must already be connected (a forward-only consumer can't keep the RNS stack alive by itself). A route and tunnel/proxy routing are mutually exclusive — setting one clears the other. The route is torn down on every disconnect path: disconnecting the endpoint closes its forward, and a carrier dying fails the endpoint's sessions and drops the forward, so the next send refuses until a fresh connect rather than silently bypassing the route.

- **Chat images from the Files tab.** The chat attach sheet gains a Files option alongside gallery and camera: pick a file from any Files-tab backend to attach. Files above 20 MiB are rejected with the size shown; the pick banner has a Cancel, and cancelling leaves no staged attachment.

- **Take photo from the terminal attach sheet.** The terminal paperclip sheet gains a Take photo option next to send-file and the scanner entries: the capture rides the existing send-file path, uploading through the Files tab and inserting the remote path at the cursor.

## v5.88.0

- **AI chat.** New chat screen for AI models, over OpenAI-compatible endpoints (llama-server, vLLM, CLIProxyAPI), Ollama's native API, the Anthropic Messages API, or Gemini — selected per profile and verified against the server's model list on connect. Endpoints ride the same per-profile routing as every other transport (WireGuard, Tailscale, SOCKS/HTTP proxies); API keys are stored encrypted at rest; plain-HTTP `http://` LAN endpoints are now reachable by explicit choice. Attach up to 4 images per message from gallery or camera for vision models; long-press a message to copy its text or image to the system clipboard, one-tap copy of the newest assistant reply, and a composer paste button when the clipboard holds an image. Transcripts are ephemeral by default; a save toggle persists the conversation (including attachments) to the app database encrypted at rest, and turning it off deletes the rows. MCP: `create_connection`/`update_connection` gain `connectionType=OPENAI` with a `protocol` field and `openaiPathPrefix`, and new `openai_list_models` / `openai_chat` tools run completions without the screen.

## v5.87.86

- **USB card rescue console (live route)**. A failing SD card can now be rescued in seconds instead of minutes: Desktop tab → Manage → "Open USB card directly (rescue console)". The card's raw sectors are served over NBD to the Linux guest, which attaches it as `/dev/nbd0` and prints the `ddrescue`/`mdir` command lines — the VM route stays for file browsing. Read-only by default; rescued images are written to Haven's `uml/share` app folder via the guest's new hostfs share. The guest rootfs image gains ddrescue, nbd-client, mtools, e2fsprogs and util-linux (same 512 MB image, one re-unpack on update, tracked by a version marker). MCP: `open_usb_drive` gains `route:"guest"`, `list_usb_drives` reports `live[]`, `close_usb_drive` takes `kind`.

- Mosh sessions that die on their own now write their transport trace into the connection log. The in-memory trace was only captured on a manual disconnect, so after an auto-recovery the log showed just the healthy replacement session and the freeze window was lost (#421).

## v5.87.85

- Fixed the app closing when opened from the launcher right after using Disconnect All in the connection notification (#640). Disconnect All is meant to close Haven itself at disconnect time, but on devices that silently block the service's background launch the pending exit flag survived, and the next launcher open was finished immediately. Only the service's own launch can exit the app now; a plain open clears the flag instead.

## v5.87.84

- Fixed terminal Copy producing text the user never selected when the viewport was scrolled back into scrollback (#639). The smart-copy heuristics read only the visible screen while the selection resolved against scrollback rows, so a scrolled-back selection could pick up border stripping or URL rebuilding from lines it did not cover. A scrolled-back selection now uses its exact text.

## v5.87.83

- Fixed terminal Copy replacing the selection with surrounding TUI content (#639). The smart-copy panel detection matched any multi-row selection inside a full-screen TUI such as zellij, whose pane borders sit at the same column of every row, and copied whole rows between the borders instead of the highlighted text. Border stripping now applies only when the selection itself crosses a border column, and the border character is excluded when the selection starts on one.

- Fixed the terminal Copy button overwriting the clipboard with an empty clip when the selected rows had scrolled out of the snapshot between the long-press and the tap.

## v5.87.82

- Fixed NetBird tunnels failing to start with `socket protection function not set` (#637). 5.87.81 fixed the WireGuard half of this; the NetBird tunnel type introduced in 5.87.80 hit the same error from its own socket-protection hook, and an embedded NetBird client has no VpnService to satisfy it. NetBird now runs in netstack mode, which makes that hook unnecessary.

## v5.87.81

- Fixed WireGuard tunnels failing to start in v5.87.80 with `socket protection function not set` (#637). The NetBird integration registers an Android socket-protection hook that was also applied to the WireGuard tunnel's UDP binds, and no protect function exists for Haven's userspace tunnels; the WireGuard tunnel start now clears the shared hook list before binding.

## v5.87.80

- A new GUEST connection type boots a real Linux kernel on the device (UML, arm64 full flavour).

- NetBird is a new tunnel type, added with a setup key like Tailscale's auth key (#492).

- Fixed a rootfs import that aborted when the tarball names directories like `dir/.` (#546).

- **The Linux guest transport** (#uml). A GUEST connection runs a whole Linux kernel as one of Haven's own processes — user-mode Linux — with its own root filesystem and network. The connection editor needs nothing but a name; the kernel args are fixed. The rootfs image (~512 MB unpacked) is staged to app storage on first connect, with a free-space check. Networking goes through passt in app context, so no root or VPN permission is involved. Closing the tab sends `poweroff` and waits up to 5 s before killing, so the ext4 image gets a clean unmount. arm64 full-flavour builds only: the payload is four native files (~13 MB in the APK after the kernel's debug-symbol strip) and the picker drops GUEST when any of them is missing.

- **NetBird tunnels** (#492). The tunnels screen gains NetBird as a third standalone backend, next to WireGuard and Tailscale. Add one with a setup key from the NetBird dashboard; an optional management URL selects a self-hosted management service instead of the hosted one. The netstack runs in Haven's own process (the same gomobile bridge that carries WireGuard and tsnet), so no VPN permission and no second app is involved. Connection profiles route through it like any other tunnel.

- **Fixed a rootfs import that aborted on `dir/.` tar entries** (#546). Some rootfs producers write directory entries with a trailing `/.` instead of a trailing slash, sometimes with a plain regular-file typeflag. The extractor wrote through that name, the OS resolved it to the existing directory, and the import died with EISDIR part-way through. Entry names are now normalized before use: a trailing `/` or `/.` marks the entry as a directory, and such an entry extracts as a plain directory.

## v5.87.79

- A connection can pin its outgoing SSH socket to a local address, like ssh -b (#636).

- Fixed a gap in the extended keyboard toolbar's second row (#628).

- **Connections can bind the outgoing SSH socket to a local address** (#636). The SSH edit dialog gains an optional "Bind address" field: set it and Haven dials the server from that local interface or IP instead of letting the OS choose, the same role ssh -b plays on the command line. Useful on multi-homed hosts and with source-address firewalls. A bind address and a jump site are mutually exclusive — the dialog keeps them apart.

- **Fixed a gap in the extended keyboard toolbar's second row** (#628). The v5.87.78 unpinning of the toolbar placed a left-side Desktop key beside the keyboard toggle, which grew that row by a column and left empty cells under the second row whenever the rows held unequal numbers of keys. The Desktop key now shares the keyboard toggle's column in the opposite row and takes no extra cell, so both rows stay paired.

## v5.87.78

- Six new terminal color schemes (#627).

- The keyboard toolbar no longer leaves a dead cell where the Desktop key was hidden (#628).

- Navigation-bar tabs are configurable per tab: reorder them and choose Auto, Show or Hide (#629).

- **Six new terminal color schemes** (#627). The terminal color picker gains six schemes; persistence is by name, so saved selections survive the addition unchanged.

- **The keyboard toolbar's fixed keys are unpinned** (#628). The keyboard toggle and the auto-shown Desktop (VNC/RDP) key were pinned to a fixed column: hiding the Desktop key left an empty dead cell under the keyboard toggle, and the keyboard key could not be moved. Both are now ordinary toolbar items, and a Desktop key placed on the left now sits beside the keyboard in the top row instead of at the bottom of the first column.

- **Navigation-bar tabs are configurable per tab** (#629). The bottom navigation bar was already reorderable; each tab now also has an Auto / Show / Hide choice, replacing the single show-all-tabs switch. Auto keeps the default behaviour, Show pins a tab on even when empty, Hide removes it. An existing show-all-tabs preference carries over as Show on every tab.
## v5.87.77

- A USB drive Android can mount opens in the Files tab instead of booting a VM (#603).

- A preference keeps session names on tabs when a multiplexer sets its own title (#625).

- **USB drives now offer a mount route before the VM boots** (#603). Opening a USB drive used to commit to a minutes-long QEMU boot before anything was known about the drive. Android mounts vfat/exFAT sticks itself, so there is often nothing to boot: when Haven recognises the Android mount for the drive, a picker offers Browse directly (Files tab, no VM) or Open in Linux VM (for ext4/GPT/LUKS and anything Android can't mount). Drives Android can't claim keep the VM-only flow, with a note on why the VM exists. `open_usb_drive` gains `route=vm|android|auto` (`vm` stays the default, so existing automation is unchanged) and `list_usb_drives` reports the Android mount per drive.

- **A new preference, "Prefer session names in tab titles", controls whether program titles override session names on tabs** (#625). Tabs attached to tmux/zellij/screen/byobu keep their session name in the tab strip instead of letting a program's OSC 0/2 title paint over a Rename. On by default — it only ever bites on multiplexer tabs; tabs without a multiplexer name (plain SSH, local shells) keep the v5.87.76 behaviour either way.
## v5.87.76

- The terminal title a program sets shows on its session tab (#625).

- Five new MCP tool groups for the agent endpoint.

- **The terminal title a program sets now shows on its session tab** (#625). Shells and CLI agents that set the window title (OSC 0/2) drive the tab label; tabs whose program never sets one keep the session label. Fixes two layers: the emulator never captured the title at all (it matched prop 7; `VTERM_PROP_TITLE` is 4), and nothing in the tab strip read it. SSH and local tabs both pick it up; long titles ellipsize.

- **The agent endpoint gains five MCP tool groups** (senses, notifications, reflexes, cross-protocol verbs, credentials). One-shot device reads (state, sensors, location, camera frames), a notification listener ring for inbound presence, terminal scrollback search plus directory watches, workspace save/compose, and credential/age-identity/TOTP listing.
## v5.87.75

- FIDO2 keys over NFC work with the Nitrokey 3A (#623).

- Keyboard-icon behavior in VNC and RDP sessions refined (#511).

- **FIDO2-over-NFC key import now works with the Nitrokey 3A** (#623). The Nitrokey answers the applet SELECT with status word 6106 ("more data available") instead of 9000, expecting the reader to fetch the rest with GET RESPONSE. Haven treated that as a failure. SELECT now drains the chained response before deciding, so the key imports.

- **The keyboard icon in VNC and RDP sessions now enables the hardware keyboard** (#511). Follow-up to the physical-keyboard support in 5.87.74: when a physical keyboard is attached, tapping the keyboard icon routes hardware keystrokes to the guest instead of opening the on-screen IME; with no hardware keyboard it still shows the IME. Tapping the session canvas re-claims hardware-key focus.

## v5.87.74

- Herdr joins tmux, Zellij, Screen and Byobu as an SSH session manager (#615).

- Adding a distro asks before it downloads (#620).

- Physical keyboards reach VNC guests (#511).

- **Herdr is now a session manager for SSH connections** (#615, contributed by @w3lld1). Attach through Herdr the way you attach through tmux or Zellij: pick it in the profile editor and Haven lists, attaches to, and creates named Herdr sessions. Detach is prefix+q, Herdr's default prefix being ctrl+b.

- **Adding a distro now asks before it downloads** (#620). Tapping "+ Ubuntu (~400 MB)" used to start the download straight away. It confirms first, so a mis-tap on a metered connection costs nothing.

- **Physical keyboards work in VNC sessions** (#511). Keys typed on a hardware keyboard now reach the VNC guest instead of only the on-screen keyboard. The session view takes key events at the window level, mirroring the fix that landed for RDP.

- Serbian (sr) translation refresh.

## v5.87.73

- **The suggestion strip is gone from password fields on Samsung keyboards** (#614). Honeyboard kept drawing its autocorrect/suggestion bar over secure fields, where it has no business appearing. The field type now carries the signal Samsung actually honours — "this holds a free-form token, don't rewrite it" — so the strip stays away, on the secure fields and on the ones that gate autocorrect for the commit path.

## v5.87.72

- **Typed characters no longer double up in RDP sessions** (#606). Some soft keyboards (AOSP's Spanish layout among them) fire a synthetic hardware-key event alongside the text commit for the same press, so the guest received the character twice — doubled glyphs and, on the IME's flush cadence, a stream of repeats. While the soft keyboard holds focus, printable keys now go through the commit path only; arrows, F-keys, Enter, Tab and modifiers still pass through the hardware path as before.

## v5.87.71

- **Swiping between tabs works again after exiting the last terminal** (#609). With the Swipe key latched, pressing Ctrl+D to exit the final session left the latch holding the horizontal gesture on the empty Terminal page, so left/right swipes did nothing and you were stuck. The latch now owns the gesture only while a terminal tab is open; the empty page releases it to the tab switcher, and the latch stays armed for your next terminal.
- **A Dictate key that works without a mic on the keyboard** (#604). On devices whose keyboard has no dictation of its own (an e-ink reader forcing its own keyboard, or a voice IME that isn't the active one), the old Voice key could start nothing. The new key launches the system speech recognizer and sends the transcript to the active tab regardless of keyboard; the recognition service owns the microphone, so no recording permission is added to the app. The Voice lock toggle keeps its old behaviour for Gboard users.
- **The mouse cursor shows before the first move on SPICE** (#598). A SPICE guest that hadn't pushed a cursor shape yet left no pointer on screen until the first interaction, even though clicks already worked. A built-in arrow is now drawn at the tracked position until the guest's own shape arrives.
- **Serbian (sr) localization**.

## v5.87.70

- **Security keys (sk-) now work through agent forwarding** (#602). A server whose authorized_keys entry is an sk-* FIDO2 key could not be reached with "Forward authentication agent" on: the agent refused the key types it didn't recognise. Forwarded requests for security-key identities are now answered by the same on-device FIDO logic as direct connections, including the per-sign touch prompt, and an unsupported request fails cleanly instead of wedging the session.
- **A second Reticulum tab no longer ends up as a live session with no terminal** (#601). The duplicate connect succeeded but the terminal could miss its shell and never attach, leaving the notification counting a session the screen didn't show. The shell is now published before the session is marked connected, and any attach that still skips says why in the logs.
- **USB-drive VM failures now name the failed stage** (#506). "sshd never answered on 127.0.0.1:<port>" left no way to tell whether the VM's network or its SSH server was at fault. The VM retries its internal address until it has one, and the error now says "no network inside the VM", "SSH server did not start", or "port forward did not relay" instead.

## v5.87.69

- **SuperSpeed flash drives now work over OTG** (#506). A USB 3 flash drive exported to the Linux workspace was announced at the wrong speed, so the guest rejected it ("Invalid ep0 maxpacket: 9") and the drive never appeared. Haven now detects the drive's real speed from its descriptors and imports it at SuperSpeed.
- **Copying terminal text is no longer cut at pipe characters** (#581). Lines of ordinary output (file listings, paths, tables) that happened to line their | characters up in a column were mistaken for a panel border, so the copy silently stopped at those columns. Only Unicode box-drawing characters count as borders now.

## v5.87.68

- **Opening a large file from the Files tab no longer crashes Haven** (user-reported). Opening a file over 20 MB in the editor read the whole file into memory and killed the app (reproduced with a 58 MB JSON export). Oversized files are now refused before any data is read, with a message naming the file size and the limit, including when the file is opened by an agent over MCP.

## v5.87.67

- **The FIDO PIN prompt clears when a wrong PIN is retried** (#531). After the security key rejected a PIN, the dialog reopened prefilled with the rejected value, so tapping OK again just burned another attempt. Each fresh prompt now starts with an empty field.

## v5.87.66

- **Importing the same security key twice no longer creates duplicate rows** (#531). A repeated import of the same physical FIDO2 key used to mint a second saved-key entry with an identical fingerprint, so "Require PIN at sign-in" could land on the row the connection never uses and appear to do nothing. Duplicate imports are now refused, and toggling the setting on a key whose fingerprint is shared by other saved rows warns that the extra copies may be the wrong target.

## v5.87.65

- 🖱️ **SPICE relative mouse no longer lags or stalls** (#572). A fast drag produced mouse-movement deltas larger than the PS/2 protocol can carry in one packet (±127 px per axis); the excess was silently dropped, so the pointer fell behind and the motion-ack flow control stalled waiting for reports the guest never saw. Large deltas are now split into consecutive 127-px packets, the same way a physical PS/2 mouse reports one big movement.

## v5.87.64

- RDP pinch-zoom no longer shrinks the remote screen below full size (#600, reported by @ysalmon).
- A fresh SPICE session now shows a mouse pointer from the first frame instead of an invisible cursor until you move it (#598).
- Opening a Reticulum session to a destination that is already open no longer fails; the duplicate reuses the running stack (#601, reported by @Slayerx96).
- Dismissing the on-screen keyboard on the RDP screen now survives rotation.

- **RDP zoom-out shrank the screen into the letterbox** (#600, reported by @ysalmon). Below 1x the extra zoom only grows the black bars around the remote frame; it never reveals more of the screen. The pinch clamp now floors at 1x, the same floor the VNC viewer uses in cover mode.

- **SPICE showed no cursor until the guest moved the mouse** (#598). The QXL/SPICE server does not replay the guest's current cursor to a newly connected client; the first cursor shape arrives on the guest's next update. Input worked the whole time, there was just no glyph to draw. The client now draws a built-in arrow at the tracked position until the server delivers a shape; once any shape has arrived the server is authoritative and a hidden cursor stays hidden.

- **A second Reticulum tab was rejected instead of reusing the stack** (#601, reported by @Slayerx96). The duplicate connect passed blank host and port into the stack planner, which reads that as a request for a new gateway: refused outright against a shared instance, and against a gateway it would have added a bogus `<blank>:0` interface. The duplicate now issues the profile's own host, port, network and dialer, so the planner matches the running stack. A failed connect also stops leaving a dead tab counted as active: the session is marked errored and dropped.

- **A dismissed on-screen keyboard came back after rotation** in the RDP viewer. Android re-shows the IME on a configuration change even when the user had hidden it. The viewer now re-hides it when the rotation restores the keyboard without anyone asking for it, scoped to the RDP screen's own focus holders so it never touches the terminal tab's keyboard.

## v5.87.63

- A Reticulum shell session whose link dies now disconnects cleanly and drops the tab, instead of freezing with a dead input line (#599, split out of #588).

- **A dead Reticulum link left the shell frozen** (#599, split out of #588). When the link under an open rnsh shell went away, the session's exit code never completed. The disconnect watcher was waiting on it, so it never ran and the tab stayed frozen: every keystroke failed and nothing reconnected. The shell path now fails the session's exit code when the link closes, the same wiring the command path already had. A dead link now runs the normal disconnect: the session is dropped and you can reconnect.

  This does not reconnect the shell on its own. The remote PTY dies with the link, so a reconnect would land in a fresh shell; reconnecting in place is a separate follow-up.

  Verified on a host loopback rig against a live link, with a new regression test on the dead-link path (mutation-checked). The reporter's exact repro, restarting rnsh on the server, has not yet been retested on a device.

## v5.87.62

- The "check for a newer Haven at launch" prompt now shows up for people who keep the app resident in memory (#597, reported by @a8645322).

- **The check was armed once per process, not once per open** (#597, reported by @a8645322). Android keeps Haven's process alive for days, and the launch check ran from the one hook that fires only when a brand-new process starts. So a process that booted right after an install ran the check once, got "up to date", and never looked again for as long as it lived. On a phone where the app rarely truly restarts, that read as "the prompt never comes".

  The check now runs every time the app comes to the foreground, and the throttle that paces the actual requests went from once a day to once an hour. That is at most one small GitHub request per hour; the per-version dedup is unchanged, so you are still told about a given release only once. In practice a new release now reaches you within an hour of the next time you open the app. The toggle and the manual check work exactly as before.

  Unit-tested (the throttle tests re-pinned to the new interval) and compiling. The foreground trigger itself has not yet been watched fire on a device; this is the build where you would actually see the prompt behave differently.

## v5.87.61

- RDP sessions that use H.264 video, which is every KRDP session, no longer lose about 80ms per frame to moving the decoded frame between the decoder and the renderer (#466, reported by @ysalmon).

- **The decoded frame was being handed back the expensive way** (#466, reported by @ysalmon). Haven decodes H.264 with the phone's hardware decoder and then has to get the picture from the Android side to the Rust side that draws it. It did that by returning the frame as a buffer for the bridge between the two languages to carry across. That crossing cost about 47ms for a single 1080p frame.

  It is not the copying. The same 3MB copied inside Rust takes 0.06ms, and every individual step of the bridge's own conversion runs at tens of gigabytes per second. The cost is in the crossing itself, it is proportional to the number of bytes, and it works out at about 62 MB/s — roughly 725 times slower than moving the same bytes any other way.

  The decoder now writes the frame straight into the buffer the renderer already owns, so nothing is carried across. Same picture, same decoder, same packing code and the same tests over it; only the handoff changed.

  Measured with a stand-in decoder that does no decoding at all, so the number is the crossing and nothing else: **47.4ms to 0.30ms for a 1080p frame.** There is a rig for this in the repository, because the measurement needs no RDP server, no H.264 and no phone, and the next person to touch this boundary should be able to check it in a minute.

  What this does not fix, from the same reporter's measurements: the hardware decode itself at 9-25ms per frame, and packing the decoder's output at 6-29ms. Those remain, and the second one is now the largest thing left.

  Not verified end to end on a device. The only H.264 server available here needs a Wayland session that this machine cannot give it, so the boundary is measured directly and the pixel path is covered by unit tests rather than by a real KRDP session. The reporter has captured logs through six releases; this one changes what those logs should say.

## v5.87.60

- A Reticulum session one hop behind a shared instance now completes its handshake (#588, reported by @Slayerx96).

- Reconnecting after a Reticulum disconnect works, and the gateway refusal now clears without force-stopping Haven (#588).

- A security key that signs without the PIN you asked for is now refused with a reason, not an unexplained "Permission denied" (#531, reported by @pixel4696).

- A Reticulum connection can import an identity file you already have (#585, reported by @Slayerx96).

- **A link was being addressed as though it were a node** (#588, reported by @Slayerx96). Every established Reticulum link is filed in the path table, and outgoing packets were then routed against it. One hop away behind a shared instance that meant wrapping the packet in a transport header addressed to the link id itself. No transport node carries that address, so the shared instance dropped it, and the session died of silence 15 seconds later reporting a version handshake timeout. Two hops took a different branch and worked, which is why the same setup could reach a shell through one app and not another.

  A link id names a link, not a node, so it is never routed now. The decision is a pure function with 12 tests; removing the link exclusion fails three of the four link cases.

  Verified on a OnePlus 13 against a real shared instance one hop from an rnsh server. Before: `Sending to <link> via path (1 hops)`, and the server log stops at "link request accepted". After: `Broadcasting to <link> on 1 interfaces`, link established at 14ms round trip, identity sent, session connected, and the server logs the incoming session. This also changes how link proofs are sent, which is wider than the reported symptom.

- **The Reticulum stack outlived the session that started it** (#588, reported by @Slayerx96). The stack is a process singleton and nothing released it, so the mode chosen by the first connection stood until Haven was force-stopped. The v5.87.59 message explaining that a gateway cannot be added to a shared instance was correct, and then would not go away after disconnecting.

  The stack is now dropped once the last session ends. Doing that turned every connect into a cold start and exposed two further faults, both fixed here and both only found by testing on hardware: the shared-instance interface was being used before its read loop had connected, so the first packet met an interface that was not up and a link request is not retried; and stopping Reticulum left its detached interfaces registered, so the next session could transmit onto a dead one.

  The passing device run above is a reconnect, so it covers these. Still not fixed: a link request logs as sent even when the transmit errored.

- **A signature that skipped the verification you asked for** (#531, reported by @pixel4696). A key marked "Require PIN at sign-in" makes Haven run the CTAP2 PIN exchange, and the authenticator is then supposed to mark the assertion as verified. Haven never checked that it had. It assembled the signature from whatever came back and sent it, and a server that requires verification answered "Permission denied (publickey)" — the same thing it says for a key it has never seen. The two cases were indistinguishable from the phone.

  Haven now refuses to send such a signature and names the flags byte in the failure. This does not yet explain #531; it makes the difference visible on screen rather than only in logcat. Worth naming as a behaviour change: a setup with "Require PIN" on, a token that returns no verification, and a server that does not insist on it authenticates today and will now be refused.

- **Importing a Reticulum identity you already have** (#585, reported by @Slayerx96). A Reticulum server whitelists a client by identity hash. Haven minted its own and kept it, but there was no way to arrive with one, so the whitelist entry had to be built around whatever Haven generated.

  The connection form now shows the hash this device presents and offers to import an identity file. Only a file can work — the hash is a fingerprint of a private key, not the key itself. Nothing is touched until the source parses, the key being replaced is moved aside rather than overwritten, and a failure part way through puts it back. Reading the stored hash deliberately does not create one, so a connection screen on a fresh install reads "none yet" instead of minting a key as a side effect of being looked at.

  Six tests on the file rules, checked to fail against the mistakes they describe. Not verified: the picker and the import have not been run on a device, and no identity from another Reticulum install has been imported yet.

## v5.87.59

- A stray tap no longer refuses an MCP consent prompt you never read (#556, #576).

- A second Reticulum gateway in one session now gets its own interface (#588, reported by @Slayerx96).

- **A tap outside the sheet counted as an answer** (#556, #576). Consent prompts are meant to be non-skippable, and the code said so in a comment: tapping outside the sheet does not dismiss it, the user must tap Allow or Deny. Nothing implemented that, so the default applied. The tap closed the sheet and was recorded as a deliberate refusal, with no sheet left on screen to show what had been refused. The first tap of a reconnect could refuse a request nobody had read, and because a refusal counts as considered, it also armed the cooldown that suppresses repeats.

  Any dismissal that is not a button press now puts the sheet back. A request that should go away still does, through the existing timeout, which is the outcome that fails closed rather than open.

  Measured on the phone. With the fix, a tap near the top of the screen puts the sheet back 0.13s later and the request is still pending afterwards, then answers normally. On v5.87.57 the same tap produced a refusal that was never shown.

  #576 was filed as rotation denying an open prompt. Rotation was measured not to dismiss the sheet at all, so that reading was wrong and the guard shipped for it in v5.87.45 never ran. A stray tap fits the symptom, which is why both numbers are here, but the original denials in that report stay unexplained.

- **A connection profile adds an interface instead of replacing the stack** (#588, reported by @Slayerx96). The first Reticulum connection of a session decided the whole network stack and every later one was ignored, so a second gateway reached nothing and looked connected while doing it.

  A profile now contributes an interface. A second gateway adds a second interface, reconnecting to one that is already up does not duplicate it, and a shared instance mixed with a gateway in the same session is refused with a reason, because the shared instance owns the interfaces and Haven has no business adding its own alongside.

  The planning is covered by tests, checked to fail against the old behaviour. Only the shared-instance path is verified on hardware; two real gateways in one session have not been run. Declaring all interfaces up front, independent of any profile, is still not done.

## v5.87.58

- Reticulum connections through a Sideband or Columba shared instance work again (#588, reported by @Slayerx96).

- A telltale that an app wants the mouse while the setting is off (#586).

- **Connected to the shared instance, sending to nobody** (#588, reported by @Slayerx96). Pointing a Reticulum connection at a Sideband or Columba shared instance on the phone appeared to work and then reached nothing. Every connection after it failed too, including ones to a remote gateway, until the app was force-stopped.

  reticulum-kt builds the shared instance's network interface itself and hands it back through a callback. Haven never supplied one, so the interface was created, started, and then never registered. The connection reported itself as up while there was nothing to send or receive over. On a phone, the log read `Broadcasting to ... on 0 interfaces: []`. Connections to a remote gateway were never affected, because that path registers its own interface.

  Two further faults kept it from recovering on its own. When nothing answered on the port, Haven quietly settled for a network stack with no interfaces at all instead of saying so. And once any attempt had been made, the Reticulum layer held on to that first attempt for the life of the process, so starting the shared instance and trying again handed back the same dead stack. Both are fixed: a shared instance that does not answer now says which port it was looking on, and a retry starts over properly.

  What remains is the shape of the thing rather than a bug. A connection profile still decides the whole network stack rather than adding an interface to it, so two different gateways in one session cannot both work. @Slayerx96 suggested declaring interfaces up front, the way a Reticulum config file does, and that is the right fix. It is not done yet.

- **When an app asks for the mouse and the setting says no** (#586). Terminal programs that use the mouse — editors, file managers, anything with clickable panes — switch it on themselves when they start. If Haven's mouse setting was off, nothing happened and nothing was said. Taps kept behaving as taps and there was no way to tell whether the program had asked, whether Haven had heard, or where to go about it.

  Haven now says so once per session, naming the setting. The setting is not changed for you; it is off by default deliberately, and the bug was that the choice was invisible at the point where it mattered.

- An agent driving Haven over MCP can create Reticulum connection profiles, which previously had to be made by hand in the app.

## v5.87.57

- Vietnamese and other composing keyboards no longer duplicate characters in the terminal (#587).

- **Two deletes arrived, one was thrown away** (#587, contributed by @binhdnguyen). Typing Vietnamese with Gboard over SSH produced doubled characters — `độc lập` came out as `đôộc lâập`. Gboard composes by replacing what you already typed, so it asked for two characters to be deleted and then sent the replacement. Haven generated both deletes correctly, and then discarded one of them.

  The cause was a workaround for a different problem. Android keyboards often report the same keystroke twice, so Haven collapsed any pair of identical bytes arriving together into one. That rule could not tell a keyboard stuttering from a keyboard genuinely asking for two deletions, so it removed one character instead of two and the old text was left behind for the replacement to pile onto.

  The workaround now applies only to ordinary printable characters. Repeated control input — delete, tab, return, escape, Ctrl-C — is passed through untouched.

  Found and fixed by @binhdnguyen, who traced it byte by byte through the input path after the keyboard layer had already been cleared of suspicion.

## v5.87.56

- Your Reticulum identity now survives restarting Haven, so an identity whitelist keeps working (#585).

- **An identity that was never saved** (#585). Haven built the Reticulum client identity fresh every time it started and never wrote it down, so the hash changed whenever the app was force-closed. Anyone who had whitelisted that identity on the far side found access stopped working for no visible reason, and there was nothing they could do about it from this side.

  A different Reticulum identity was already being saved correctly, which is likely why this looked erratic rather than simply broken — the saved one is not the one that identifies you to an rnsh server.

  The identity is now written to storage and read back on the next start. It is saved by writing to a temporary file and renaming it into place, because a half-written key reads back as unusable and would have produced a fresh identity anyway — the same problem returning occasionally and looking like something unrelated. If the stored file ever cannot be read, Haven now says so rather than quietly replacing it.

  Loading an identity from a file you supply, so it can be moved between devices, is not part of this and is still open.

## v5.87.55

- SPICE servers that ask for a password can now be connected to at all (#584).

- **A password that was collected and never sent** (#584). Haven's SPICE profile has a ticket field. The value was saved, carried down through the session layer, handed to the native client — and then dropped one step short of the code that puts it on the wire. Only the WebSocket build of that client ever read the password back; the path Haven actually uses had no password argument on any of its channel connections, so it authenticated with an empty string and the server refused it. Anyone with a password on their SPICE server saw the connection fail and had no way to tell it was not their own configuration.

  Servers without a password were never affected, which is why this went unnoticed for so long — it is invisible unless you set one.

  All four of the connections a SPICE session opens have to authenticate separately, so fixing only the first would have moved the failure along to the next one. Verified against a password-protected QEMU server: the right password connects and the picture arrives, while a wrong password and a missing password are both still refused, which is the part that shows the password is genuinely being checked rather than skipped.

- Agent-facing: the update check's daily throttle and its already-notified marker can now be read and cleared over MCP (#578), so the launch-time check can be exercised on a device instead of only in tests.

## v5.87.54

- SPICE sessions now show the whole guest screen instead of a 1024x768 crop of its top-left corner (#572).

- **A resolution Haven invented for itself** (#572). Every SPICE session was cut down to a 1024x768 box in the upper-left of the guest, whatever resolution the guest was really running. Haven's SPICE client creates a placeholder 1024x768 screen when the display connection opens and waits for the server to announce the real one. That announcement was arriving on every connection and being thrown away: it is message 314 on the wire, Haven had it recorded as 318, and the wrong number put it inside the range reserved for drawing commands, where it was quietly discarded. The placeholder then stood for the whole session, and because the painting code trims to the screen it has been given, everything outside the box was dropped before it could be displayed. Reported against KVM guests at 1920x1080; it would affect any guest larger than 1024x768.

  Checked against a real server rather than reasoned about: a QEMU guest whose own screen capture measures 720x400 was reported by Haven as 1024x768 before this change and 720x400 after.

  This also means the screen size Haven used for pointer arithmetic was fiction, which is where the pointer pinning at y=767 on an 800x600 guest came from — 767 is the edge of the placeholder, not of anyone's desktop. The separate problem of relative mouse movement stalling on that issue is not fixed here.

## v5.87.53

- Haven's touch log now says *why* mouse input is off in a TUI app, rather than only that it is (#580).

- **A diagnostic that could not tell two problems apart** (#580). When a terminal app asks for the mouse and taps do not reach it, Haven's gesture log reported `mouseMode=false`. That single value was really two: whether the app had asked for the mouse, and whether "Mouse input in TUI apps" is switched on in Settings. Either being off produced the same line, and the two need completely different fixes.

  A reporter found this the hard way. They wrote a minimal terminal program that turns mouse tracking on, proved with `adb` that every tap was reaching Haven, and still saw `mouseMode=false` with no mouse event arriving. That work ruled out one cause and could say nothing about the other, which is the position a diagnostic should never leave someone in.

  The two parts are now logged separately, on the same tag, so an existing capture picks it up:

  ```
  HavenGesture: mouseModeState tracker=true pref=false effective=false
  ```

🔍 **Nothing about mouse handling itself changed here.** This release makes the next report answerable in one step instead of two. The underlying question on #580 is still open.

## v5.87.52

- The update check is now drivable by an AI agent: a `check_for_update` tool and the `update_check_enabled` preference (#578).

- **The agent endpoint can now see the update check** (#578). Verifying the feature that shipped in v5.87.51 meant tapping through Settings by hand and reading the device log, because the one switch the whole flow hangs off was not in the MCP preference whitelist and there was no verb to run a check. Both are now there.

  `check_for_update` reports the channel, the installed version and the verdict in one call, and it reports the channel even when the answer is that no update is offered — so an agent can see *why* nothing was offered rather than only that nothing was. It asks for consent before running, because it makes a request to GitHub and the whole point of this feature is that the request is something you opt into.

## v5.87.51

- Settings can now check GitHub for a newer Haven. Off by default, and only offered to copies installed from a GitHub release (#578).

- **Haven can tell you when there is a newer version** (#578). If you install the APK from a GitHub release, nothing has ever told you a new one exists; checking the repository by hand was the only way. Settings → About now has a switch for it, and a "Check now" row next to it that answers immediately.

  It is off until you turn it on. Haven is used by people who care what their software talks to, and a request to a code-hosting site on every launch is not a thing to start doing to everybody unasked. With it on, Haven looks once a day at most, and tells you about a given version once rather than on every launch.

🔑 **It only offers you an update that will actually install.** F-Droid does not distribute our APK; it builds Haven from source and signs the result with its own key, and Android refuses to replace an installed app with a package signed differently. So a checker that pointed everyone at the latest GitHub release would hand every F-Droid user a download that cannot install — which reads as a broken app rather than a mismatch of channels. Haven reads its own signing certificate to work out where it came from. A copy that did not come from a GitHub release is told so plainly and makes no network request at all.

## v5.87.50

- Saving a password after connecting can no longer cancel the connection. If the password cannot be stored, Haven says so and keeps the session (#582).

- **A connection that worked no longer reports failure because a password could not be saved** (#582). Haven offers to remember a password after the server has already accepted it. When storing it failed, the error travelled back through the connect and took the session with it: you were told the connection failed, no terminal appeared, and the server was left holding a session it had already logged as open. Haven now keeps the connection and tells you the password was not saved.

  It was found by a reporter whose device keystore had lost its key, but that was only how they reached it. Storing a credential encrypts it, and any failure at all did this.

🔑 **The first word of the new message is the point.** It reads "Connected, but the password could not be saved on this device" — because the previous behaviour taught people that this situation means the connection died, when in fact it had already succeeded.

## v5.87.49

- Copying a selection that was dragged down and to the left no longer copies more text than was highlighted.
- The RDP desktop size now accepts 800x600 and 640x480. Anything shorter than 640 was silently rounded up (#572).

- **Copy now returns what you highlighted.** Selecting across several rows and finishing to the left of where you started copied more than the highlight showed. This included up to a row's worth of extra characters at each end, while the screen kept showing the smaller region. The two halves disagreed. The code that draws the highlight followed the anchors you dragged between, and the code that built the clipboard text took the leftmost and rightmost columns instead. Those agree only when a selection happens to run down and to the right. Both now read the same bounds from one place. The fix is also open as a pull request against upstream termlib, since the bug is theirs as much as ours.

- **An RDP desktop shorter than 640 pixels is no longer rounded up** (#572). Asking for 800x600 stored 800x640, silently, and 640x480 could not be set at all. This was awkward for a protocol whose classic mode is 640x480, and a real obstacle if the machine at the other end only runs at one size. The floor exists to reject a nonsense request and was simply set far too high.

🔍 **Neither of these was reported as itself.** The copy bug was found while investigating a different copy complaint that turned out to have another cause entirely. The RDP floor turned up while checking a claim I had made about an unrelated SPICE problem, a claim that was wrong. Chasing a wrong answer honestly is a reasonable way to find the thing next to it.

## v5.87.48

- Fixed a crash that occurred when saving a password or passphrase on devices where the secure keystore had lost Haven's credential key. The app now reports the problem instead of closing, and Settings offers to repair the keystore when this has happened (#579, thanks Slayerx96).

- **Saving a credential no longer closes the app when the device keystore has failed** (#579, thanks Slayerx96). Haven encrypts every stored password against a key held in the device's secure keystore. On some devices, that key becomes unusable. Previously, the failure had no error handling, so typing a passphrase and pressing save caused the app to crash. The app now displays a message stating that the keystore would not unlock and that nothing was saved. This is accurate because encryption happens before any data is written.

  The issue was reported on a Reticulum IFAC passphrase, but it was not specific to that field. The same key protects every password Haven stores, so that field was simply where the error was encountered first. Leaving the field empty avoided the crash only because there was nothing to encrypt.

- **There is now a recovery option.** An error message instead of a crash still leaves the app unable to save passwords. Therefore, when the key is permanently gone, Settings → Security & privacy offers to rebuild it.

  All previously stored credentials must be entered again after the repair. This is less severe than it appears because the key that protected those values is gone, making them unreadable already. The repair restores the app's ability to store data rather than losing data that was still accessible.

  This option appears only when it is the correct solution. Some keystore failures are temporary, such as a locked device. In those cases, the credentials are fine and will be readable once the phone is unlocked. Rebuilding the key in that scenario would destroy the existing data, so the repair is offered only for permanent loss.

🔐 **The distinction between "gone" and "locked" is the core of the fix.** Android reports both conditions through the same type of error, but they require opposite responses. One requires the key to be rebuilt, while the other requires waiting until the phone is unlocked. Treating the second case as the first would have turned a lock screen into permanent data loss.

## v5.87.47

- The network scan on a connection can now scan through that connection's jump host. This allows it to find machines on the far side rather than the ones next to your phone.

- **The host scan works through a jump host**. When a connection has one selected, a second button appears next to "Scan Network". This button sweeps the jump host's own network instead of yours. This feature is most useful in the case where the local scan is least useful, such as on a VPN or anywhere the machines you want are not on the network your phone is currently connected to.

  The system asks the jump host which networks it is on and sweeps the one carrying its default route. This detail is more important than it may seem. A developer machine is routinely on four networks at once, including a docker bridge, a libvirt bridge, a compose network, and the real LAN. Sweeping all of them would turn one 254-address scan into over a thousand probes across three networks that were not requested.

  Results are addresses only, by design. Resolving names would ask your phone's resolver about a network it cannot see. A confidently wrong hostname is worse than no hostname at all.

  The jump host needs to be connected first. Dialling it from inside the edit dialog would cause host-key prompts and passphrases to appear on top of whatever you were typing. Therefore, the system asks you to connect it rather than attempting to do so poorly.

🛰️ **The scan probes with an ordinary TCP connect, which is why this was a small change.** Pointing that probe at a SOCKS proxy moves where it originates without altering what it does. Haven already spoke SOCKS over SSH on both of its engines. The work was not in the tunnel. It was in asking the right machine which network to sweep and in not hiding the answers behind a filter meant for something else.

## v5.87.46

- Haven can now pair a computer for wireless adb debugging on its own. It finds the pairing port and asks for the six digits in a notification. This keeps the system's pairing dialog on screen while you read them (#575).

- **Pairing a computer over wireless debugging no longer means hunting for a port** (#575). Android advertises its pairing listener only while the pairing dialog is open. It uses a fresh port every time. This is why a port written down once never works twice. Haven now discovers it live over mDNS while it opens the dialog for you. It asks for the six digits in a notification reply field rather than in a window of its own.

  That reply field matters more than it sounds. The first version of this drew an overlay over the pairing dialog. That approach cannot work. Android's Settings windows set an anti-tapjacking flag that hides every third-party overlay while they are in front. The overlay sat in the window list the whole time and was simply never drawn. Hiding it is precisely what the flag exists to do. This means there was no workaround worth looking for. A notification reply field is drawn by the system instead. The flag does not apply to it. It needs no "display over other apps" permission. It arrives at the top of the screen above the dialog without taking focus away from it.

  What this does not do yet: Haven hands the code to the agent, which runs the pairing command from the computer. Completing the pairing on the device itself needs a key exchange Haven has no implementation of. That is a separate piece of work.

🧭 **The overlay design was ruled out by a single command, and that command should have been the first one run.** Establishing that a permission can be granted is not the same as establishing that the platform permits the thing the permission enables. The first question was asked for days. The second took one line and ended the design immediately.

## v5.87.45

- The terminal keyboard could stop reaching the session after a reconnect, until you disconnected and reconnected by hand. This was a regression from v5.87.43.
- A screen rotation while an agent permission prompt was open counted as a refusal (#576).

- **The terminal keyboard no longer goes deaf after a reconnect.** This is a regression from v5.87.43's HyperOS crash fix, reported the same day, and it is the reason for this release. That fix deliberately takes the hidden input view out of its parents' focus record during Compose's teardown. It relies on the view being re-added, or on the next recomposition, to put it back. When a teardown did neither, the result was silent and self-sustaining. The view believed it held focus, so nothing re-requested it. The parent chain did not record it, so the keyboard delivered to nobody. Rebuilding the session was the only way out, which is exactly the workaround the reporter had found. The view now repairs that disagreement itself, on window-visible and when the keyboard is asked for. The repair is targeted at its own parent rather than a search from the top of the window. This ensures it cannot re-enter the disposing hierarchy that v5.87.43 exists to protect.

  Stated plainly: the sequence that produces the broken state has not been reproduced on a device. This closes the state rather than the path into it, and logs the repair so the next occurrence names its own cause.

- **A rotation is no longer an answer** (#576). Rotating the device while an agent was asking permission denied the request, and the sheet vanished mid-read. Every dismissal was treated as a refusal. This is right for a swipe or a tap outside, but wrong for a configuration change. Android recreates the screen and the sheet goes with it, through the same code path. Worse than the interruption, that phantom refusal was recorded as a deliberate one. This armed the cooldown that suppresses repeated prompts. Consequently, a decision nobody made could silence the retry that followed. Genuine dismissals still refuse.

- **Agent permission prompts now say who asked and why**, and the adb pairing flow can find its own pairing port instead of sending you to hunt for one (#575). This is groundwork. The on-device code box still needs a permission Android withholds from sideloaded apps, and the release notes will say so when it lands.

🪞 **Every defect fixed here was found by someone using the app, not by the tests that shipped alongside it.** The focus regression, the rotation denial, and four more in the pairing work were all reported from a device within hours of shipping. None were logic errors. They were assumptions about the environment and about what the person on the other end is told. The tests pinned the behaviour that was imagined. The device supplied the behaviour that was real.

## v5.87.44

- Terminal crash on HyperOS/Android 16 warm return, round two. The v5.86.8 fix relied on a 100ms assumption that a Xiaomi Mi 17 does not honour (thanks Maksimus).
- The file editor now carries the same Compose interop-teardown guard, on the same code path.

- **The HyperOS warm-return crash fix now holds, regardless of how late the device performs the teardown** (thanks Maksimus, whose second line-by-line trace of the disposal path was as precise as the first). v5.86.8 stopped the terminal's hidden input view from holding focus while the app was away. It handed focus back 100ms after the return, which was intended to be past the frame where Compose flushes its deferred composition teardown. On a Xiaomi Mi 17, that flush arrives later than 100ms. Consequently, the view took focus back before the flush landed, and the crash remained unchanged. Compose runs an `onReset` callback on the same stack frame as the view removal that triggers the fault. The guard now sits there and depends on no timing at all.

  Investigating the report revealed a second defect underneath. The flag used by the July fix to relinquish focus is not safe to touch during a teardown. Android's `View.setFlags` surrenders focus by calling the public `clearFocus()` method. This starts a focus search from the root of the window. This is precisely the call that re-enters the half-disposed Compose hierarchy and throws an exception. The guard now uses the one primitive that does not search. It removes the view from its parents' record of who holds focus and leaves the view's own focus flag alone. Android then re-establishes the chain by itself when Compose puts the view back.

- **The file editor received the same guard.** It is a page of the same pager. Its editor view holds focus for the entire time the app is backgrounded. It had no protection at all. Nobody has reported a crash there. This is the same mechanism on the same code path, fixed before it is reported.

🧿 **Neither defect was found by reading the code.** The timing hole came from a reporter who traced the disposal path line by line on the failing device. The unsafe flag came from a regression test that failed for a reason the fix had not anticipated. Both guards are pinned by tests that fail when the guard is removed. However, those tests do not include a Compose hierarchy. Therefore, they establish that no focus search runs during teardown, not the absence of the exception on a Mi 17. The final step is the reporter's retest.

## v5.87.43

- Fixed a black patch flashing under the incoming screen when swiping away from a terminal with a dark colour scheme and a light app theme (#574 — thanks a8645322)

- **Swiping off the terminal no longer flashes the terminal's background** (#574). To let a dark terminal scheme reach behind the status bar, the app paints the whole window container with the terminal's background while the terminal screen shows. During a swipe that container was still visible under the incoming screen until the transition settled, which with a light app theme read as a black block for the length of the swipe. Non-terminal screens now paint their own app-theme background so nothing shows through mid-transition; the wallpaper see-through setting keeps its translucent pages.

## v5.87.42

- New setting: hide Haven's bottom tab bar on the terminal screen, leaving the Android status and navigation bars visible (#521 — thanks a8645322)

- **The terminal screen can now shed the app's own tab bar** (#521). The existing fullscreen toggle bundled two decisions — hide Haven's chrome and hide Android's chrome — that have no business being the same switch: wanting the clock and notifications while working in a terminal is entirely reasonable. The new toggle (Settings → Terminal → "Hide app tab bar in terminal", off by default) hides only Haven's bottom tab bar while the terminal screen is selected. The swipe gestures that switch screens keep working, the bar returns as soon as the pager settles anywhere else, and the ≥600dp side rail is unaffected. Translated into all 11 shipped locales. Not yet exercised on a device; the reporter's retest is the closing verification.

## v5.87.41

- SPICE mouse motion is paced against the server's acknowledgements, fixing the lag and intermittent stalls left after v5.87.40 made the pointer work (#572 — thanks empanadablues)

- **SPICE pointer messages are now flow-controlled** (#572). The moment v5.87.40 made the relative mouse work, the reporter found the next layer: lag, and stalls that only extra movement cleared. The client had been sending pointer messages as fast as the finger moved and discarding the server's acknowledgements as unknown messages — an unpaced stream into QEMU's tiny PS/2 packet queue that the guest replays late, then chokes on. Sends now claim a slot in an eight-message window; when it fills, the newest position is parked and the acknowledgement handler flushes it, so a drag's final position always lands. Verified against a live PS/2-only QEMU: the server acknowledges every fourth motion and the client now consumes and paces on those acknowledgements.

## v5.87.40

- The SPICE mouse fix, round three — now verified against a live PS/2-only QEMU guest down to the guest's mouse device (#549)
- SPICE sessions now record input events in the connection log, closing the "No detailed log for this entry" gap (#549)

- **The SPICE relative mouse now works, verified end to end** (#549). v5.87.39's parse fix was correct but repaired a message QEMU never sends at connect: the server delivers the initial mouse mode *inside* its INIT message and no separate announcement follows, so the corrected parser sat waiting for bytes that never came — the reporter's immediate "no changes" was accurate, and this time the investigation ran against a live QEMU with a PS/2-only guest instead of stopping at unit tests. Two layers were wrong: the init-carried mode was parsed and dropped, and even stored it would have been lost, because init is handled before the input path wires up its view of the mode. The mode is now cached and replayed when the input path attaches. Verification went to the bottom: the client's relative motion messages were captured hitting QEMU's PS/2 device byte-identically to QEMU's own native input injection. A one-command probe now reproduces that whole check against any PS/2-only QEMU, so this path can never again ship untested against the thing it talks to.

🪞 **The second fix failing the same way as the first would have been unforgivable; the difference is where verification stopped.** Round one verified mode plumbing against a hand-fed mode. Round two verified parsing against hand-fed bytes. Round three put a real server on the wire and read the guest's device driver — and only that level found both remaining defects. The probe stays in the tree because the lesson has now been paid for twice.

## v5.87.39

- The mouse now works over SPICE on PS/2-only guests, for real this time (#549 — thanks empanadablues for the three-device retest that proved the last fix never worked)
- SFTP checks the connection before listing a directory, so a dead link reconnects instead of hanging the browser (#537 — thanks kanazawahere)

- **The SPICE mouse-mode fix now actually reaches the wire** (#549 — thanks empanadablues, whose retest across three devices was the evidence that v5.87.33 had changed nothing). That release taught the client to honour the pointer mode the server announces, and the plumbing was correct — but the announcement itself was being misread. The protocol sends two 16-bit numbers, the modes the server supports and the mode in effect; the client read them as one 32-bit number, fusing a Windows 98 VM's announcement into a value that matched no mode at all. The mode check fell through to absolute positions, which a PS/2 guest silently discards, on every device and every setting the reporter tried. The parse is corrected and a regression test pins the exact bytes that VM produces.
- **SFTP probes the connection before listing** (#537 — thanks kanazawahere, whose PR this is, from diagnosis to the profile-scoped final shape). Opening a directory on a connection that had silently died — a NAT mapping expired while the phone slept, say — hung the file browser until a long timeout instead of reconnecting. The browser now probes the profile's own session first and reconnects a dead one before listing, and the probe is scoped to the profile being opened rather than every connected session, so one unhealthy connection cannot slow the others' listings. This lands alongside the earlier half of the same PR: per-profile keepalive overrides reaching JSch's real setters instead of the config map it never reads.

🔬 **A fix that changes nothing observable was never tested against the thing it fixed.** The v5.87.33 change was verified to select the right message type for a given mode value — but not that the mode value itself was ever right. The reporter's patience bought the second look; the lesson is that "honours the announced mode" needed a test that started from the announcement's bytes, not from a mode already in hand.

## v5.87.38

- YubiKey ECDSA SSH keys (sk-ecdsa-sha2-nistp256) now authenticate instead of failing after the touch (#531 — thanks pixel4696)

- **Security-key ECDSA SSH auth fixed** (#531 — thanks pixel4696, whose "touch works, then publickey fails" report pointed straight at the signature leaving the phone malformed). The two FIDO key types hand back their signatures in different shapes: an ed25519 assertion is already the raw 64 bytes SSH wants, but an ECDSA assertion arrives as a DER structure that OpenSSH expects re-encoded as two SSH mpints. Haven passed the DER through untouched, so every sk-ecdsa signature failed server-side verification while sk-ed25519 sailed through the identical code path. The conversion now happens (and rejects malformed input outright), with the padding edge cases pinned by unit tests. The live round trip against a real server with a hardware key is the reporter's retest.

🔐 **Two key types, one code path, one silent divergence.** The ed25519 flow working made the shared path look proven, but "shared" only covered the framing; the signature payload inside it had a per-algorithm shape nobody was converting. A path is only as tested as its least-tested branch.

## v5.87.37

- SSH "Address family: Auto" now falls back across all resolved addresses instead of gambling on the first (#566)
- The System VM import form no longer clips its architecture chips in landscape (#558)

- **SSH now tries every address a hostname resolves to** (#566). Auto mode used to take whichever address the resolver listed first and hand it to the SSH engine — so a dead AAAA record on a dual-stack mobile network, or one stale entry in a round-robin A set, produced a connect timeout while a working address sat unused in the same DNS answer. Auto now probes each resolved address in order with a short TCP handshake budget and connects to the first one that answers; a single-address answer is passed straight through, the explicit IPv4-only/IPv6-only settings keep their exact old meaning, and if nothing answers the probe the engine still gets the first address so you see its normal connection error, not a fake resolution failure. Both SSH engines share the path.
- **The System VM import form fits landscape now** (#558). A Material dialog window caps its own height on a short screen no matter what the content asks for — six different in-dialog layout attempts are catalogued on the issue, all rendering identically — so the guest-architecture chips clipped in half. On height-compact windows (landscape phones) the form now opens as a bottom sheet, the app's existing pattern for content that owns the short axis; portrait keeps the dialog it always had.

🧭 **When six modifiers change nothing, the constraint is outside the box they modify.** The dialog's height ceiling belonged to its window, not its content — no amount of arranging furniture recovers space the room doesn't have. The fix was never a seventh modifier; it was a different room.

## v5.87.36

- RDP no longer logs every keystroke to logcat (#504 — thanks pawlosck for calling it out)
- Per-profile SSH keepalive settings now actually take effect (#537 — thanks kanazawahere)
- Korean translations polished and missing content restored (#561 — thanks Nergis0318)

- **RDP no longer logs every keystroke** (#504 — thanks pawlosck, who rightly called it out). The per-key wire logging was added as a diagnostic for the stuck-modifier investigation, and it did its job: the log it produced exonerated Haven's input path conclusively, with every modifier combination leaving the wire correctly ordered and every press paired with its release. A diagnostic that logs each key you type is a keylogger the moment the investigation ends, so it is removed outright rather than hidden behind a setting.
- **Per-profile SSH keepalive settings now actually take effect** (#537 — thanks kanazawahere for the find). Setting `ServerAliveInterval` or `ServerAliveCountMax` in a profile's SSH options has been silently inert since the option parser was added: the values were forwarded into JSch's config map, which JSch never consults for those two — they live as session fields behind setters. The overrides now reach the real setters with OpenSSH semantics: the interval is in seconds, 0 disables keepalive, and a value that does not parse leaves the default untouched.
- **Korean translations polished** (#561 — thanks Nergis0318): more natural phrasing throughout, and missing content restored, with key and placeholder parity verified against the English source.

🔑 **A diagnostic earns its keep once, then becomes a liability.** The keystroke log existed to answer exactly one question, and the first complete capture answered it. Everything it could record after that point is cost without return — and this kind of cost lands on users who never saw the issue it was for.

## v5.87.35

- Returning to zellij or tmux no longer repaints the whole screen when the keyboard was open (#554 — thanks paour)
- Dependency updates: Compose BOM 2026.08.00, AppCompat 1.8.0, org.json 20260814, golang.org/x/crypto 0.55.0

- **Returning to a full-screen TUI no longer repaints it** (#554 — thanks paour, whose keyboard-open/keyboard-closed comparison identified the trigger). Backgrounding Haven with the soft keyboard up made zellij visibly redraw every tab on return. The cause was a pair of resizes nobody asked for: Android takes the keyboard down a moment *before* the app is paused, so the terminal briefly became full height and the guest was told to grow; on return Haven restores the keyboard and the guest was told to shrink back. Both signals now cancel out — a grow that looks like a keyboard hide waits long enough to see whether the app is being backgrounded, and one caught mid-backgrounding is held until the return settles, by which point there is nothing to resize. The earlier theory on that issue (a stray refresh keystroke) was wrong, and the evidence that killed it — a byte-level trace showing nothing injected — came from the reporter.

⌛ **The two halves of a round trip each looked correct alone.** Reflowing to the keyboard is right while the user watches; restoring the keyboard on return is right too. Composed across a backgrounding, they became grow-then-shrink — two truthful size reports whose net effect was zero, except that the guest repainted for each. The fix is not to report less truthfully but to wait out the moment when the truth is about to reverse itself.

## v5.87.34

- Declining a key's biometric prompt now stops the connection (#559 — thanks andar1an)
- Connection failures say which half failed — reaching the host, or SSH itself — and against which address (#557)
- The rootfs import field accepts `file://` paths and says so when handed a bare one (#560)

- **Declining a key's biometric prompt now stops the connection** (#559 — thanks andar1an). The prompt itself was honest: press back and the key is never unlocked, never offered to the server. But every kind of failure was flattened into the same "no key" value on its way up, so the connect could not tell your refusal from a key that does not exist — and it did what it does for a missing key, which is carry on with whatever else the profile had: another key, a stored password, keyboard-interactive. On the "try every key" path a decline just removed that one key from the list. A refusal is now its own outcome all the way up, and every connect path — SSH, Mosh, Eternal Terminal, and the jump host under a VNC/RDP/SMB tunnel — reports it and stops before a socket is opened. The near-miss version is guarded too: the first fix's message contained the word "authentication", which the error classifier read as an auth failure and answered by offering the password prompt — a politer form of the same mistake, now pinned by tests on all four paths.
- **Connection failures name which half failed** (#557). "Socket error" covered everything from a typo in the hostname to a firewall dropping the port to the SSH handshake dying. Failures now say whether Haven couldn't reach the host or the SSH exchange itself failed, and name the address it was trying — so a wrong port and a wrong password no longer look identical.
- **The rootfs import field takes `file://` paths** (#560). Pasting a `file://` URI — the form most file managers put on the clipboard — was rejected with a message that named neither what was wrong nor what would work. It's accepted now, and the error for a bare content URI says what kind of path it wants.

🔐 **A "no" that only removes one option is indistinguishable from bad luck.** Haven's biometric gate did refuse — the key stayed locked — but refusal was encoded as absence, and absence already meant "try the next thing". Consent that matters has to be a first-class value, not a gap where a credential used to be; otherwise every layer above helpfully routes around it, each one sure it is being resilient.

## v5.87.33

- **The mouse works over SPICE on older guests** (#549, #543 — thanks empanadablues, who kept testing after the connection itself was fixed). SPICE lets the *server* choose how the pointer is described: a guest with a USB tablet is sent absolute positions, while a guest with only a PS/2 mouse — a Windows 98 VM, say — expects relative movements and silently discards absolute ones. Haven only ever sent absolute, so on those guests the pointer sat perfectly still while the keyboard worked fine. Haven now honours the mode the server asks for, which it had been reading and then ignoring.
- **A failed port-knock or SPA packet is no longer invisible** (#557). These run just before a connection to open a firewall port, and they are deliberately non-fatal — so when one failed to send, the connection carried on and died later as an ordinary timeout, indistinguishable from the network being down. The failure now appears in the connection log with its reason, instead of only in verbose logging that you had to know to switch on first.

🖱️ **Both of tonight's bugs were a message nobody was listening to.** The SPICE server announced how it wanted the mouse described and Haven parsed the announcement, logged it, and dropped it. The SPA packet reported that it never left, and that report went somewhere nobody reads. Neither was a hard problem once seen; both were invisible for months because the thing that knew was not talking to the thing that decided.

## v5.87.32

- **Tapping a wrapped URL now opens the whole URL.** A login link long enough to wrap across nine rows of a narrow terminal opened truncated when tapped on most of its rows, and opened nothing at all on the last few — a URL that looks plausible and then fails at the server. Two internal limits on how far a wrapped link may be followed were both smaller than nine. They exist for a good reason (they stop unrelated lines being glued into an invented link), so rather than raising them, following now continues past them while each row is filled edge to edge with URL characters — something ordinary prose cannot be, since a single space disqualifies a row.
- Dialogs in the desktop manager no longer lose what you typed when the screen rotates. Previously a rotation closed them outright and discarded the contents: a half-filled rootfs import, an app-window definition, custom mount paths, a desktop's setup password and port. The one deliberate exception is the drive-unlock dialog — losing a half-typed encryption passphrase is the safer outcome.

🔗 **A link that is nearly right is worse than one that is obviously broken.** The truncated URL carried a valid scheme, host and path, and failed only at the server on a missing parameter — so the terminal looked fine and the website looked broken. The rows that opened nothing were the honest failure; the rows that opened something were the bug.

## v5.87.31

- **Fixed the F-Droid build**, which has failed at clone time since 2026-08-16 and left that channel stuck on v5.87.22 (#525, thanks connesc — the build-monitor link found it twice now). A submodule of `wayland-android` was pinned to a commit that exists only on a personal mirror, and F-Droid's build server reuses its build directory, where `git submodule init` never overwrites an already-registered submodule URL — so it kept fetching from the original remote, which legitimately does not have that commit. The pin now points at upstream, which is reachable whichever of the two URLs a cached clone happens to use.
- System VMs can now boot **arm64 guests**, not just x86_64 (#326). `-M virt` is a different machine rather than a flag: it needs UEFI firmware (installed automatically), virtio-gpu instead of VGA, and USB HID — without which a VNC viewer connects to a guest it cannot type into. The guest architecture is chosen when you import an image and shown beside it in the list, because a disk image does not record what CPU it is for, and the wrong target does not error, it simply never boots.
- Acceleration is now **reported rather than assumed**: Haven probes `/dev/kvm` and says in plain words why a VM is emulated. On ordinary arm64 phones there is no `/dev/kvm` at all — the vendor hypervisor owns EL2, and rooting does not change that — so guests run under emulation. KVM also cannot accelerate a foreign-architecture guest, so an x86_64 image on an arm64 phone is emulated no matter what.
- The system-VM import dialog no longer loses what you typed when the screen rotates.

🧱 **A pin that only one machine can resolve is not a pin.** The broken submodule passed every local check and every CI run, because a fresh clone reads the current URL and a fresh clone was all anyone ever did. The one machine that reuses its checkout — the one that actually ships the app to F-Droid users — kept the old address and quietly failed for a day. Reproducibility is not "it builds here"; it is "it builds somewhere that does not already have your assumptions cached".

## v5.87.30

- Mail-rule actions queued for approval no longer bury the notification shade. Instead of one card per queued action — ten emails meant ten stacked notifications, and tapping any of them did nothing, because they carried no tap action at all — there is now a single "N mail actions awaiting approval" notification on a dedicated Mail rules channel. It updates its count in place, opens the approval queue when tapped, and clears itself when the queue drains.
- The approval queue gained **Approve all** and **Reject all** with a progress bar. Approving previously cost one tap and one IMAP round trip per action, which didn't scale past a handful; the bulk run executes the same per-action path sequentially, leaves failures queued, and reports the split.
- Notifications raised by MCP agents now open Haven when tapped instead of ignoring the touch.
- Zellij sessions no longer receive an injected Ctrl+L when the keyboard hides or the app goes to background (#554, thanks paour). This was a redraw workaround from before zellij repainted resizes properly; testing on-device against zellij 0.44 showed the bare resize repaints every row cleanly, so the injection — which echoed `^L` into running commands and force-cleared the screen on every background/foreground cycle — is gone entirely. The toolbar's `^L` macro preset remains for a manual redraw.
- RDP logs every slow-path keyboard event as it is sent, to pin down keystrokes that only register after Tab/Caps Lock/Shift on VirtualBox guests (#504, thanks pawlosck) — this is the diagnostic build for that investigation.

📵 **An unprompted byte is never helpful twice.** The Ctrl+L was sent with good intent — repaint the rows the keyboard uncovered — but software that types into your terminal uninvited becomes indistinguishable from a bug the moment conditions drift. The workaround's reason retired versions of zellij ago; nobody told the workaround.

## v5.87.29

- Fixed the unstoppable "zombie" desktop session (#550, #551, thanks sugerpersion — the screen recording made this findable). A Custom-command desktop whose command died at startup kept a green "running" row that Stop couldn't clear, while the actual failure vanished without a word. Four layered causes, all fixed: the dead command no longer leaves the VNC server holding the session open; the container now tears down every process when the session script ends (previously a leaked dbus-daemon kept it alive invisibly — one leaked per desktop start, forever); the orphan cleanup on Stop had never actually matched container-hosted processes; and a command that dies moments after the port check now reports as a startup failure carrying its own error output instead of silently disappearing.
- Stop is now unconditional: whatever happens during cleanup, the session entry always clears — force-killing Haven is never the way out again.
- Agents can now set the Custom (X11) desktop command via MCP (`custom_desktop_command`), which is how these fixes were verified end-to-end on a real device.

🧟 **A session that can't die is worse than one that can't start.** Every one of the four bugs was invisible alone; stacked, they made a corpse with a green light. The fix that matters most is the boring one: when the thing you started ends — however it ends — say so, and let go of everything it held.

## v5.87.28

- Fixed SPICE connections in release builds (#549, thanks empanadablues — first to report it). Every release build's code shrinking was mangling the generated SPICE bindings, killing the connection 7 milliseconds in, before a single byte reached the server — SPICE has likely been broken in every release build for months while debug builds worked perfectly. One missing keep rule (its RDP twin existed, which is why RDP worked). Reproduced against a local QEMU, fixed, and re-verified on-device: connected, all channels up.
- SPICE connection failures now log the exception class and stack trace to the connection log, not just a message — this bug's only symptom was the word "null", which is what made it invisible for so long.
- For Windows 9x-era VMs (#543): with SPICE now working, its native relative-pointer mode is the recommended path — VNC's protocol can only carry absolute positions, which old guests' mouse acceleration desyncs.

🧪 **A debug build is not the product.** The product is what the shrinker ships. This failure lived exclusively in release builds, where reporters live and test rigs usually don't — the fix rides with a release-build smoke gap now visibly on the list.

## v5.87.27

- Fixed runaway scrolling when swiping up in the terminal (#542, thanks a8645322 — whose exact repro recipe and "it feels time-based, not distance-based" observation made this findable). Two integer round-downs were feeding each other: the drag converts pixels to lines by flooring, and a sync effect then snapped the pixels back down to that floored line — so on an upward drag, every ~4 pixels of finger cost a full line, about ten times the intended speed, until the view slammed to the bottom. Downward the flooring is conservative, which is why only one direction ran away. The sync now only reconciles genuinely external moves.
- Measured before/after on-device: a 100px swipe-up used to empty 16 lines of scrollback and snap to the live edge; it now moves 3 lines, symmetric with swiping down.
- RDP now follows server redirection, which makes GNOME Remote Desktop's Remote Login connect instead of dying with a redirect error (#117, thanks MrTomiCZ — whose captures from a real GRD handover supplied the entire wire recipe). The redirect hands the client a routing token and one-time credentials; Haven reconnects to the same endpoint replaying both. One hop only, and servers that forbid following are respected. Live acceptance against a real GRD is still pending — this is the build to test.
- Typing on German QWERTZ, French AZERTY, and UK keyboards now reaches scancode-only RDP servers (VirtualBox VRDP) correctly (#504 follow-up). Haven announces the phone's keyboard layout, and the server interprets key positions through it — but keys were being sent at their US positions, so German phones typed y for z and punctuation scattered. Each of these layouts now carries its own full key map, including the AltGr rows (@, €, brackets) and the 102nd key; characters only reachable through dead-key composition fall back to the unicode path rather than silently poisoning the next keystroke.

🔁 **Two round-downs make a ratchet.** Each floor was individually harmless — one quantizes a position, one tidies a sync. Composed in a feedback loop they turned every pointer event into a full-line click downward, and pointer events arrive at 90 per second.

## v5.87.26

- Two diagnostics that turn open bug reports into readable data. For GNOME Remote Desktop's session-redirection black screen (#117, thanks MrTomiCZ), the redirect error now logs the packet's parsed structure — which fields the server populated and the routing token the eventual reconnect must replay, with the one-time password reduced to a length. For the runaway-scroll report (#524 follow-up in #542), the gesture classifier's one-line-per-swipe outcome record now survives release builds, so `adb logcat -s HavenGesture` shows exactly which path claimed a swipe.
- Fixed the F-Droid build of the two previous releases: the new Reticulum engine's JVM bindings demanded a specific Java 17 toolchain, which F-Droid's single-JDK build server cannot satisfy (fdroiddata!45740). The bindings already target JVM 1.8, so the pin bought nothing — dropped.
- Otherwise no behaviour changes — the rest is log lines.

🔬 **A bug report is a measurement problem.** Both of these issues stalled at the same wall: the reporter could see the symptom, but the build they were holding couldn't record the cause. The cheapest fix Haven can ship is the instrument.

## v5.87.25

- RDP to a VirtualBox VM no longer starts as a permanent black screen after the guest has sat idle (#422, thanks pawlosck). The cause was hiding in plain sight for months: an idle Windows guest turns its virtual display *off*, VirtualBox's RDP server only ever transmits changed regions, and the one kind of input that wakes the display is a keyboard event — pointer motion is filtered as noise. Touch input is all pointer-class, so on Android there was no way to wake it. Haven now watches the first 1.5 seconds of a session; if nothing at all has been painted, it sends a single silent Ctrl tap and the full screen streams in. If the server painted anything, the nudge never fires.

🖥️ **The screen wasn't broken — it was asleep.** Ten seconds of continuous mouse movement: nothing. One Ctrl tap: full repaint in 150 milliseconds. Every desktop RDP client accidentally sends that key-shaped "wake up" via its connect-time input burst, which is why only touch users ever saw the void.

## v5.87.24

- The toolbar's Swipe mode now repeats: hold a swipe and the arrow key repeats until you let go — drag a bit further to speed through, reverse direction mid-hold without lifting (#524, thanks a8645322). Before, each swipe sent exactly one arrow, which made cursoring across a long shell line an exercise in wrist endurance. Tab-switch gestures are suppressed while Swipe mode is latched, so a horizontal swipe means ← / → and never "jump to the Files tab".
- RDP now types accented characters on AltGr-overlay layouts by synthesising real AltGr scancode sequences (#504, thanks pawlosck). Polish programmers layout ships first: ą ć ę ł ń ó ś ź ż (both cases) reach servers that only accept scancodes — VirtualBox's VRDP being the reporter's case, where these letters previously vanished. QWERTZ/AZERTY-style base-remapped layouts are a separate, tracked follow-up.

⌨️ **Input is a conversation with a stubborn listener.** Both fixes are about meeting the other side where it is: a VRDP server that refuses Unicode gets the raw scancode dance a physical Polish keyboard would send; a touchscreen that has no key-repeat hardware gets repeat synthesised from what a finger naturally does — staying put.

## v5.87.23

- VNC through an SSH tunnel now connects to the VNC host you configured (#538, thanks connesc). The tunnel's remote target was hardcoded to the SSH server's own loopback — fine when the VNC server *is* the jump host, wrong for every server behind it. The field is now honoured verbatim, with loopback kept only when it names the jump host itself.
- Mosh over a Tailscale or WireGuard tunnel now works with hostnames and MagicDNS names, not just literal IPs (#539, thanks drauh — who arrived with the complete root-cause analysis and the fix design). The UDP stream's destination is now the address the tunnel actually connected to during the SSH bootstrap; and when no usable address exists, the connect fails with a clear message instead of retrying forever while mosh-server times out on the other side.
- Groundwork for a second, Rust-based Reticulum engine (Prns) landed in the build — inert in this release, nothing user-visible yet.

🕳️ **Two tunnels, one lesson.** Both fixes are the same bug wearing different hats: code answering a question ("where do I connect?") from the wrong namespace — the phone's resolver instead of the tunnel's, the jump host's loopback instead of the profile's field. A tunnel is its own little world with its own names; this release makes Haven ask the tunnel.

## v5.87.22

- Hard links inside local Linux environments now survive and behave (#536 discussion). The emulation used to park a link's real data next to the *source* file, so when a program deleted its temp directory — the standard lockfile dance of git, dpkg, and Nix — the data vanished and the other name was left dangling. Payloads now live in a per-environment store that outlives any directory you delete, links are readable through every name (they previously failed with "No such file or directory" while `ls` looked fine), and failures report their real errno instead of a blanket "Operation not permitted" — the mystery behind years of intermittent dpkg errors (#324, #328, #329).
- Concretely: Nix's flake commands now work out of the box on a fresh install — no more `could not find repository at ~/.cache/nix/tarball-cache`, no manual `git init` workaround. Verified on-device end to end, and guarded by a new emulation test suite that runs on every CI build.

🔗 **An emulated hard link is a promise about durability.** Android denies apps real hard links, so Haven's proot emulates them with symlink chains — and a chain is only as durable as its weakest directory. Moving the real bytes into a stable per-environment store (guest path `/.l2s`) makes the promise hold: any name you keep is a name that still opens tomorrow.

## v5.87.21

- Attach → "Send a file" now reliably pastes the uploaded path at the terminal cursor (#535, thanks kanazawahere). The upload itself always worked, but the path injection raced the navigation back to the terminal screen and usually lost; it now rides the same injection channel the QR-scan paste uses, bracket-paste wrapped when the shell has it enabled.
- If no terminal tab is active when a paste lands (file path or QR scan), Haven now says so in a toast instead of silently dropping the payload.

## v5.87.20

- Fixed a crash on connect (#533): when a long output line soft-wraps and its first row scrolls into scrollback, any terminal resize could read memory from before the screen buffer and kill the app — on some devices reliably, on most silently. Reproduced under AddressSanitizer with the reporter's exact backtrace; the repro now runs as a permanent regression gate on every build.

## v5.87.19

- Haven now reads its own death certificates (#494). When Android kills Haven in the background — a force stop, the app freezer, low memory — the next launch says so on the Connections screen: when, and by which mechanism, including the sneaky one where Developer options' "Select debug app" points at Haven and Android force-stops it. Agents get the same records via a new `get_process_exits` MCP verb; no entry at the disconnect time means the process survived and the network was cut instead.
- If your battery-optimization exemption for Haven gets switched off behind your back — some ROMs quietly reset it when an app updates — Haven notices the change and re-offers the exemption with an explanation, instead of staying silent because you once tapped "Not now". A new "Don't ask again" makes the quiet permanent if that's what you want.

🪦 **You can't fix what you can't attribute.** Every "my sessions disconnect in the background" report starts with the same three-way ambiguity: the process was killed, or the network was cut under a live process, or only a listener died. They look identical from the outside and need three different fixes. Android has handed apps their own exit records since Android 11; Haven read them only for native crash tombstones. Now it reads the kills too, tells you about the ones that took your sessions with them, and exposes the history to agents — turning the opening question of every such report into data the app answers itself.

## v5.87.18

- The Swipe key's arrows now follow your finger literally: swipe up sends ↑ (walks command history back), swipe down sends ↓ — reversed from v5.87.14, where the mapping came from scrolling conventions and felt inverted (#524). The automatic swipe-to-arrows behaviour inside full-screen apps like vim and less is unchanged.
- Each arrow now takes a deliberate ~9mm of swipe travel in that mode (4× the scrolling quantum), so history steps one entry at a time instead of flashing past (#524).

## v5.87.17

- Your saved SSH key works again after opening USB drives. Haven mints a private key for each drive it opens in a VM, and those keys wrongly joined the "try any saved key" pool — a handful of stale drive keys would burn through a server's auth-attempt limit ("Too many authentication failures") before your real key was ever offered. Drive keys now stay out of the pool, and ones minted by earlier versions are cleaned up automatically on launch.
- FIDO2 security keys (`sk-ssh-ed25519@openssh.com`, e.g. YubiKey resident keys) can now be offered for connections like any other key (#531): the per-key "Offer for connections" menu entry appears for them, and the automatic key offer includes them alongside your software keys.
- The Keys screen groups those per-drive VM keys under their own "USB drive keys" section, collapsed by default, instead of interleaving them with the keys you created.

🔑 **Every key you offer costs an auth attempt.** An SSH server counts each offered-and-declined public key against its attempt limit (OpenSSH defaults to six), so what sits in the auto-offer pool matters. This release fixes both directions at once: keys that should never have been offered (the ephemeral per-drive VM keys, useful only to their own drive's loopback session) are out, and keys that should have been offerable but weren't (FIDO2 security keys, which sign on the token itself) are in. Software keys are offered first, and a security key's touch/PIN prompt only appears once a server has actually accepted that key's offer — so adding a YubiKey to the pool doesn't nag you on servers that don't know it.

## v5.87.16

- A USB device that stops responding — a flaky card reader, or one drawing more power than the phone's port can supply — no longer freezes Haven when you plug it in or unplug it. The stuck device is now handled off the UI thread, so the app stays responsive even while the device itself has wedged.
- Physically unplugging an open USB drive now tears down its background VM and export on its own, instead of leaving them running until you close the drive by hand.

🔌 **When a USB drive stops answering, the app shouldn't freeze with it.** Haven opens a plugged-in USB drive by handing it to a small Linux VM, and it used to close the device connection on the UI thread when the drive was pulled. If the drive had stopped responding at the kernel level — a failing reader, or a high-capacity card browning out an unpowered USB-C port — that close would block, and the whole app would hang (an ANR) on both plug and unplug. All of that USB lifecycle work now runs off the UI thread: the app stays responsive and simply reports the drive as gone, even while the device is wedged. A physical unplug now also unwinds the drive's VM and export by itself, and the keep-alive that pokes an open drive backs off after repeated failures instead of hammering a dead device. A device that has stopped answering is a hardware problem Haven can't fix — but it no longer takes the app down with it.

## v5.87.15

- RDP now tells the server your keyboard layout (from the phone's language) instead of always claiming US English — Windows, xrdp and KRDP set the session layout from it. VirtualBox-style servers ignore it either way.
- RDP video decoding now asks the phone's chipset for its vendor low-latency mode — on chipsets that honour it, this can cut the per-frame wait substantially. An experiment in the open #477 investigation; the frame numbers in your logs will say whether your chip is one of them.

⌨️ **The client that always claimed a US keyboard.** Every RDP connect announced keyboard layout 0x0409, US English. Servers that build the session's input layout from that announcement — Windows, xrdp, KRDP — would hand a Polish user a US layout no matter what the guest was configured for. Haven now maps the device's language to the matching Windows layout identifier (Polish, UK English, pt-BR vs pt-PT, Swiss/Belgian/Canadian French and more); anything unlisted still announces US, exactly as before. Surfaced by the #504 investigation: the reporter's VirtualBox guest was innocent (it ignores the announcement), but the announcement itself was wrong for every server that doesn't. (#504, @pawlosck)

🎞️ **Asking the chipset for its fast lane.** #477's diagnosis found the display lag is pipeline *wait*, not decode work — and the standard Android low-latency request was already on, included in the reporter's measured 88–118 ms per frame. Many chipsets ignore the standard request and honour only their own vendor switch, so those are now set too, along with realtime codec priority. Harmless where unrecognised; measurable where honoured — the per-frame numbers in the EGFX log line are the verdict. The structural fix (decoding off the session loop so input stops queueing behind frames) is the next stage. (#477, from @skeezmoe's measured logs)

## v5.87.14

- Zooming or rotating no longer silently destroys scrollback content — wide history lines now wrap when pulled back onto a narrower screen instead of losing their tails.
- An RDP/VNC/SPICE/SMB profile's "Route via" tunnel or proxy choice now actually saves — it used to revert to "None (direct)" every time.
- A locked Ctrl or Alt now unlocks itself when your last session ends, instead of ambushing the next connection.
- New optional "Swipe" toolbar key: while on, swiping sends ↑/↓ even at a plain shell prompt — command history without arrow keys on the bar.

📜 **The scrollback that quietly stopped existing.** When the terminal gains rows — a zoom out, a rotation — it pulls lines back out of the scrollback to fill them. The engine asked for each line at the old width, deleted it from the store on handover, then kept only what fit the new width: on any resize where rows grew while columns shrank, every wide line's tail was destroyed, permanently and invisibly. "Scrollback isn't fully scrollable" was literal — the content was gone. The engine now asks at the width it can accept, and the store hands back one row's worth while re-queuing the rest as a soft-wrapped continuation, so wide lines wrap across the boundary instead of ceasing to exist. Reproduced and fixed under test against the real terminal engine: a 70-character line survives where it previously came back as its first 40. Not yet re-verified on a device — that retest is what #478 is waiting on. (#478, reopened by @skeezmoe's "the issue still exists" — they were right)

🔀 **The routing picker that never saved.** The "Route via" picker (WireGuard/Tailscale tunnel or SOCKS/HTTP proxy) is shown for six connection types, but only the SSH and EMAIL save paths ever persisted what it wrote — for VNC, RDP, SPICE and SMB a picked tunnel or proxy silently reverted to "None (direct)" on save, every time. All four now go through one shared save helper. (#527, @VaneEcho)

🔒 **The lock that outlived its sessions.** Lock Ctrl, exit your last session with Ctrl+D, connect somewhere else later — and the new session started with Ctrl still locked. The lock now dies with the last tab; closing one tab among several leaves it alone, since the toolbar state is shared and a surviving session may be mid-use of it. (#522, @a8645322's exact sign-off sequence is the regression test)

👆 **Swipe as arrow keys, everywhere.** Haven already turns swipes into arrow keys inside full-screen apps and scrolls its own scrollback at the shell — automatically. But no automation can know you want *command history* at a plain prompt: the application state is identical either way. The new Swipe toolbar key (add it from toolbar customisation) latches that choice on, freeing the four arrow-key slots for other keys. Vertical only for now — horizontal swipes still switch tabs. (#524, argued for and won by @a8645322)

## v5.87.13

- With a physical keyboard on an RDP session, letters, digits and punctuation reach the remote again — v5.87.11's focus fix had quietly cut the only path that carried them.
- The fullscreen menu chip can now be held and dragged to any edge of the screen, and it remembers where you parked it.

⌨️ **The letters the focus fix left behind.** v5.87.11 fixed hardware Enter and Space driving Haven's own menus by taking keyboard focus away from a hidden text field — but that field's input path was also the only thing converting letter and digit presses, so those started reaching the remote as nothing. The bug report was the key table read back verbatim: numpad, F-keys, modifiers, Enter, Esc and Backspace (all explicitly mapped) kept working, while letters, digits and Space (unmapped) died. Every main-row key is now sent as its own scancode, with your real Shift and AltGr forwarded as keys so the remote composes shifted — and AltGr — characters itself. The new tests fail against v5.87.12's mapping and pass against this one; it has not yet been watched against a real VirtualBox guest, which is the retest #504 is waiting on. (#504, diagnosed from @pawlosck's logcat — the decisive clue was a drop counter reading zero)

🖥️ **Park the menu chip where you like.** v5.87.12 moved the fullscreen chip to the top centre and out of the way of the remote's window controls; now you can hold and drag it to any edge anchor — corners included — and it stays there for that connection across restarts. (#528, @pawlosck)

## v5.87.12

- The fullscreen menu button moved to the top centre, so it no longer covers the remote's own minimise/restore/close buttons — and it fades out when you're not using it.

🖥️ **The menu button that sat on the remote's close button.** In a fullscreen RDP session, Haven's menu chip lived in the top-right corner — exactly where Windows keeps minimise, restore and close — so the remote's own window controls were unreachable underneath it. It now sits top-centre, the spot desktop RDP clients reserve for their connection bar for precisely this reason, and after five idle seconds it fades to a ghost so it stops competing with the remote's content. It returns to full strength the moment you open it. Watched working on a device: chip top-centre with the corner clear, dimmed on idle, menu opens and exits fullscreen. (#528, from @pawlosck's "move or hide hamburger menu")

## v5.87.11

- With a physical keyboard on an RDP session, Enter and Space now go to the remote machine instead of opening Haven's own menus — one stray Enter could previously even drop you out of the session.

⌨️ **The keyboard that drove the wrong computer.** Attach a real keyboard to an RDP session and some keys acted on Haven itself: Enter opened the navigation menu, Space activated buttons, and in the worst case a keystroke threw you out of the session entirely. The cause was that nothing on the session screen ever claimed keyboard focus unless you toggled the *soft* keyboard — which is the one thing you never do with a real keyboard attached — so every keypress went to whatever the system had focused instead. The session screen now takes focus the moment it opens, keeps hardware keys for the remote no matter which of its own controls is focused, and re-takes focus when you tap the screen or dismiss the soft keyboard. Reproduced and verified on a device against a test server: before, Enter+Space kicked Haven off the session with nothing reaching the remote; after, the session stays put and both keys arrive. (#507, pinned down by @pawlosck's "when I can't write, the menu opens every time")

## v5.87.10

- A locked Ctrl or Alt now stays on until you tap it off — it no longer dies after one keypress while still showing as locked.
- The "delete key?" title now shows the count in Bengali, French, Hindi and Portuguese instead of assuming "one" means exactly one.

🔒 **The lock that spent itself.** v5.87.8's double-tap Ctrl lock worked for exactly one keypress: the first Ctrl+C landed, the second sent a bare `c`, and the key sat there blue and inert. Keyboard input passes through two hand-off points and only one of them knew the lock existed — the other cleared Ctrl unconditionally after use, which is also why the indicator (a separate flag) never noticed. Fixing it also settled what "locked" means: v5.87.8 released the lock by itself after two keystrokes; the requester's follow-up said it plainly — locked means every keypress carries the modifier until you tap it off — and that is now the behaviour. Tap for one keypress, double-tap to hold, tap again to release. Watched working on a device: two Ctrl+C's, then a plain `c` after unlock. (#522, caught the day it shipped by @a8645322)

🌐 **Plural titles that assumed "one" means 1.** In Bengali, French, Hindi and Portuguese the "one" plural category covers more than the number 1, so the bulk-delete confirmation title ("Delete this key?") could sit over a count it didn't show. Those four now say the number. (found by the nightly lint run)

## v5.87.9

- The keyboard now really does come back when you return to Haven — the previous fix remembered correctly but Android refused the request; this one was watched working on a device before shipping.

⌨️ **The keyboard restore, round three — witnessed working this time.** v5.87.8 fixed the *recording* half of this bug: Haven correctly remembered that a keyboard was up when you switched away. But the restore it then issued was refused. Android ignores a keyboard request from a window whose input field isn't focused, and the terminal's input view deliberately gives up focus while Haven is in the background (a guard against an Android 16 crash on warm returns) — so the request had nothing to attach to. The half-second flash @paour reported was that refusal happening in real time. The restore now goes through the terminal's own show path, which takes its focus back before asking. Confirmed over adb against both reported gestures — app switcher and straight back, another app and back — with the keyboard still up seconds later, and a keyboard you dismissed yourself staying down. (#515, pinned by @paour's retest and one "tantalizing half second")

## v5.87.8

- The on-screen keyboard comes back when you return to Haven, instead of staying away and leaving the arrow buttons doing nothing.
- Ctrl and Alt now apply to the extra keys above the keyboard, so Ctrl+End, Ctrl+Home and Ctrl+arrow finally do what they say.
- Tap Ctrl twice to lock it on, for shortcuts you need to press twice.
- The address of the machine you connect to over RDP no longer reaches the system log.

⌨️ **The keyboard that didn't come back.** Switch away from Haven and switch back, and the keyboard stayed down — and with it the arrow and control buttons above it, which is how this was first reported. The fix shipped in v5.87.2 asked "is the keyboard up?" at the moment Haven was moved to the background, on the assumption that the answer was still intact there. It isn't: Android takes the keyboard away *as part of* moving the app out, so the answer was always "no" and there was never anything to restore. Haven now records *when* the keyboard went away instead, and treats a disappearance in the last fraction of a second before backgrounding as the system's doing rather than yours. (#515, diagnosed from @paour's logcat)

⌃ **Ctrl that didn't reach half the keyboard.** The extra keys above the keyboard — End, Home, Page Up/Down, the arrows — sent themselves with no modifier attached, whatever Ctrl or Alt you had tapped. Ctrl worked for letters typed on the keyboard proper and nowhere else, so Ctrl+End did nothing but End. All of those combinations now work.

🔒 **Ctrl that stays on.** Tap Ctrl twice and it locks: it applies to the next two keypresses instead of just one, then releases itself. A third tap releases it early, and a locked key is outlined so you can see it's on. Ctrl+C twice to get out of something — the case this was asked for — is exactly one lock. (#522, specified in detail by @a8645322)

🛡️ **One address the log scrubber missed.** v5.87.7 stopped connection details reaching the system log, but an RDP server's address still got through, because the library underneath prints an address as a list of numbers rather than in the usual dotted form — and a scrubber looking for `192.168.1.100` cannot match `[192, 168, 1, 100]`. Both spellings are now scrubbed. (#477)

## v5.87.7

- Fixed the crash where Haven closes itself a second or two after connecting, or when a full-screen program starts.
- Your keystrokes are no longer written to the system log — including anything typed into a `sudo` prompt.
- Clipboard contents are no longer written to the system log either.
- Crash reports now say what actually went wrong, instead of arriving empty or corrupted.

💥 **Haven closing itself.** Two reports, one cause. The terminal library Haven is built on calls `abort()` when it cannot work out where the cursor should go while re-laying out the screen — and `abort()` ends the app instantly, with no error and nothing to catch. It happens during a resize, which is why it struck about a second after connecting, or as a full-screen program laid out its interface, and why it looked like one particular machine was to blame when it was really the size the terminal settled at. (#517 and #526, diagnosed from @Test-Account666's crash dump and @Bearmancer's logcat)

🛡️ **Five more of those, and worse.** The same library aborts on unexpected text, control characters, malformed escape sequences and nonsensical scroll regions — all of it data the *server* sends. Any server, malicious or merely buggy, could have ended your session by emitting the wrong bytes. All six now recover and carry on.

🔑 **Keystrokes and clipboard in the system log.** Every character typed was written to the device log, so a password typed at a `sudo` prompt was captured in plain text; the same went for 50 characters of anything copied in a remote desktop session, the text queued for the AI agent to type, and the arguments of guest commands. All fixed. Logs that people paste into bug reports were the exposure. (#518, found by @skeezmoe)

🔍 **Crash reports that say something.** One reporter's showed ten crashes with no detail at all; another's arrived with a third of it destroyed, because Haven read the system's binary crash record as if it were text. Both fixed: reports now name the signal, and carry the abort message, the app version and the device. (#526, #517)

## v5.87.6

- The status bar now matches the terminal instead of clashing with it — no more white strip above a dark terminal.
- Fixed a stray "%" in the background-opacity help text.
- Groundwork for the keyboard-closing-on-return bug: Haven now records why, so a log can say which cause it is.

🎨 **A white strip above a dark terminal.** If your app theme is light but your terminal colours are dark — Classic Green, Ocean, anything with a dark background — the top of the screen showed a band of app-theme colour with the terminal starting abruptly beneath it. The status bar was following the *theme*, while the terminal follows its own colour scheme, so the two disagreed by design. The status bar now takes its colour from the terminal that's actually on screen, and picks light or dark icons from how bright that colour really is — so a light scheme like Solarized Light gets dark icons rather than invisible ones. (#523, reported by @a8645322)

🔤 **"Below 100%%" in the opacity help text.** A stray escape that was never being processed, in English and all eleven translations.

⌨️ **Why the keyboard closes when you come back to Haven.** Not fixed yet — and worth being straight about that, because the fix I shipped for this in v5.87.2 has been running ever since and doing nothing. Rather than guess a second time, Haven now records whether the keyboard was up when it was sent to the background and whether it asked for it back, which separates the two possible causes. They need opposite fixes, so this is the step that decides which one to write. (#515, from @paour's testing)

## v5.87.5

- Number-pad keys now work in remote desktop sessions — previously they did nothing at all.
- If SSH connections feel slow, Haven now records where the time went, so a log can say which part is slow.

⌨️ **The number pad did nothing in remote desktop sessions.** Not the digits, not the arrows, not Enter, not the operators — every key on the pad was dropped before it left the phone. Invisible if you use a touchscreen, which is why it lasted; obvious the moment you attach a real keyboard. Fixed. (#507, from a report by @pawlosck)

⏱️ **Haven now records how long each part of an SSH connection takes.** This is a diagnostic, not a fix: @frebib reported connections that used to take under a tenth of a second now reliably taking more than one, and there was no way to tell which part had got slow. (#519)

Each connection now writes one line saying how long it spent looking up the address, preparing the session, and doing the SSH handshake — so a log can point at the culprit instead of just saying "it was slow". It deliberately contains no hostnames or usernames, so it is safe to attach to a bug report.

**If SSH connecting feels slow to you**, updating and sending a log would genuinely help. The line begins `connect timing:`.


- Haven no longer writes hostnames, usernames or clipboard contents to the device log.
- If you have shared a log with anyone, it may contain more than you intended — worth checking.

🔒 **Haven was writing private details into the device log.** Connection details — username, hostname, IP address, port — and, worse, **anything copied to the clipboard from a remote session** were being recorded in Android's log. A password taken from a password manager, an API token, a private key: if it went through the clipboard in a terminal session, it was written down in plain text. (#518, thanks @skeezmoe)

**What this does and does not mean.** Since Android 4.1 no other app on your phone can read Haven's log, so nothing was quietly harvesting this. The exposure is **sharing**: the log is captured by `adb logcat` and by system bug reports, Haven displays it in Settings, and Haven asks you to send logs when reporting a problem — including through the crash-report feature added in v5.87.3. The person who reported this had to edit their own details out of a log before it was safe to attach.

**If you have shared a Haven log with anyone** — attached one to a bug report, sent one to someone helping you — it is worth going back and checking what was in it. Sorry; it should not have been there.

Haven still logs enough to diagnose problems. Hostnames and names you chose are replaced with a short marker that stays consistent within one run, so a support log still shows which connection did what without saying where it went. Clipboard contents are simply never logged.

A test now fails the build if anyone reintroduces this, in any of the fifty-odd places it could happen.


- If Haven closes unexpectedly, the crash report is now waiting for you in Settings → Connection log.
- Fixed a crash that a remote program could trigger just by setting a window title.

🐞 **Haven can finally tell you why it crashed.** Two open bug reports have been stuck for days on the same missing piece: the crash log stops at the moment of the crash, right before the part that says *where*. That was Haven's fault. It recorded its log from inside itself, so when it died the recorder died too, and the report the system writes afterwards arrived when Haven was no longer there to read it.

Haven now picks that report up the next time it starts, and shows it in **Settings → Connection log** with a **Copy report** button. If Haven closes unexpectedly, please open that screen and paste what you find into a bug report — it names the exact place the crash happened, which is usually the difference between a fix and a guess. (#509, #517)

Two caveats worth stating. It needs **Android 11 or newer**; on older versions the system simply doesn't offer this, and Haven says so rather than showing you an empty screen and letting you think nothing happened. And it only covers crashes of this specific low-level kind — the sort that close the app instantly, which is exactly the sort that has been hardest to diagnose.

🔡 **Fixed a crash triggerable by a remote program.** When a program on the far end set a window title — or sent one of several other routine terminal messages — containing text Haven couldn't interpret as valid Unicode, Haven closed instantly, with no error and nothing to catch. A window title from a Windows console not set to UTF-8 does this as a matter of course.

Such text is now shown as `�` instead. A terminal that displays a replacement character for a mis-encoded title is behaving correctly; one that vanishes is not.

This was found while investigating #517 and is **not** that crash — that one is still open, and the report above is now the fastest way to solve it.


- Toolbar arrows and other repeating keys no longer stop working after you hold one.
- The keyboard comes back when you switch back to Haven, instead of always hiding.
- Three new terminal colour schemes: Campbell, Modern Dark and Modern Light.

⌨️ **Toolbar arrows could stop working until you closed the session.** Hold an arrow to repeat, tap another one, and the first arrow was dead — it still lit up when you touched it, but nothing reached the shell. Only closing and reopening the session brought it back. (#515, thanks @paour)

Two separate faults caused it, either one on its own enough. Haven was reading the wrong field from the touch event, so once a second finger was involved it never saw the release; and the flag that tells a tap from the tail of a hold was cleared in a place that a fast tap could skip entirely. Both are fixed, and the key-repeat logic now has tests covering the exact sequence that was reported — it had none before, which is how this shipped.

Arrows are what got reported, but Home, End, PgUp, PgDn and custom symbol keys behaved the same way, as did the equivalent buttons on the VNC and RDP screens. All fixed together.

⌨️ **Haven remembers whether the keyboard was up.** Android hides the soft keyboard when an app goes to the background, and nothing brought it back — so returning to a session always found it down, even though you left it up. It now restores what you had, and survives Android killing Haven while it's away. (#515, thanks @paour)

🥽 **The virtual keyboard no longer covers the screen when a real keyboard is attached.** On a Meta Quest 3 with a physical keyboard, every keypress raised the on-screen keyboard over the session. Haven was explicitly overriding Android's own rule that a usable hardware keyboard suppresses the soft one. You can still raise it deliberately from the toolbar. (#511, thanks @sae13)

🎨 **Three more terminal colour schemes**, for anyone who wants a dark theme whose default text is plain grey rather than tinted: **Campbell** (Windows Terminal), **Modern Dark** and **Modern Light** (VS Code). Palettes taken from the upstream projects rather than approximated. Note that the 16 ANSI colours only apply if "Apply scheme palette" is switched on in settings — it's off by default so that full-screen terminal programs keep their own colours. (#516, thanks @connesc)

📄 **Release pages now say what the two downloads are.** Every release lists a full APK and a smaller Terminal one per CPU, and nothing on the page explained the difference. Each release now carries a short guide. (#514, thanks @jeyjai)

## v5.87.1

- Backups now include your authenticator entries. They never did before — restoring onto a new device silently lost them.
- Haven no longer shows settings for features a build doesn't include.
- The lighter Terminal download is now 35 MB, down from 54 MB.

🔐 **Your backups were missing your authenticator codes.** Haven's encrypted backup carried connections, SSH keys, known hosts, port-forwards, tunnels and settings — but not the TOTP entries from the Keys screen. Restore onto a new phone and they were simply gone, with nothing to say so.

That is the worst thing in there to lose. A connection can be retyped and a key regenerated; an authenticator secret means going back to every service and enrolling again by QR, if it even lets you.

They are included now. Old backup files still restore exactly as before — they just don't have the entries in them, because they were never written. **If you keep backups, make a fresh one.**

📦 **The lighter build is a lot lighter: 35 MB, against 54 MB last release and 75 MB for the full app.** The largest thing left in it was the Go library behind cloud storage — but the same file also carries Tailscale, WireGuard and the Proton mail bridge, so removing it would have taken three things with it. It's now built twice, and the Terminal download gets the copy without rclone.

So the Terminal build loses **cloud storage** (rclone remotes) on top of the desktop and media features. Tunnels and mail are unaffected. The full build is unchanged. (#510, thanks @paour)

🔌 **Settings stopped offering what a build can't do.** The Terminal build still listed remote-desktop resolution, GPU stack, compositor shell command and media file extensions — settings for libraries it doesn't ship. They're hidden when the feature isn't there, and the connection screen no longer offers cloud storage in a build without it.

Haven also stops claiming those features to a connected AI assistant. It answered from a fixed list before, whatever the build actually contained.

## v5.87.0

- Fixes SSH connections failing with a NullPointerException on the alternative sshlib engine.

🔑 **SSH connections that died mid-handshake on the sshlib engine now work.** A reporter on a RedMagic 11 Air found that connecting failed with a `NullPointerException` during authentication — working on v5.86.50, broken from v5.86.51. Their log had everything needed, which is the only reason this was found and fixed the same day.

The cause is a good illustration of why release builds break in ways debug builds never do. Haven's release build runs an optimiser that shrinks the app partly by flattening thousands of classes into one unnamed package. sshlib's Ed25519 component asks for its own package name while it starts up — and a class with no package has no name to give, so it got null and threw.

It only happens on devices where Android's own Ed25519 support isn't usable and sshlib falls back to its own, which is why it hit one reporter and not everyone.

The fix keeps that one class's name intact, and it has been added to the check that runs on every release build and asserts these classes survive — so a future change to the optimiser rules can't quietly bring it back. Debug builds don't run the optimiser at all, which is exactly why a check tied to the release build is the only thing that would catch it. (#513, thanks @Slayerx96)

📦 **A round number for the two-download split.** The lighter *Haven Terminal* build arrived in v5.86.53 as an ordinary patch release, which undersold it. This version number marks it. Nothing about the split changes here — the full build and the terminal build are both on the [releases page](https://github.com/GlassHaven/Haven/releases), F-Droid carries the full one, and 6.0.0 stays reserved for when the alternative SSH engine becomes the default (#58).

## v5.86.53

- Haven no longer offers connection types a build can't actually run, and reports what it supports honestly.
- GitHub now also carries a lighter 55 MB build without the desktop and media features. F-Droid keeps the full one, so nothing changes here.

📦 **There are now two Haven downloads on GitHub, and you pick.** The full one is unchanged and is what F-Droid carries. Alongside it is **Haven Terminal** — the same app with the remote-desktop clients, the native Wayland desktop and the media tools left out. It is **55 MB against 75 MB**, and if you use Haven for SSH, terminals, files and storage, you lose nothing you were using.

What it drops: RDP and SPICE, the native Wayland desktop, and media conversion, preview and streaming (which also removes video previews in the file browser). What it keeps: everything else, VNC included — that client is written in Kotlin, so a Linux desktop you run in the guest and view over VNC still works.

The files are named `haven-<version>-<abi>-terminal-release.apk`. Both are signed with the same key, so you can install either over the other without losing your connections, keys or Linux guest. They carry the same version number, though, which means an updater won't offer to move you between them — switching is a deliberate download.

If you are on F-Droid, nothing changes and nothing is asked of you. (#510)

🔌 **Haven stops offering things it can't do.** The new-connection screen listed RDP and SPICE regardless of whether that build included them, so on the lighter build you could get three screens into creating a connection before meeting "native library failed to load". Those entries are now shown only when the build can honestly run them. Connections you already have still open and still show their own type.

The same honesty reached the agent interface: a connected AI assistant asked Haven what it supports and was told "rdp, spice, ffmpeg" from a fixed list, whatever the build contained. It now answers from what actually shipped.

And an error message that was quietly wrong: a missing Wayland desktop always said it "requires an arm64 device". True when the library is missing because your phone isn't arm64 — misleading on an arm64 phone running a build that simply omits it. It now says which of the two happened.

## v5.86.52

- The download is 9.3 MB smaller — 84.4 MB to 75.0 MB on arm64.
- Release notes now start with a summary like this one, so there is something short to read.

📦 **The same app, 9.3 MB less to download.** A reporter pointed out that an 80 MB download every few days adds up, and asked for a stripped-down build. Measuring the APK first turned up something better: two of its largest files were nearly the same file twice.

Haven ships `ffmpeg` and `ffprobe`, the two programs behind media conversion, previews and streaming. They were 23.7 MB and 23.6 MB — and almost all of that was one shared body of codec, format and filter code, compiled into each of them separately. Building that code once as a library both programs link against leaves 345 KB and 167 KB of actual program.

Nothing about what the app can do changes. Every codec, filter and container is still there, and the conversion path was exercised on a phone — x264, x265, MP3, Opus, scaling and media probing all encode and read as before.

That is 11% off the download for everyone, including people who use the desktop features. The stripped-down build the reporter asked for is a bigger change and is still being looked at; this was the part worth doing first. (#510)

📄 **Release notes you can read in ten seconds.** The same reporter noted the notes are long enough that nobody reads them. They now open with a few bullets, and F-Droid's "What's New" shows those instead of the first 500 characters of an essay. The reasoning stays underneath for anyone who wants it — several bug threads link back to it. (#510)

## v5.86.51

💥 **Fixed: Haven crashed after saving in `crontab -e`** (#509, thanks @ash-945). The crash was a native one — the C++ terminal being freed by the garbage collector's finalizer while a call into it was still running. Reproduced and fixed in termlib: every native call now holds the lock for its whole duration, and taking the lock away makes the crash come back, which is the evidence that it is the right fix.

Terminals whose session has ended are now closed rather than left to the finalizer, so the race has less to happen in.

🔑 **Authenticator entries can be renamed.** Enrol one client on several routers and you get entries identical down to the issuer, identifiable only by trying a code somewhere. SSH keys have had rename since #231; TOTP now does too.

📂 **The Keys screen starts collapsed, except the codes.** Authenticator codes are what you open that screen to read; the rest is reference material. If you deliberately expand everything, that is remembered.

🐚 **"New plain shell" now works on SSH tabs, not just local ones.** It opens a shell with your session-manager preference bypassed — the point being to escape a multiplexer, so it belongs where the multiplexer is: an SSH profile wrapped in tmux.

The terminal changes are not yet exercised on a device; the unit tests for the modules they touch pass.

## v5.86.50

🔒 **Your Windows account name and your server's address are out of the remote-desktop logs.** A reporter has now redacted his own account name by hand from three separate log attachments, and asked for the address and port to go too. Haven had been redacting the username since v5.86.46 — at its own log lines. The ones that kept leaking belong to the RDP library underneath, which prints whole protocol messages when logging is turned up, and two of those messages carry the logon name and the server address verbatim.

Redacting each place a name might appear is a game you lose eventually, so this does it at the other end: every line the RDP engine writes now passes through a filter that removes the values Haven already knows — your username, domain, password, the host you typed, any proxy host, and the address it resolved to. Anything the library starts printing later is covered without anyone having to notice it.

What survives is shape rather than substance: `<ipv4>` or `<hostname>`, and a port only as "non-default". That is deliberate — a name that had to resolve versus an address that did not is the difference between a DNS failure and a routing one, and that distinction is what these logs are read for.

The reporter's log is the test. The two lines he flagged are now fixtures in the test suite, and removing the filter makes them fail. His remaining 8,407 lines were swept for anything else identifying and came back clean.

Still in the clear, and worth saying rather than leaving to be found: non-RDP connections log their host and port unredacted. Same leak, different part of the app.

🔍 **A remote-desktop log line that read like a measurement when nothing had been measured.** The performance probe added last release printed `alloc+copy of 0KB took 0us` when it had not run at all — which reads as "copying is free", the exact opposite of what it means. Against a Windows 11 server it never runs, because Windows sends ordinary desktop updates as progressive images rather than H.264 even with AVC420 switched on.

It now omits the clause instead of printing zeros. The test that was supposed to catch this only checked the path where the probe *does* fire, so it could never have failed — that is fixed too.

🔊 **Guest audio latency is now measured rather than argued about.** A reporter proposed three progressively larger rewrites of the audio path to cut delay. Before building any of them, this release logs the two numbers that decide which one is even worth building: the size of the playback buffer in milliseconds, and whether the loop spends its time waiting for the guest to produce audio or waiting for the phone to play it.

Reading the code first already turned up one number worth knowing: the playback buffer's floor is 341 ms at CD-quality stereo. No change of transport can get underneath that. No behaviour changes here — this is the measurement that picks the fix.

## v5.86.49

💾 **USB flash drives that never worked on some phones now get their VM engine installed.** A reporter's drive failed with "VM didn't reach a login prompt in 420s" — 1.7 seconds after starting — and did the same on three different drives, which is what ruled the drives out.

Haven runs a small Linux VM to talk to a USB drive, and installs that VM engine into your Linux guest the first time it needs it. There were two ways into that boot, and only one of them ran the install. His went through the other, every time, so the VM launched on a guest with no engine and died instantly — reported as a seven-minute timeout, because that is what the wait reported for everything.

The check now lives in the step that actually starts the VM, so nothing can reach it without going through the check. If the install then fails, you get your package manager's own reason instead of a timeout.

🔑 **SSH output loss on the experimental engine is fixed.** If a command's output arrived while nothing was reading it yet, it could be discarded when the channel closed — whole stdout or stderr gone, or a large transfer cut short. A shell that wrote and exited quickly could lose everything, which showed up as a blank terminal instead of the error explaining why.

Fixed upstream in the SSH library and picked up here. Measured on the same machine before and after: 1000 commands lost 11 stdouts, 12 stderrs and truncated 3 of 200 large transfers before, and none after. The workaround Haven carried for it, and the test retry that hid it, are both gone — a retry on a real defect is a temporary measure or it is a blindfold.

This affects the opt-in alternative SSH engine only; the default engine was never affected.

🔍 **Hardware-key sign-in failures now say why.** When a key held in OpenKeychain — and through it a YubiKey or similar — refused to sign, Haven's log showed the request going out and then nothing at all, followed by a generic authentication failure. Three unrelated causes look identical from inside that silence. The reason is now recorded, along with which prompt in the sequence it reached: permission, key chooser, or PIN and tap.

That is a diagnosis rather than a cure. It is what makes the next report solvable instead of another round of guessing.

## v5.86.48

⚡ **Remote desktop colour conversion is roughly three times faster, and the next log will say where the rest of the time goes.**

A reporter's KDE session at 2560x1440 was running at 6.6 fps, and his log carried the timings that split the frame up. 68 ms of every frame was going into converting the decoded picture to screen pixels — a step that had already been moved out of Kotlin and into Rust, and was still the second largest cost in the frame.

The reason turned out to be the shape of the loop rather than the arithmetic: it appended the result one byte at a time, which at his resolution is 14.7 million append operations per frame, each one re-checking whether the buffer needed to grow. Writing into the buffer directly instead measured **24.5 ms → 7.9 ms** on a desktop, built the same size-optimised way the shipped library is. The output is byte-for-byte identical — the colour tests pass unchanged.

Those are desktop numbers, and a ratio rather than a promise. What it is worth on a phone has to be measured on a phone.

🔍 **A measurement, not a fix, for the largest remaining cost.** The same log showed the hardware decoder taking 6–8 ms and the frame packing 2–5 ms, inside a round trip that Haven measured at 83 ms. So around 72 ms per frame is spent handing the frame between Haven's Kotlin and Rust halves rather than doing anything with it.

There are two plausible reasons for that, and they call for opposite fixes. Rather than guess, this release measures the one thing that separates them — what it costs *your* device to allocate and copy that many bytes — and prints it alongside. If you have been sending remote-desktop logs, the next one answers it.

## v5.86.47

⌨️ **Two keyboard and mouse bugs in remote desktop, both found by one reporter's measurements rather than his symptoms.**

**Keys repeating forever, and buttons needing twenty presses.** Every discrete input — key down, key up, button press, button release — was dispatched on its own background task from a *pool* of threads. Nothing guaranteed the order they ran in, so a key release could reach the guest ahead of its own press. A guest that receives release-then-press is left holding the key down: it auto-repeats until some other key arrives, which is why pressing Tab appeared to "fix" it. The same inversion on a mouse button gives a click the guest never sees. Pointer *movement* was unaffected — it is a stream of positions where a swapped pair is invisible — which is exactly what the reporter observed and what identified the cause. Input now goes out in the order it was made.

**AltGr typed nothing on non-English layouts.** All four right-hand modifiers — Alt, Ctrl, Shift and Win — were being sent as their left-hand twins. A reporter ran `showkey` on his guest's console and read back scancode 56 for AltGr; 56 is 0x38, which is *left* Alt. On a Polish layout that meant AltGr+o produced nothing instead of ó, because the guest had been told he pressed a modifier that composes nothing. Right Ctrl, Alt and Win are now sent E0-prefixed as the separate keys they are, and right Shift as its own code.

This fixes what Haven sends. Whether an accented character then appears still depends on the guest having that keyboard layout loaded.

## v5.86.46

🔒 **Haven's logs no longer contain your account name** — and if you have ever attached one to a bug report, it did.

A reporter on #477 deleted three log attachments mid-investigation after noticing his Windows account name was in every one. He was right, and it was in more places than he found: **six**, across remote desktop, file sharing and hardware-key authentication. Haven asks people to attach these logs to public issues, so anything written into one is published.

Remote-desktop logs now record the name's *shape* instead of the name — its length, and whether it is an email-style or domain-style login. That much is kept on purpose rather than blanked: a bug earlier this year turned out to be the authentication library cutting `me@example.com` short at the `@`, and "does this name contain an @" was the question that identified it. Two different names of the same shape now produce identical text. File-sharing and hardware-key logs drop the name entirely.

**Passwords were never in there.** They are not logged, and the underlying protocol library deliberately leaves them out of its own diagnostic output. The account name was the exposure — and it was enough to stop someone sharing the evidence needed to fix their problem, which is the part that actually cost something.

This is not a setting. An option would leave the unsafe behaviour one tap away, and someone would post a log from it. If redacting ever costs a diagnosis, the fix is to add the specific detail that case needs, the way the email-style hint above was added. (#477)

## v5.86.45

🖥️ **Windows remote desktops stop looking pixelated** — and the honest version of this is that v5.86.43 caused it.

That release stopped Windows hanging up on the modern graphics pipeline. It worked — a reporter's session went from 24201 old-style updates to none. But the modern pipeline had two defects sitting in it that nothing could reach while every Windows session was falling back to the old one. Both are now fixed, and both were found in his logs rather than here.

**Part of the picture was being thrown away.** Windows sends some regions as a *difference* against the previous version of that same region — 137500 of them in one session. Haven did not implement that and skipped them, leaving the older, coarser version of each region on screen. That is what "pixelated" was. They are now decoded.

**Cached tiles were being discarded.** When Windows reconfigures the display mid-session, Haven was throwing away its cache of tiles the server still believed it had. The server then said "redraw that cached tile here" 221 times and nothing was drawn, leaving each of those rectangles holding whatever was underneath.

The second one is worth a note on how it was found: I suspected it a day earlier and **could not confirm it** — my own Windows machine only ever reconfigures the display at the start of a session, before the cache holds anything, and a fifty-second test showed zero misses in over a thousand cache operations. It needed a *second* reconfiguration arriving mid-session with a full cache, which his log had and mine never did.

Difference decoding is checked against real Windows output, which is the only place it exists — the open-source server everything else here is tested against never produces it. The decoded frame matches a fresh full repaint to within rounding: of 7068 differing pixels, 72% differ by 8 or less, and every larger difference falls in five tiles out of 527, all in the taskbar — the clock and weather widget, which genuinely changed between the two captures. It has **not** been compared pixel-for-pixel against another decoder. (#477)

🔁 **A single network blip no longer kills a release build** — the last release failed fetching one pinned source archive:

```
curl: (35) OpenSSL SSL_connect: SSL_ERROR_SYSCALL
```

with a retry already configured on that download, having retried zero times. `curl`'s retry option covers a narrower set of failures than it reads like — timeouts and certain HTTP codes — and a TLS handshake failure is not among them. So the retry that existed specifically to absorb network flakes could not absorb this one. Measured rather than assumed: against a deliberately failing endpoint the old flags give up in 0 seconds, the new ones take 4. Applied to all three places Haven downloads pinned sources.

## v5.86.44

🎞️ **The slow remote desktops: the biggest cost is gone from where it was** — a reporter's logs finally showed where a frame's quarter-second actually went, on a 1920×1080 H.264 session:

| | |
|---|---|
| the phone's video decoder | 9–25 ms — the real work |
| converting its output to screen colours | 27–109 ms |
| handing the finished frame from Java to the native side | 87–112 ms |
| drawing it | 1–3 ms |

About 25 ms of a ~250 ms frame was doing anything useful. The two biggest items sit on the same path and shrink for the same reason, so this is one change rather than two: the colour conversion now happens on the native side, and what crosses between the two is the video decoder's own output rather than the finished picture — **3.11 MB instead of 8.29 MB per frame**, so there is 2.67× less to allocate and copy every time.

The drawing step is untouched. At 1–3 ms it was the other suspect, and measuring it is what ruled it out — worth saying, because it is the one that could have been "optimised" for no gain at all.

The bar for the change was **identical pixels**, not similar ones, so the new conversion is checked against output captured from the old one — including a full-brightness-range frame compared by digest, because the first check turned out to be too small to notice a one-off rounding difference.

**What is not established: whether this makes it faster on a phone.** It cannot be measured here — the only server that speaks this codec needs a desktop session this machine does not have. The per-frame report now breaks the conversion out separately, so the next log will say plainly whether the move paid off. If it did not, that will be visible immediately rather than assumed. (#466, #477)

🔌 **A USB drive that fails instantly no longer claims it waited seven minutes** — a reporter on GrapheneOS got "the VM didn't reach a login prompt in 420s" **1.7 seconds** after plugging a flash drive in, which sent them looking for a slow boot instead of a crash.

The wait behind that message ends for two unrelated reasons — the deadline passing, or the helper VM dying — and reported the deadline either way. Meanwhile the VM's own output, the one thing that would identify the crash, was being captured and shown to nobody.

It now says which of the two happened, how long it actually took, and quotes the VM's last words. This does not fix the underlying failure; it makes the next report able to say what the failure is. (#506)

## v5.86.43

🖥️ **A remote desktop stops throwing away part of the picture** — Haven refused any screen update whose image was *taller* than the area it was meant to fill, while happily accepting one that was wider. One VirtualBox session was discarding **53915 updates — 51% of everything the server sent**, which is enough for a window to sit there looking frozen while the clock beside it keeps ticking.

Nothing justified the difference. The code behind that check already handled a taller image correctly: it takes only as many rows as the destination needs, and for a bottom-up image it reverses first, so the rows it keeps are the top of the picture. It was ready to do the right thing and was being stopped at the door. The reference client, FreeRDP, does not check either dimension — it decodes at the image's own size and copies out just the part it wants.

Verified against the path it touches rather than only in tests: the same VirtualBox desktop paints the same 941551 pixels before and after with zero discards, and two consecutive captures differ only in the 124×72 box holding the clock.

Whether this is what that reporter was hitting is **not** established — their exact geometry has never been captured, and it could still be one of the other two rules. What is fixed is a rejection that was wrong on its own terms. The reporting added in v5.86.41 will say which. (#422)

🤖 **Two things an AI agent could not see about Haven, it now can** — the desktop-install progress it polls now says *which* desktop is installing rather than only that something is, and it can switch on the per-session transport tracing that fills the connection log.

The second one mattered more than it sounds: the decode breakdown, the negotiated graphics capabilities and the discarded-update detail behind the three open remote-desktop investigations exist *only* in that log, and an agent could read the log but had no way to turn on the thing that writes it. Every one of those diagnostics had to be run by hand. (#502, #466, #477, #422)

## v5.86.42

🖥️ **The stop button on a VNC desktop actually stops it now** — stopping a desktop kills the launcher and then sweeps up the VNC server, which survives on its own. That sweep looked for the server by asking the system for a process list and filtering on the display number — but that listing prints process *names* and no arguments, and the display number is only ever an argument. So it matched nothing, on every device, on every run, since the day it was written. It found nothing to kill and killed nothing, which is exactly the "I press terminate and nothing happens" reported.

The equivalent sweep for the other desktop type had already been moved off process names for a related reason; the same reasoning had simply never been carried across. Both now look in the same place. Stopping display 1 also no longer risks taking 10 and 11 with it. Raised by @sugerpersion on #501. (#501)

🐧 **A shell in the Linux guest is bash, if the guest has bash** — it was always the minimal shell, which on Debian is dash and on Alpine is busybox, even on a guest with bash sitting right there. Haven now asks the guest which it has. Distros without bash are unaffected and behave exactly as before. Raised by @sugerpersion on #501. (#501)

🖥️ **Starting one Linux desktop no longer makes all the others look like they started too** — the install progress said which *step* was running but not which desktop it belonged to, so every row in the list showed the same spinner and it read as all of them having been launched at once. Each row now answers for itself. Install buttons still go inactive across the board while any install runs, because there is only one package database and a second install would collide with the first — but that is now a separate thing from the spinner rather than the same flag doing both jobs. Raised by @sugerpersion on #502. (#502)

⏱️ **A desktop install can no longer wedge forever** — one step compiles a VNC server from source in the guest, and it waited for that with no limit of any kind. Worse, it waited for the *output pipe* to close rather than for the command to finish, so a stray background process still holding that pipe kept Haven waiting long after the work itself was over — which matches the report exactly: the install sat there while nothing at all was running inside the guest.

It now waits on the command, with a 20-minute limit. Long, deliberately: on a phone this genuinely is a multi-minute compile and cutting a working build short would be worse than the bug. Every other step is untouched and still waits as long as it takes — putting a limit on a package install would turn a slow connection into a failure. This step was always best-effort, so a limit costs nothing. Raised by @sugerpersion on #503. (#503)

🔑 **A key held in OpenKeychain is no longer offered where it cannot be used** — its stored bytes point at a key inside OpenKeychain rather than being key material, so handing them to the SSH library could only ever fail, and did, once per connection. The rule that should have caught it existed and was right; a second copy of it elsewhere had lost half its meaning. Found by @onatio22 on #487, whose log showed the rejection sitting between two connection attempts. The reconnect problem reported alongside it is not fixed. (#487)

## v5.86.41

🖥️ **Windows remote desktops get their modern graphics pipeline back** — with H.264 turned on, which has been the default since 22 July, Haven told a Windows server it could do H.264 and nothing else about how it wanted the screen sent. Windows responded by hanging up on the modern graphics pipeline half a second into every session, and the whole connection then fell back to the old bitmap method for as long as it lasted. No H.264, no progressive refinement, no ClearCodec — the very things the last several releases have been improving.

Nothing announced this. The picture still arrived, just by the slowest route available, which is why it read as "Windows is noticeably slower than other clients" rather than as a fault.

Found in a pair of logs from @skeezmoe on #477: same phone, same computer, two sessions minutes apart — one ran at 33 to 51 frames per second, the other sent twenty-four thousand old-style bitmap updates instead. Reproduced against a Windows 11 machine here and narrowed to a single bit in a single capability word: asking for H.264 *on its own* gets the channel closed, and asking for it alongside any other option is accepted. Why Windows refuses the one and not the other is genuinely unexplained — the message is byte-identical apart from that word — so this ships as a measured behaviour, not as a theory.

This may also be the reason @ZGLinus saw an entirely black screen with H.264 on back in July (#418). Unconfirmed on their Windows version. KDE and other Linux servers were never affected — they always accepted it. (#477, #418, #425)

🔎 **A remote desktop that discards half the picture now says so** — a VirtualBox session on #422 threw away 53915 screen updates, 51% of everything the server sent, and the log recorded only "invalid declared destination" over and over. It named neither the region nor which of three rules rejected it, and over half of that reporter's 24 MB log was that one line repeated, burying everything else in it.

It now reports the region, the sizes involved and the rule that failed, once and then every five hundredth. No visible change — this is what makes the next report solvable. Haven also now records which graphics settings a session actually ran with, after two logs turned out to be labelled one way and negotiated another. (#422, #477)

## v5.86.40

🖥️ **Windows remote desktops look right at last — the haloing around text is gone** — with H.264 turned off, a Windows desktop sends each part of the picture roughly first and then sharpens it over the next few messages. Haven drew the rough version and threw every sharpening pass away, so text kept a dark halo around every letter and smooth areas came out blotchy. That is the "lots of artifacts" reported on #496.

Haven now decodes the sharpening passes, and this is on by default.

It was off because nobody had ever checked it against a real Windows desktop, and the fear was that decoding it wrongly would look worse than not decoding it at all. So it was checked: connected to a Windows 11 machine, an *idle* desktop turned out to send more than a thousand sharpening messages in thirty seconds, and dropping them is exactly what produced the haloing. Decoding them gives clean text, no errors, and a picture that matches what the desktop actually looks like.

The cost was measured rather than hoped for: about twice the decoding work — from a small base — and roughly 12 MB more memory at this screen size. Along the way this also fixed a leak that would have arrived with it, where that memory was never released when a remote desktop changed resolution. (#496, #418)

⌨️ **Haven no longer pretends to send characters a server won't take** — VirtualBox's remote desktop accepts only ordinary key presses, not the separate mechanism Haven used for characters with no key of their own, like accented letters and emoji. It was discarding them, and Haven had no idea: nothing failed, nothing was logged, the characters simply vanished.

Normal typing was never affected — letters, digits and punctuation go the other way and always worked. But now the unusable ones are recognised and reported instead of disappearing silently. They still cannot be delivered to that kind of server; Haven just stops pretending otherwise. (#422)

🔎 **Groundwork for the slow remote desktops** — a reporter's measurements finally showed where the time goes on a laggy 1080p connection: decoding each frame, not drawing it. Drawing takes under 3 milliseconds; decoding takes 120 to 240. So the drawing-speed work of the last few releases was never going to help them, which is worth saying plainly.

This release adds the measurement that narrows it further — separating the video decoder's own time from the colour conversion afterwards — so the next fix can be the right one rather than a guess. No change you will notice yet. (#466, #477)

🖥️ **A remote-desktop compatibility fix, corrected** — v5.86.38 taught Haven to accept a message whose stated length is smaller than the message itself, which is what VirtualBox sends. Review of the same change upstream found it was too permissive: it also accepted a message claiming *zero* length, which is malformed rather than merely miscounted. Narrowed. VirtualBox is unaffected. (#422)

🖥️ **Linux desktop graphics keep working after a system update** — Haven builds a patched graphics driver inside the Linux guest for GPU acceleration. A guest system update cannot delete it, but it could leave it stale — silently paired with a newer driver it no longer matches — and nothing rebuilt it. Now the version is recorded and a mismatch rebuilds. Raised by @sugerpersion on #441, whose objection was half right and found a real bug. (#441)

## v5.86.39

🔑 **Keys from OpenKeychain can be imported again** — a reporter with a YubiKey could not add one: "The key provider refused the request", a couple of seconds after the prompt opened, and nothing in the message to act on. Nothing was wrong with their key, their card, or their permissions — they had already checked all three, which is what made this findable.

Two faults, both Haven's.

**Haven was throwing away the answer.** When OpenKeychain needs to ask you something, it hands Haven a prompt to show, and when you have answered it, it hands back Haven's own request *with what it learned added to it* — the key you picked, or the result of unlocking the card. That returned request is the answer, and it is what the next call has to carry. Haven kept only "did that come back OK?" and dropped the rest. So it asked again with the same empty request, and OpenKeychain, quite correctly, asked the same question again.

**And Haven only ever answered one question.** It handled a single prompt and treated the next one as a refusal — though OpenKeychain routinely asks more than once, and asks something different each time: permission to talk to Haven, then which key you want, then the PIN and a tap on the card.

Together those made the import impossible to complete, and made the failure look like a flat refusal with no explanation: a "please ask the user" reply carries no error with it, so once Haven had decided it was a failure there was nothing to report and it fell back to a generic sentence.

Both are fixed, and not just for picking a key — the passphrase and card-unlock prompts answer by the same route, so signing needed it too.

Separately, when a provider does refuse for a real reason, Haven now says what it was — "that key has no authentication subkey", "no key with that id", "incompatible API version" — instead of the same generic sentence every time, and an unrecognised reason prints its code rather than disappearing.

Honest limit: **not verified on a device.** The sequence is read off OpenKeychain's own source rather than guessed, which is better than it was, but nobody here has run it against a real card. (#487)

🖥️ **A remote-desktop warning pointed at a settings screen that does not exist** — when Haven skips picture-refinement data it cannot decode, it says so, and tells you which setting turns that decoding on. It named "Settings → RDP". There is no RDP section — the switch lives under Diagnostics. Anyone who hit the warning and went looking would not have found it. (#496, #418)

📊 **Verbose connection logging now admits it covers RDP** — the setting's description listed SSH, Mosh and ET. It has covered RDP since March, and RDP is now where it matters most, because that is where the frame timings for a slow remote desktop turn up. (#477)

## v5.86.38

🖥️ **RDP on VirtualBox: the connection now completes instead of failing at the last step** — a reporter on v5.86.37 could not connect at all. The session got all the way through the handshake and then stopped on the final message of it, with "not enough bytes: received 18, expected 26".

Nothing was missing. That message is the tail end of a check comparing the size a message *claims* against the size it *actually decoded to* — the same misleading error that sent the last two releases down the wrong path. VirtualBox's server states the length of that final message as 18, which counts its two headers and forgets the 8 bytes of content following them. All 26 bytes had arrived.

v5.86.36 taught Haven to skip a message like that and carry on, but only once a session was running. This one arrives while the connection is still being set up, before there is a session to carry on with — so the connect failed outright, every time. The fix therefore sits in the RDP library itself, where it covers both: a length that under-states a message is now believed no more than it deserves to be, and the message is used as received. A genuinely short message is still rejected, because that fails earlier for a different reason.

Confirmed by rebuilding both reporters' exact messages — this one and the 8565-byte one from the earlier report — and watching them go from their reported errors to decoding cleanly. Both ship as tests. (#422)

📡 **Mosh no longer gives up on reconnecting after one bad moment** — a reporter's log showed Haven correctly noticing a dead session, scheduling a reconnect, trying it fifteen seconds after the network came back, failing to look up the host name, and then never trying again.

The host name was a router-local one that had worked when the session was first opened. It failed once, most likely because Android had not yet picked up the DNS server from the network it had just rejoined. One transient miss ended automatic reconnection for good.

The reason it was permanent: the retry schedule could only be started by a session *dying*. When the reconnect's own attempt failed, that was logged and dropped — and there was no session left to die a second time, so nothing could restart the sequence. A failed attempt now re-enters the same bounded schedule as before: three tries, backing off, then it stops and waits for you.

This makes Haven recover from that stall. It does not stop the stall happening — that half of the report is still open, and needs a capture from the server side. (#421)

📊 **Remote desktop timings you can actually send** — when a remote desktop is laggy, the numbers that say *why* — frame rate, and how long each frame spends being decompressed, decoded and drawn — were written only to the Android system log, which needs a cable and a terminal to read. So the people best placed to report a problem were the least able to measure it.

Those numbers now also appear in the connection's verbose log, which is already in the Audit Log and already copyable. If you have reported a laggy RDP session, this is the thing worth pasting next. (#477)

⚡ **A wasteful copy removed from the H.264 remote desktop path** — every decoded frame was being duplicated on its way out of the decoder: about 8 MB per frame at 1080p, roughly 250 MB a second of throwaway work at 30 frames per second.

Being honest about what this is: real waste that is now gone, and almost certainly not what anyone reporting remote desktop lag is actually seeing. Expect to notice nothing. (#477)

## v5.86.37

🖥️ **Remote desktop picks up a batch of upstream fixes, including one that could close the app** — Haven's RDP engine is the IronRDP library, and Haven had been using its published releases. The current published release has a fault where a picture update whose stated size disagrees with the area it is painting into writes past the end of the display buffer, which stops the app rather than the connection. That is one of the two crashes reported in #422. It is fixed upstream, but there is no published release carrying the fix, and waiting for one meant knowingly shipping a crash — so Haven now builds against the fixed upstream code directly, at a fixed point that cannot move underneath it.

The same change removes a private copy of one IronRDP component that Haven had been carrying for months to hold three local patches. Two of those are now upstream — one of them replaced by a better version than ours, which correctly refuses a malformed message our own patch would have accepted. Only one patch remains, and it is an open pull request.

Also fixed here: the x86-64 build of the video engine failed to compile, because the tool it uses to assemble that processor's code was missing from the build machine. Only x86-64 was affected — phones and tablets were never at risk — and it was caught before release. (#422, #493)

🖥️ **RDP on VirtualBox: the last two releases fixed the wrong thing, and one of them made it worse** — v5.86.34 told you Haven had learned to "rejoin a large message that VirtualBox had split across two network reads". That was wrong. Nothing was ever split.

The error Haven was reading says "not enough bytes", and it does not mean what it sounds like. It is the end of a check that compares the size a message *claims* to be against the size it *actually decoded to*, and the two numbers in it are those two sizes — not an amount received and an amount still expected. VirtualBox sends a complete message that under-states its own length. Everything had already arrived.

So Haven spent two releases waiting for a second half that did not exist, and then stitching the next unrelated message onto the end of it. That stitched-together result was handed to the decoder labelled as the wrong kind of message, which produced a fresh error and ended the session — five thousandths of a second after the "fix" ran. A reporter's log caught it doing exactly that.

Haven now skips the one message it cannot read and keeps the session, which is what going fullscreen on a VirtualBox desktop needed all along. You may see a brief cursor glitch where a message was dropped. If a hundred messages in a row fail, it still stops with an error, because a frozen picture and no explanation is the worse outcome.

The wrong reading was settled by rebuilding the reporter's exact 8565-byte message by hand and confirming it reproduces their error with nothing missing. That reconstruction ships as a test, so this cannot quietly regress. (#422)

🛡️ **A fault in the remote-desktop decoder no longer closes Haven** — a second crash in the same reports had no error message at all: Haven simply vanished. The remote-desktop engine was built so that any internal fault stopped the whole app instantly, which is why it took Haven down rather than the connection. That is now contained — a fault of this kind ends the affected connection and tells you, and everything else keeps running.

Two honest limits. This costs about a megabyte of app size, which is the price of being able to recover at all. And it is a safety net, not a repair: the specific fault suspected here is in the shared RDP library, upstream have since fixed it, and Haven will pick that up when they publish it. (#422)

📦 **Everything in the app is now built from its source, not shipped as a pre-built file** — Haven used to carry twenty-five pre-built binaries in its source code, 206 MB of them, including the entire video engine. Nothing rebuilt those files, so what you installed from GitHub could quietly drift from what the source said. F-Droid never had this problem, because F-Droid always rebuilds from source — which meant their builds and ours were genuinely different artefacts, and theirs were missing pieces ours had.

All of it is now compiled during the build, from pinned sources with verified checksums. One file remains, and it is tracked. What kept this undone was a cost estimate that turned out to be about twenty times too high: the video engine takes under three minutes to build, not the hour it was assumed to. Nobody had measured it. (#493, #469)

📶 **Haven tells you when your phone, not Haven, cut the connection** — some phones stop background apps from using the network while leaving them apparently running, so a session died seconds after you switched away with no explanation and nothing in the logs to blame. When a connection drops right after Haven goes to the background, the connection log now says so and points at the specific setting on your make of phone. Haven cannot see those vendor switches directly, so this is worded as the likely cause rather than a certainty. (#495)

🔗 **Opening a connection link twice in a row works** — a link handled while Haven was already running could be delivered along two paths at once and open two sessions, and a link naming a connection that no longer exists no longer fails outright when it also names a host. (#305, #486)

## v5.86.35

🖥️ **App windows on a Debian 13 guest stop crashing** — opening an app in its own window failed roughly one time in three, and when it failed there was nothing on screen to say why. The cause was not in Haven: Debian 13 ships wayvnc 0.9.1, the piece that turns the guest's screen into something Haven can show, and that version crashes. Upstream declined to fix a version that old, and 0.10.1 does not crash.

Debian 13 will not move to 0.10, and the newer version is packaged only in Debian's testing archive — which is a moving target, so pulling one package out of it onto a stable guest can leave that guest unusable later. Haven now compiles wayvnc 0.10.1 from source inside the guest instead, when it sets up a nested-Wayland desktop and finds the installed version too old. It touches no distro package, so there is no way for it to damage a guest.

This costs a few minutes and a compiler the first time, on guests that need it — and nothing at all on guests that already have a new enough wayvnc, where the check takes under a second. Measured on a phone: eight app-window launches, eight connected, no crashes, against roughly one failure in three before.

Two limits worth stating. **An existing desktop keeps its old wayvnc** until you reinstall it — or run `sh /usr/local/share/haven/wayvnc-build/build.sh` in the guest terminal yourself. And this fixes the crash; the freeze some people saw on the first frame was never reproduced here, so if video still freezes without a crash, that is a separate problem and worth reporting. (#473)

🤖 **The agent endpoint repairs itself without you switching back to Haven** — if the MCP endpoint's listener died, Haven only noticed when you returned to the app or the network changed. For an AI app running on the same phone that is exactly backwards: switching to that app *is* what puts Haven in the background, and a connection over the phone's own loopback never causes a network change. So the one setup that needed the repair most could never trigger it. Haven now re-checks on a timer for as long as the connection notification is showing.

Being straight about the limit: this recovers an endpoint whose listener has died. It cannot help when the phone's system has frozen Haven outright, because the timer is frozen with it. (#494)

🔒 **An approval you gave after the agent gave up waiting is no longer wasted** — when a tool needs your approval every time, and the AI app's own timeout is shorter than the time you take to answer, the approval was meant to be held so the app's retry of the *same* action goes through instead of asking again. It never was: the approval was filed under one key and looked up under another, so it never matched, and every retry asked again. This has been broken since it was added. It matters most with an agent on the phone itself, where the approval cannot even be shown until you switch back, so the app is always the one to give up first. (#494)

## v5.86.34

🖱️ **RDP: the pointer moves on the server the way it moves under your finger** — while the remote screen was busy, a drag reached the server as a handful of jumps rather than a continuous movement. Input was sent once per pass of the session loop, and every pass also decoded a frame, so input left only as often as frames arrived. Measured against a test server, sixty pointer positions a second were arriving in three and a half bursts — about seventeen at once, then a quarter-second of nothing.

Sending input no longer waits for decoding. On the same measurement, all sixty positions a second now leave as they are made, and the picture arrives no more slowly for it. The effect is largest exactly where it was worst: the heavier the remote screen is to decode, the more this was costing you, which is why it was more noticeable with H.264/AVC420 switched on.

Worth being straight about what was checked: this was measured against a FreeRDP test server on a desktop, not on a phone against Windows or KDE, and not through the phone's hardware video decoder. If pointer movement still differs between AVC420 on and off for you, that is worth reporting — it would mean some of the coupling remains. (#477)

🖥️ **RDP: a fix for sessions dropping on VirtualBox now also covers reconnection** — Haven already knew how to rejoin a large message that VirtualBox had split across two network reads, but only during a settled session. The same split during a *reconnection* — which is what happens when the remote desktop changes size or 3D acceleration is switched on — still ended the session. That path is now handled too. This one is reasoned from the crash reports rather than reproduced here, since it needs a VirtualBox host to trigger. (#422)

## v5.86.33

🔗 **Terminal links: a fix from the last release was joining lines it shouldn't** — v5.86.32 taught Haven to reassemble a URL that a program had split across two lines inside a filename. It was too eager about it, and would also join a line that merely *began* with a filename: a URL at the end of one line followed by `README.md and 3 other files changed` on the next came out as one address ending `barREADME.md`. Tapping such a link opened the wrong page.

A wrapped line is one that ran out of room, so Haven now only joins the two halves when the second one could not have fitted on the end of the first. That is the actual difference between a URL the terminal had to break and two lines that happen to sit next to each other, and it needs nothing the terminal doesn't already know. Links genuinely broken across lines still open in full; a filename on the line below a link is left alone.

This was found by trying realistic pairs of lines rather than by reading the code — the tests that shipped with the original fix all missed it, because none of them put a real filename underneath a link. (#491)

## v5.86.32

🗂️ **Connections can be dragged past a collapsed folder** — with a collapsed folder that had connections in it, anything below could not be dragged above it or into it, however far you pulled. When a folder is collapsed, the list being reordered and the list on screen stop agreeing: its contents are still in the first and absent from the second. The drag chose what to step over from one and measured it against the other, found nothing to measure, and skipped the step — silently, on every frame. A collapsed folder was a wall. Dragging *into* one also used to strand the connection there, since the row disappeared from under your finger the moment it crossed the boundary; it now stays put until you let go. Two earlier attempts at this fixed real bugs but not this one, because this one is not a matter of timing — it happens every time. Checked on a phone against the previous build with the same list and the same gesture. (#488)

Dragging a connection down over folder headers also used to leave it lagging behind your finger, a little further with each header, because the drag corrected its position by the height of the row being moved rather than the height of the one it moved past.

🔗 **A link split across two lines now opens in full** — when a program running in the terminal wraps its own output at a width of its choosing, it can break a URL in the middle of a filename, and tapping it opened only the part before the break. The two halves are now joined when the tail looks like a filename. Being straight about the limit: a link broken inside a hostname, or inside a path with no file extension, is still not joined — there is nothing left on the screen that tells those apart from ordinary prose on the next line. (#491)

🖥️ **RDP: picture updates that cannot be decoded now say so** — these were skipped at debug level, so the only sign was a rectangle of the remote screen that never repainted, with nothing in the log to point at. They are now warnings and appear in the connection log. This does not repair the missing regions, which is still open; it makes them traceable when you report one. (#462)

## v5.86.31

🖥️ **Remote desktop: the RDP engine is up to date with the current IronRDP release** — a dependency refresh rather than a feature, and deliberately a boring one. Frame rate and decoding are unchanged, measured before and after against the same server rather than assumed: about 15 frames a second either way on the same 1080p session. The engine was checked against three different RDP servers (FreeRDP, xrdp, and KDE's KRDP) before shipping. Windows Server and GNOME Remote Desktop were not among them, so if you use either and something looks different, that is worth reporting. (#117)

🔎 **A remote desktop that drops the connection now says why** — when a server ends the session itself, for example after a failed login, Haven reported a bare "decode error" with nothing to act on. The reason the server gave is now shown instead, and the internal file paths that used to crowd these messages are gone. Found while testing the engine update against a third server.

## v5.86.30

🗝️ **An SSH key can now live in OpenKeychain instead of in Haven** — including an OpenPGP authentication subkey held on a YubiKey or Nitrokey. Keys → + → "Use a key from OpenKeychain" picks one; OpenKeychain signs each authentication itself, handling its own passphrase, PIN or tap, and the private key never reaches Haven. The option only appears if a provider app is installed. Currently supported on the default SSH engine; a profile set to the alternative engine falls back rather than failing. Not yet verified against a real token — no provider is installed on my own devices, so this is tested at the mechanism level only. (#487)

🖱️ **A remote desktop should no longer give up when the mouse pointer arrives in two pieces** — sessions were ending with a certificate-sounding error that had nothing to do with certificates. A large custom mouse pointer can be big enough that the server sends it split across two messages, and Haven was trying to make sense of each half on its own; the half was always incomplete, so it ended the session. It now waits for the rest before deciding. This was reported as happening when switching the remote machine to fullscreen, which fits — going fullscreen is what changes the pointer. I have not been able to reproduce it here, so this one is reasoned from crash logs rather than watched working. (#422)

🔒 **Connections stay put while you scroll** — the drag grip on the left of each row sat right where your thumb passes, and it started moving a connection almost as soon as you touched it, so flinging through a long list could quietly reorder it. Moving a connection now needs a brief press and hold first, with a small vibration when it takes hold. (#489)

📁 **Groups can be reordered** — long-press a group header and there are now Move up and Move down entries in its menu. A group takes its connections with it, and the menu stays open so you can move it several places without reopening it each time. (#490)

## v5.86.29

🧲 **Dragging a connection to a new position or group now sticks** — some drags simply undid themselves, and which ones seemed arbitrary. It was a race: the new order was saved in the background, but the list refreshed itself from the saved order a moment too early, while that was still the *old* one, and put everything back. Whether a drag survived came down to which finished first. Groups could also end up reordered on their own, from a second and unrelated slip in the same code. (#488)

## v5.86.28

🖥️ **You can now tell Haven what screen size to ask a remote desktop for** — under Settings → Desktop. Haven always asked for 1920×1080 and gave no way to change it, which is fine until the machine at the other end draws something else: a VirtualBox VM defaults to 2560×1600 and simply paints at that size without saying so, and everything Haven had not made room for was quietly thrown away. That looks like a screen that stops refreshing, or one with stale patches that never update. Set this to match the resolution the remote machine actually uses. 1920×1080, 2560×1600 and 1280×720 are one tap. (#422)

## v5.86.27

🖵️ **Remote desktops are markedly faster** — the frame rate over a 1080p session roughly doubled in testing, from about 6.6 to between 9.6 and 11.4 frames a second on the same connection and the same content. Every frame used to be copied three times on its way to the screen, including building a fresh 8 MB buffer for it in the app on each one; the decoded picture is now written straight into the image being displayed, once. The step that did all that copying went from 72 milliseconds a frame to about 1. What remains is the decoding itself, which is where any further gains have to come from. (#466)

🏷️ **Terminal tab names are back** — v5.86.24 made the tabs share the width evenly, and once you had enough tabs for that to stop fitting, every tab lost its name and shrank onto its close button. The two cases behave differently under the hood and only the roomy one was checked. (#479)

**If your terminal looks short and you used v5.86.23 to v5.86.25 with tmux:** those versions set a tmux option that limits a shared session to the smaller of your devices in each direction, and it stays set on the tmux server even after updating Haven. Run `tmux set -g window-size latest` on that machine to restore it. Sorry — that one was ours.

## v5.86.26

📐 **Terminal sessions use the full height of your screen again** — v5.86.23 changed how Haven sizes a tmux session that a computer is also connected to, so that the phone was no longer cut off on the right. That change fixed the width and quietly cost you height: the setting it used takes the smaller of the two devices in *each direction separately*, so the phone got its own width but the computer's height, losing rows it had room for. Reverted to the previous behaviour, where the session matches whichever device you last used — connecting, rotating and opening the keyboard all count, so the phone gets its exact size whenever you pick it up. (#479)

## v5.86.25

🖥️ **Remote desktops stay responsive when the server draws outside the agreed screen size** — a reporter's VirtualBox session ran slowly and then died within a minute. The server was painting a desktop larger than the size the two ends had agreed on, so thousands of its updates fell outside the screen Haven had set up and drew nothing at all — yet each one still made Haven rebuild the entire screen image from scratch. In a 38-second session that came to roughly 36 GB of pointless copying on the phone. Haven now updates only the part of the screen an update actually touches, so updates that land outside it cost nothing. The content those updates carried is still missing — that is a separate problem, still open — but it no longer takes the app down with it. (#422)

🔁 **Mosh sessions that stall mid-scroll now reconnect by themselves** — reported as a session freezing while scrolling back through history, showing "reconnecting", and never coming back until it was closed and reopened by hand. There are two ways a mosh session can go wrong: it can go quiet, which Haven already noticed and recovered from, or it can keep receiving perfectly good packets that it has no way to use. The second kind looked completely healthy to the watchdog — packets were arriving the whole time — so the recovery that would have fixed it was never triggered. It now spots a session that is receiving but getting nowhere and reconnects it. Sessions that are simply idle are left alone, as is a phone that has gone offline. (#421)

## v5.86.24

🗂️ **Terminal tabs are wider and easier to hit** — the tab strip sized each tab to its label, so a short name like "cctv" gave a target barely wider than the four letters. Tabs now share the strip evenly, so on a three-tab strip each one is well over twice the width it used to be. Once there are more tabs than will fit at a comfortable size the strip goes back to scrolling, rather than shrinking every tab to a sliver.

↔️ **Reordering a tab no longer closes the menu each time** — moving a tab several places meant long-pressing it again after every single step. The move arrows now leave the menu open, and it follows the tab as it moves, so you can walk a tab across the strip in one go.

## v5.86.23

📐 **Terminal text no longer runs off the right edge when a computer is attached to the same session** — reported as text still being cut off with no way to scroll across to it, even after the zoom fix in v5.86.21. This was a second, unrelated cause. When a phone and a computer are attached to the same tmux session, tmux sizes the shared view for whichever device was used most recently. Use the computer, and the view becomes as wide as its screen — far wider than the phone can show — and the phone renders only the left-hand portion, with no way to reach the rest. Nothing was lost; those columns were simply never sent to the phone. It came and went depending on which device you last touched, which is what made it look intermittent. Haven now asks tmux to fit the shared view to the smallest attached screen, so the phone always sees the whole width. The computer is letterboxed to match, which is the deliberate trade: a desktop can resize its own window, a phone cannot recover what was never sent. (#479)

📜 **The About Haven page scrolls again** — its text was cut off at the bottom with no way to scroll down to the rest, so the end of the open-source library list was unreachable. Whether it happened depended on your screen size and text size, which is why it affected some phones and not others. Reported on a Samsung S25+. (#485)

🔀 **Picking a session from the remote-session list attaches to it properly** — choosing an existing tmux/zellij/screen session could drop you into a plain shell instead, with the attach command turning up in that shell some time later. Haven types that command once it spots the shell prompt, and it recognised prompts by their last character — so a prompt ending in anything unusual (a powerline glyph, a bracket, a non-Latin character) was never spotted and the command waited. It now also sends the command once the shell falls quiet, which works whatever the prompt looks like. Reported for zellij; tmux and screen shared the same path. (#482)

## v5.86.22

🪟 **Linux desktops and single-app windows work again** — starting a desktop, or opening a guest app in its own window, failed outright on every install: the feature died the moment it was asked for, and over the agent bridge it took the connection down with it. The compositor library Haven ships had been built before part of its link step ran, leaving 51 internal references unresolved, so Android refused to load it at all. Nothing detected this at build time — the app compiled, packaged and installed perfectly, and only failed on a real device when the feature was first used. The library is rebuilt, and the build now refuses to package one in that state, so this class of failure cannot ship silently again. (#469)

## v5.86.21

✂️ **Pinch-zoom no longer destroys the right-hand side of the terminal** — reported as text being clipped when zooming in and out, with no way to scroll across to reach it. The text was not off-screen; it had been deleted. Zooming changes the font size, which changes how many columns fit, which resizes the terminal — and the terminal core was configured to truncate lines on a resize rather than re-wrap them. So zooming in cut every visible line to the narrower width and threw the remainder away, and zooming back out left blank space where the words used to be, with nothing to scroll to. A resize is now a re-layout: lines re-wrap to the new width and come back whole when you zoom out again. (#479)

## v5.86.20

📜 **Terminal scrollback is fully reachable again after pinch-zooming** — reported as not being able to scroll all the way back once you had zoomed, most of the time but not always. A zoom changes how far there is to scroll twice over: the characters get taller and the reflow pushes more lines into the scrollback. The gesture handler had measured that limit once, when it started, and does not restart when the font size changes — so it kept clamping every scroll to the pre-zoom limit, putting the scrollback the zoom had just created out of reach. Raising the scrollback-lines setting could not help, because the limit was frozen regardless of how much history existed. The intermittency was the giveaway: anything that rebuilds the gesture setup — entering mouse mode, or a full-screen app taking over — restarted the handler and quietly picked up the current limit until the next zoom. The limit is now read live, the same way the character measurements beside it already were. (#478)

## v5.86.19

🪟 **Windows RDP no longer dies mid-logon with H.264 enabled** — reported as needing "H.264/AVC420 decoding" switched off globally to connect to Windows at all, while Linux servers needed it on. The reporter's screenshot carried the real error: `Fast-Path: unexpected codec ID: 1`. Haven was advertising NSCodec among the bitmap codecs it claims to support, so Windows took it up and started sending screen updates encoded with it — down a path that can only decode three codecs, none of them that one, where an unrecognised codec is a fatal error rather than a skipped region. Haven does have NSCodec support, but it decodes a different container on the graphics channel, so the claim was simply wrong. It is no longer advertised, and Windows falls back to RemoteFX or plain bitmaps, both of which decode properly. That also explains why the H.264 switch appeared to matter: the graphics capabilities Haven advertises change how much Windows sends down the legacy path, so turning H.264 on pushed more content into the trap. Not yet confirmed against the reporter's Windows 11 host. (#461)

## v5.86.18

🖱️ **Remote mouse movement reaches the server smoothly** — reported as a cursor that looks fine in Haven but moves in jumps and skips on the server itself. Haven can only hand queued input to the connection once per pass of its session loop, and each pass waits on the network for up to 100ms, so whenever the server had nothing to send your finger drag arrived as a burst of positions followed by nothing. Haven now checks far more often while you are actually interacting, and falls back to the relaxed timing shortly after you stop, so an idle session is not woken needlessly. This is the input half of #477 only — video playback still lags behind a native client, for a different reason tracked in #466. (#477)

📄 **Importing an rclone.conf tells you when it goes wrong** — picking a file could fail completely silently: a cancelled pick, an unreadable file and an empty file all did nothing and said nothing, so a button that was failing looked exactly like one that was ignoring you. Every case now says what happened, launching the picker is guarded for devices where no working file picker is available, and the message appears above the pick-and-paste controls rather than replacing them, so you can paste the file without reopening the dialog. Note for the reporter's case specifically: another installed app was intercepting the system file picker, which Haven cannot override — but it will now say so instead of appearing dead, and pasting the config imports identically. (#468)

## v5.86.17

🔑 **Long-pressing a key no longer opens two menus at once** — on the Keys screen, holding a key to enter multi-select also triggered Android's own mark/copy/paste popup, so both appeared together. The fingerprint line was selectable text, which hands long-press over it to the system's text-selection handling, on a row that already treats long-press as "open this key's menu" — two owners for one gesture. In a list, long-press belongs to the item, so the fingerprint is now plain text and only Haven's menu appears. Copying is unaffected ("Copy public key" is on that menu); if copying the fingerprint itself is wanted it will be added there rather than as text selection. Reported from testing on a Samsung S25+, where the sorting and collapsible sections were confirmed working. (#460)

## v5.86.16

🖼️ **Rectangular patches of a Windows desktop no longer stay blank** — reported as a line of text with whole chunks missing, a square notch out of the account avatar, and a black rectangle on the desktop, all on Windows 11 and unaffected by colour depth or H.264. The shape was the clue: everything absent was an axis-aligned rectangle while the content around it drew correctly, which is a region being discarded rather than decoded wrongly. Checking the graphics dispatch against the codecs the protocol defines turned up three that Haven silently threw away, including the *uncompressed* one — the plain-pixels encoding a server may fall back to for any region at all, so dropping it could blank an arbitrary rectangle of any desktop. It is now decoded, with the colour channel order pinned by a test that fails if red and blue are swapped. The two remaining gaps (RemoteFX and the alpha codec) now log a warning naming the codec and the exact rectangle they left unpainted, instead of being invisible at debug level — so if this is still happening for anyone, one log will say precisely which codec to implement next. Whether this was the reporter's specific case is not yet confirmed. (#462)

## v5.86.15

⌨️ **Taps in terminal apps no longer turn into text selections out of nowhere** — reported against zellij, and separately against a plain shell, where a short tap would pop up the copy UI instead of reaching the app, and it then took two or three taps to hit anything. The cause was an event being eaten: after your finger lands, the terminal spends 40ms watching for a second finger so it can tell a tap from a pinch, and that check swallowed the one event it waited for. When that event was your finger lifting, the release was thrown away, the gesture sat waiting for a lift that had already happened, and the long-press timer later fired into a finger that was no longer on the screen — starting a selection, and leaving the stale gesture to absorb your next tap. It also explains why three previous attempts at this (all adjusting how long you must hold) changed nothing: the timer was firing after your finger had gone, so a longer threshold only delayed the phantom selection. Whether a real tap lands inside that 40ms window comes down to delivery timing, which is why it hit some people constantly and others never — an accessibility service re-injecting touches delivers press and release much closer together than a finger can, and a mouse (via scrcpy) takes a different path entirely and always worked. Pinned by three tests that fail without the fix. (#435, #440)

## v5.86.14

🖥️ **Remote desktops repaint far less work per update** — a VirtualBox user's UEFI menu was taking about five seconds per keypress and eventually wedging. Their logs showed why: 7,736 screen updates over nine minutes, every one tiny (most commonly 127x82 pixels), against a 1920x1080 desktop. For each one Haven copied the whole 8.29 MB framebuffer out of the native RDP code, allocated a brand-new 8.29 MB bitmap, and copied into it again — roughly 400 times more work than the update actually contained, sustained at 14–21 updates per second, which buries the garbage collector. The screen bitmap is now kept for the life of a session and only the rows the server actually changed are fetched and painted, so a typical update moves about 41 KB instead of 25 MB. This is not specific to VirtualBox: any server sending small targeted updates was penalised hardest, and the same waste was the throughput ceiling behind the 4K KRDP report. Pinned by tests that count real draw operations on a device, plus native tests for the region extraction. The end-to-end improvement has not yet been confirmed on a live session by the reporters. (#422, #466)

## v5.86.13

🎞️ **H.264 remote desktops decode measurably faster** — a KRDP session at 3840x2160 was dropping after about a minute. The reporter's logs show why: Haven managed 1.78 frames per second against a server producing about 12, so it fell roughly 18x behind until the connection died. The cost was ~499ms per frame and, tellingly, the same for a 143-byte frame as for a 348KB one — fixed work proportional to the pixel count, namely an 8.3-megapixel colour conversion done per frame in software. Each chroma sample is shared by two pixels, so its scaled terms are now computed once per pair instead of twice, and the per-component clamp is a table lookup: 90ms → 35ms per 4K frame on a desktop JVM, with bit-identical output pinned by seven equivalence tests against the previous code. That is a ratio measured off-device, not a device timing, and it does not on its own make 4K comfortable — the remaining per-frame full-frame copies are the next target, tracked on the issue. Until then, configuring the server for a smaller stream (KRDP's `--virtual-monitor 1920x1080@1`) is the effective workaround. (#466)

## v5.86.12

📁 **"Pick rclone.conf" opened a strange system screen on some devices** — the file picker used `ACTION_GET_CONTENT`, which Android resolves to whatever handler the ROM happens to ship, so the same unchanged code could land on an OEM file manager, a chooser, or an error screen depending on the device and its system updates — reported as "a strange screen appears (something about intents)" on a flow that worked when it shipped. It now uses `ACTION_OPEN_DOCUMENT`, which always opens the system file picker. Verified end-to-end on an emulator: picking a real rclone.conf from Downloads imports its remotes. The reporter's own device is still unconfirmed. (#468)

## v5.86.11

⌨️ **The keyboard could refuse to open in the terminal after returning to the app** — last night's HyperOS crash fix (v5.86.8) makes the terminal's input view unfocusable while the app is backgrounded, restoring it 100ms after return. But the show-keyboard call bails out silently when the view is unfocusable, and nothing retries it — so a show request landing in that window did nothing at all, leaving a terminal that simply refused input. The race is exact: the auto-show on resume and the refocus were both on 100ms timers. The show path now restores focusability itself when the window is back (and still refuses to take focus while it is hidden, which is what crashed HyperOS). Pinned by a test that fails on the old code. Possible cause of #476 — unconfirmed against that reporter's device, who hasn't yet supplied their version. (#476)

## v5.86.10

🔍 **`get_app_info` now tells the truth about the native Wayland desktop** — the MCP capability list advertised `wayland` unconditionally, even on a device where `liblabwc_android.so` fails to load (the undiagnosed root cause behind #469's cage/present_app crash, contained since v5.86.7). The capability is now gated on the library actually having loaded, and when it hasn't, a new `waylandLoadError` field carries the recorded failure reason — so one MCP call answers what previously needed Shizuku-gated logcat access within hours of the failure. Diagnostic groundwork for #469's remaining root-cause question; the crash containment itself already shipped. (#469)

## v5.86.9

🖥️ **High-resolution RDP desktops no longer render top-left-only** — KRDP (KDE Plasma's RDP server) agrees to the client's requested resolution during the handshake but then streams the physical monitor over the graphics channel; the real size only arrives in the EGFX ResetGraphics message, which Haven ignored. The framebuffer stayed at the handshake size, so on a 2560x1440 or 4K desktop everything beyond that was silently clipped — only the top-left crop was visible, with black filling the rest when zoomed out. The framebuffer now follows the size the server announces, and the viewer's existing unzoomed state fit-scales the whole desktop into view. Pinned by a regression test that replays the KRDP sequence (handshake at 1280x800, ResetGraphics at 2560x1440, fill outside the old bounds) and fails without the fix. Not yet re-verified against a live KRDP stream — reporters on #474/#467, a re-test would be appreciated. (#474, #467)

## v5.86.8

📱 **Terminal crash on HyperOS/Android 16 warm return** — on Xiaomi's HyperOS, backgrounding the app with an SSH session open and the soft keyboard up, waiting a few minutes, and returning crashed instantly, every time: HyperOS freezes the Activity, and on the way back Compose flushes a deferred composition teardown while the terminal's hidden IME view still holds focus — Android's view-removal path then routes a focus request straight back into the half-disposed hierarchy ("Searching for active node in inactive hierarchy"). The IME view now surrenders focus for as long as its window is invisible and re-takes it just after return, past the frame where that flush runs — with the keyboard hidden nothing was ever focused, which is exactly why that case never crashed. Diagnosed from a reporter's excellent line-by-line trace of the disposal path; the fix is pinned by regression tests that caught two subtler focus-bounce behaviours of Android's own focus machinery along the way.

🚀 **Pack-installed apps launch with their saved configuration** — the Installed Apps screen lists both the guest's .desktop scan and saved app-window defs, so a pack-installed app appeared twice under one name, and the .desktop row launched a generic, broken variant (no multi-window, no placement, no platform env) — reported as "only the equalizer appeared and menus don't work". A .desktop launch whose label matches a saved def now delegates to the def. (#470)

## v5.86.7

🎛️ **qmmp pack: deck size now comes from qmmp itself, not the compositor — fixing the context-menu crash** — v5.86.6 sized the deck with a fractional wlroots output scale, which silently breaks Xwayland's coordinate space: the X screen stays in physical pixels while the output is logical, so Qt dutifully places cascading submenus into space that lies outside the output, and the compositor dies without a word — reported live as "the context menu crashes it", and wrongly chased through two sway versions before the coordinate mismatch emerged. The pack now keeps the output at scale 1 (menus always land inside) and gets the big deck from the skin engine's native pixel-double mode, with placement updated for the 550px windows and the playlist/EQ opened on first run. Also learned on the way, for the record: Winamp title-bar double-click is shade, not maximize, and Debian Trixie's wayvnc 0.9 freezes app-window video against the 0.8-built shim (#473) — the pack targets Noble until that's version-aware. (#470)

## v5.86.6

📦 **Guest app catalog: one-tap installer packs for app windows** — recreating a working guest app used to mean knowing the whole recipe: which distro family packages it, the config defaults that fail silently in proot, the audio bridge, the app-window registration. A curated pack now collates all of it, and two new agent verbs (`list_app_packs`, `install_app_pack`) run the lot as one background job: package install, idempotent config drops, sha256-pinned asset fetches, verify-binary check, app-window registration, audio bridge. Ships with the device-verified qmmp pack (Winamp-style player: the pulse output fix, a starter skin, fullscreen app window — install was verified end-to-end from a clean guest, and re-running it doesn't duplicate config) plus a declared-but-unverified Audacious pack. The catalog is compiled into the release — packs execute shell in the guest, so trust rides on the APK signature. The "Add from catalog" screen is the next #470 phase; agents can drive it today. (#470)

🪟 **Multi-window apps work in app windows** — the kiosk config force-fullscreened every window, so a multi-window app like qmmp's skinned deck (main + playlist + EQ) stacked into a single visible window, and enabling the skinned UI as a native Wayland client took the compositor down entirely. App-window defs (and packs) now carry `multiWindow` — float instead of fullscreen — plus per-title sway placement rules and an output `scale`, and `present_app` accepts the same. The qmmp pack puts it together: Xwayland platform (skin-safe), the three deck windows placed as the classic Winamp stack, output scaled so the deck fills the phone's width on a screen-aspect canvas that fullscreen can't crop, and the playlist/EQ opened on first run. Device-verified through five iterations of exactly these failure modes, live with the reporting user.

🚪 **App windows tear down when their app exits** — the generated sway kiosk config's `exec <app>; swaymsg exit` line was split at the `;` by sway's parser, which rejected the `swaymsg exit` half as an unknown config command. The app half still ran, so nobody noticed the exit hook had never once registered: every app window whose app closed itself left its compositor, wayvnc, and session running until manually dismissed. The app and exit hook now run via a launcher script (which also makes arbitrary commands quoting-proof). Verified both ways on-device: before, a `sleep 5` window's compositor was still alive 10 seconds after the app exited; after, it's gone and the session drops cleanly. (#471)

🖥️ **VNC: an out-of-bounds CopyRect is clamped instead of erroring the tab** — a stale CopyRect racing a desktop resize (or a server bug) could reference geometry beyond the framebuffer, and the raw `y + height must be <= bitmap.height()` exception surfaced verbatim as the connection's error. The blit is now clamped to the live frame — copying the in-bounds portion, dropping the rest — and the copy itself switched from a bitmap-allocating canvas draw to a buffered pixel copy that's also safe for overlapping scroll regions. Reported live minutes after it happened; pinned by a decoder test that replays the exact out-of-bounds rect.

## v5.86.5

🔳 **The app-window toolbar no longer hides its tail on portrait phones** — the popup viewer's bottom toolbar packs ~10 controls into one row (close, keyboard, orientation, the L/M/R mouse toggles, input mode, minimize, PiP, fullscreen), which is wider than a portrait phone. A plain Row silently clipped whatever fell off the right edge — most visibly the fullscreen button, reported missing while driving qmmp in a `present_app` popup minutes after v5.86.4 landed. The toolbar now wraps onto a second line when it runs out of width; verified on-device that "Enter fullscreen" is back in the sheet.

## v5.86.4

🪟 **Cage app windows and `present_app` popups work again** — starting the cage desktop or a `present_app` window crashed on devices where the labwc native library fails to load: the GPU-acceleration step added in v5.86.1 called straight into JNI without checking the library had actually loaded, throwing `UnsatisfiedLinkError` and aborting the launch. The call is now gated on the library the way `WaylandBridge`'s own contract demands, and a skipped virgl just leaves the app on the software renderer — verified on the failing device that a cage on llvmpipe runs fine. The skip is logged with the library's real load-failure reason, so the next report from a device in this state carries its own diagnosis. Found live while driving qmmp into a cage popup over MCP. (#469)

🔌 **An MCP tool crash no longer takes the whole agent session with it** — the same error exposed a second hole: the JSON-RPC dispatcher only caught `Exception`, so a JNI `Error` unwound past the response writer and the client's socket simply died — no error reply, session over, twice in one afternoon. Dispatch now contains any `Throwable` and answers with a normal JSON-RPC error instead, pinned by a test that replays the exact on-device failure and fails on the old code. (#469)

## v5.86.3

🛟 **Backup: a restored phone no longer crash-loops the app** — the auto-pull passphrase is stored encrypted with a key in the Android Keystore, and Keystore keys deliberately don't survive an app reinstall or a device-to-device restore. Android's own backup would faithfully restore the *encrypted* passphrase while the key to read it was gone forever — and Haven threw an uncaught error over it on every single launch, before any UI appeared, leaving the app unusable until its data was cleared. Found live on a real device by kanazawahere, who also diagnosed it: an undecryptable stored passphrase now simply means "auto-pull isn't configured", so the app starts normally and you re-enter the passphrase once in Settings if you still want it. The same treatment covers a corrupt stored value and an unreadable restored keyset — every way the stored secret can be beyond recovery, not just the one that was reported. (#464, thanks kanazawahere)

## v5.86.2

🩺 **RDP: the two NLA failure modes now explain themselves** — skeezmoe's systematic testing on #461 surfaced two failures that each ended in a wall of Rust debug text. Both now come with a plain-language diagnosis above the raw error. `NegotiationFailure(FailureCode(5))` is Windows refusing at the door because it requires Network Level Authentication while the profile has it off — the hint names both remedies (tick NLA on the profile, or untick "Require devices to use Network Level Authentication" on the PC). `invalid username … MixedFormat` is the NLA library refusing a Microsoft-account username: it won't take `MicrosoftAccount\you@example.com` and it truncates a bare e-mail at the `@` — an upstream limitation for which a fix is now proposed ([sspi-rs#719](https://github.com/Devolutions/sspi-rs/pull/719)); until it lands, the hint spells out the verified working recipe — NLA off on both ends, either username form. Tests pin both hints to the exact error strings from the reports, so they can't silently drift away from the failures they explain. (#461, thanks skeezmoe)

## v5.86.1

🖥️ **RDP: VirtualBox sessions survive key presses now, actually** — v5.85.2 claimed this and pawlosck disproved it within hours: the same arrow press still dropped the connection. The arrow-key correction in that release was real but it was not what VirtualBox objects to. VirtualBox's RDP server never advertises fast-path input, and its own log shows it terminating the connection the moment a client sends the 4-byte fast-path packet a single key press produces — "Network packet length is incorrect". Typed text and mouse input make longer packets, which is why only keys like arrows, Enter or Escape killed sessions. Clients that honour the server's declared input support fall back to the older slow-path input format, which is why every other RDP client works against VirtualBox; Haven now does the same for any server that doesn't offer fast-path input. Reproduced against a real VirtualBox VRDE server: before, the first arrow press ended the session; after, arrows in all four directions, Enter and typed text leave it connected with the screen still updating, and VirtualBox's log stays clean. (#422, thanks pawlosck — for the precision and the persistence)

## v5.86.0

🔑 **Keys tab: sorting, collapsible sections, and multi-select delete** — the Keys tab was built for someone holding a handful of credentials and stopped scaling above that. Three changes, all suggested by onatio22 after importing seven resident credentials off a YubiKey.

**Sorting.** The SSH-keys section has a sort control: by name (A–Z / Z–A), by creation date (newest / oldest first), or "My order" — the manual arrangement you build with move up / move down. Tapping the field you are already sorted by flips its direction. Sorting is a *view* on top of your manual order rather than a replacement for it, so switching to a sort and back leaves your arrangement exactly as you left it. While a sort is active, move up / move down are hidden: reordering a list whose order is computed cannot show a result, and letting it through would quietly overwrite your arrangement with the sort's.

**Collapsible sections.** Every section heading — Certificate authorities, SSH keys, Stored passwords, Authenticators, age identities, SSH identities — collapses and expands when tapped. The count stays visible while collapsed, so a folded section still tells you how much is behind it, and the "add" action on a collapsed section stays reachable. Which sections you collapsed is remembered, because reclaiming vertical space on a small phone is the point and a collapse that resets on every visit would not do that.

**Multi-select delete.** A key's ⋮ menu has a "Select…" entry that turns the section into a selection list: tap rows to add or remove them, "Select all" for the lot, then delete. Deleting several keys at once is irreversible in a way that deleting one at a time is not, so the confirmation names every key going, and separately calls out any key a saved connection authenticates with rather than removing it silently. Selection starts from the menu rather than a long-press because long-press already opens that menu — and an explicit menu item is harder to reach by accident than a gesture. (#460, suggested by onatio22)

## v5.85.2

⌨️ **RDP: arrow keys press the key you actually pressed** — the arrows, Home, End, Page Up, Page Down, Insert, Delete and the Windows key were all sent as the wrong key. On a keyboard these live in the navigation cluster and are marked differently on the wire from their numeric-keypad twins, and Haven was sending the twins: pressing Down sent numpad-2 instead. Most servers quietly accept it, which is why this went unnoticed. VirtualBox's RDP server does not — it closes the connection, so a few presses in a VirtualBox VM would drop the session entirely. Reproduced against a real VirtualBox server and confirmed fixed on the same setup: eight arrow presses used to kill the connection, thirty-three no longer do. (#422, thanks pawlosck)

🎨 **Dark theme: stored password names are readable again** — names in the Keys tab's stored-password list were drawn in black on the dark background, effectively invisible. The cause was not that list: several screens make their background transparent so the wallpaper opacity setting shows through, and that left the default text colour unset, falling back to black. Fixed on every screen that does this — Keys, Files, Connections and Mail — so any text without its own colour is readable rather than only the one place it was noticed. Light theme is unchanged.

## v5.85.1

🖥️ **RDP: a username like `MicrosoftAccount\you@example.com` now logs you in** — if you entered a qualified username, Haven sent the whole string as the username and left the domain empty. Windows accepted the credentials, then showed the lock screen and asked you to sign in again, because the logon itself never received a name it recognised. Haven now splits a qualified username at the backslash into the two fields the protocol actually carries, which is what other RDP clients do.

A plain `you@example.com` is deliberately left untouched. That form is also how Active Directory logins are written, and there is no way to tell the two apart from the text alone — so Haven changes only what you have explicitly qualified, rather than guessing and breaking domain sign-ins to fix a Microsoft-account one. If you sign in to Windows with an email address and land on the lock screen, entering the username as `MicrosoftAccount\you@example.com` now works. (#461, thanks skeezmoe)

## v5.85.0

🔄 **Backup: pull automatically, if you want it** — backup sync could already push on its own, but pulling stayed manual, because an unattended pull can overwrite work you did on this device. That trade-off is wrong for a phone that only ever *consumes* a backup written somewhere else. There is now a separate **Pull automatically** switch next to the existing push one, off by default, with an interval of 15 minutes, 1 hour, 6 hours or 24 hours. The warning is worth reading before turning it on: if you also edit connections here, unsaved local changes can be overwritten, because the remote copy wins. Enabling it stores your backup passphrase encrypted on the device, and turning it off deletes it again — unless automatic push is still using it.

🔐 **Backup: remember the restore passphrase, and a one-tap pull** — the Restore Backup dialog has a **Remember this password** checkbox, so a manual restore no longer means retyping the passphrase every time. It is unticked by default, unticking it again deletes the stored value, and restoring still requires tapping Restore, so nothing happens without you asking. Long-pressing Haven's launcher icon also gains a **Pull Backup Now** shortcut, which runs a single pull in the background and tells you how it went. If no passphrase is saved yet it opens the password dialog rather than failing quietly. (#458, thanks kanazawahere)

🌍 **The new backup settings speak every language Haven does** — all of the above, including the notification and toast text, is translated into the eleven supported languages rather than appearing in English. The description under "Push automatically" has also been corrected in every language: it still claimed that pulling always stays manual, which this release makes untrue.

🔑 **SSH: jsch updated to 2.28.5** — the default engine picks up a fix contributed upstream from Haven for accepting host certificates signed by an RSA certificate authority, along with exit-signal reporting. The experimental sshlib engine is unaffected.

## v5.84.5

📦 **F-Droid: unblock the builds that have kept that version a month behind** — installing from F-Droid has been getting 5.81.7 while more than a dozen releases went out, and the reason was not the usual queue lag. F-Droid's build server fetches FFmpeg's source straight from `git.ffmpeg.org` during the build, that host stopped answering it, and the connection timed out after more than two minutes — so the whole build failed and nothing was published. Haven now fetches FFmpeg from the official GitHub mirror first and falls back to the original host, rather than depending on one machine being reachable. Both serve the identical commit for the pinned version, so nothing about what gets built changes. If every mirror is unreachable the build now stops with a clear message instead of continuing without the source.

This only helps versions tagged after it, so this release is the first F-Droid can pick up. Nothing changes for anyone installing from GitHub releases or Obtainium.

## v5.84.4

🔐 **SSH: a second attempt at the sshlib key-exchange failure (#451)** — the fix in v5.83.20 moved Android's key store out of the way when it was answering a lookup it can only ever refuse. The reporter's log shows it ran exactly as intended and the connection failed anyway, which ruled out its own explanation: moving a provider to the end of the list cannot help when it is the *only* one offering the algorithm, because last place is still first place. Haven now detects that case and registers its bundled cryptography provider ahead of the key store, so the lookup has a working implementation to land on. That step runs only on a device that has already proved it cannot resolve the algorithm any other way — on every other device nothing is touched, as before. Haven's own hardware-backed keys are unaffected either way, since they ask for the key store by name.

This is reproduced in the test suite rather than reasoned about, including an assertion that the previous fix does *not* rescue this arrangement. It has not been confirmed on the affected hardware, so if it still fails the log now names which provider serves each algorithm after the reordering, which the previous one could not. The default JSch engine was never affected. (#451, thanks Slayerx96)

## v5.84.3

🔑 **Security keys: the resident-key list shows each key's name** — importing from a security key listed the credentials by their service and fingerprint, and the name you gave a key only appeared once you had ticked its row. Finding a particular key on a dongle holding many of them meant opening each one in turn to read its name and then closing it again. The name now leads each row, with the service and algorithm on the line beneath, so the list is readable at a glance. Clearing the label field during import also used to fall back to a generated `FIDO2: <service>` rather than to the name the row had been showing; it now restores that name. (#449, thanks onatio22)

🔌 **Agents: `get_app_info` reports which transport carried the call** — the carrier list described what was configured, which answers a different question from how the current request actually arrived. Someone seeing the near/SSH carrier reported as inactive, bound to a machine they were not connected to, alongside a call that had plainly just succeeded, had no way to tell which of the four transports had delivered it. The reply now names it: `mcpCarriers.servedVia` is one of `DEVICE`, `TUNNELED`, `LAN` or `WIREGUARD`.

## v5.84.2

🔍 **Terminal: gesture diagnostics for the zellij tap report (#435)** — a reporter sees a quick tap open the copy menu instead of clicking, on a device where none of the three fixes so far has helped, and it cannot be reproduced here. Haven now records one line per terminal gesture — how long the press really lasted, how far it moved, and what kind of pointer it was — so the next report carries measurements instead of estimates. It is a debug log, filterable with `logcat -s HavenGesture`, and does nothing for anyone not collecting one.

🌍 **Every screen is fully translated again** — 42 strings added by recent features had only ever existed in English: the guest DNS settings, the floating text input, the "Where am I?" details sheet, and the new Save connection dialog. All eleven languages — Arabic, Bengali, Chinese, French, German, Hindi, Japanese, Korean, Portuguese, Russian and Spanish — are back to complete coverage. These translations have not been reviewed by native speakers, so corrections are welcome, either here or through the translation page.

🔑 **Security keys: an imported key keeps the name you gave it** — every key imported from a security key came back labelled "FIDO2: ssh:", whatever you had called it when you created it, and that name then followed the key onto its public key. The name was never lost: Haven writes it onto the credential at creation and reads it back correctly, but the step that lists the keys was discarding it before anything could use it, so the import fell back to a generated name. Keys made before this change may carry no name and will still show the generated one; you can edit it during import either way. (#449, thanks onatio22)

## v5.84.0

📌 **Save a running session as a connection** — long-press a terminal tab and choose **Save connection** to pin the tmux, zellij, screen or byobu session you are attached to as its own entry in Connections. It copies the host, login and transport from the live session and remembers the session name, so connecting to it later drops you straight back into that session instead of a fresh shell or a list to pick from. Saving the same session again updates the existing entry rather than adding a duplicate. Previously this needed a hand-written remote command in the profile's advanced settings. (#447, thanks kanazawahere)

🔑 **Security keys: a copied public key keeps its label** — copying a public key out of Haven produced a bare `sk-ssh-ed25519@openssh.com AAAA…` with nothing on the end identifying it, so an `authorized_keys` file full of them was impossible to tell apart. Keys Haven generates itself already carried their label; imported keys and credentials read off a security key did not. The label is now added when the key has no comment of its own — and a key that already carries one is left alone, since that comment may be exactly what a server already has on file. (#449, thanks onatio22)

## v5.83.20

🔐 **SSH: the experimental sshlib engine connects again on affected devices** — on some Android builds every sshlib connection failed during key exchange with "To generate a key pair in Android Keystore…". Android offers several implementations of the same cryptography, and on those devices the system picked the key-store one for a task it can never do: reconstructing the server's temporary key, which by definition does not live in the key store. Haven now detects that and moves the key-store implementation out of the way for these unnamed lookups. Anything that genuinely wants the key store still asks for it by name, so your hardware-backed keys are unaffected, and on devices that were already choosing correctly this changes nothing. The default JSch engine was never affected. Reported upstream as connectbot/cbssh#246, where the real repair belongs. (#451, thanks Slayerx96)

## v5.83.19

🔐 **SSH: the experimental sshlib engine handles two-factor logins and jump hosts** — it previously accepted a keyboard-interactive prompter, a TOTP provider and multi-step auth chains and then quietly ignored all three: challenge rounds were answered by echoing the saved password, so a 2FA prompt could not be answered at all, and multi-method chains were refused outright. Both engines now share the same answering logic — a password round answered from the saved password, a one-time-code round from your live code provider, anything else handed to you with the generated code pre-filled. The engine also reaches hosts through a jump host or proxy now: SOCKS4, SOCKS5, HTTP CONNECT, Tailscale, WireGuard, Cloudflare Access and ProxyJump all work, via a single adapter rather than per-tunnel code. Still opt-in, JSch still the default. (#58)

🖱️ **Terminal: touch scrolling behaves the same on every screen** — the drag distance needed to send one scroll step was measured in raw pixels, so the same physical swipe produced very different amounts of scrolling depending on how dense your display is: about 1.3mm per step on a dense phone against roughly 4mm on a coarser one, meaning up to three times as many scroll steps for an identical gesture. It is now a fixed physical distance instead. Dense displays — where scrolling felt twitchy and overshot — get calmer; coarser screens that needed an unusually long drag get slightly more responsive. Measured on hardware: a 300-pixel swipe now sends exactly the twelve scroll steps it should. (#421, thanks dkoppenh)

## v5.83.18

🔑 **Security keys: listing resident keys works on older YubiKeys** — importing a resident SSH key from a YubiKey with firmware below 5.5 failed straight after the PIN was accepted, over NFC and USB-C alike. The feature that lists the keys stored on a security key exists in two versions: the one standardised in CTAP 2.1, and the earlier prototype that shipped first. Haven only ever asked for the standardised one, so a key that speaks only the prototype rejected the request outright — which is every YubiKey before firmware 5.5. Haven now asks the key which one it understands and uses that. A key that supports neither says so plainly instead of failing with a numeric code. (#449, thanks onatio22)

## v5.83.17

🖱️ **Terminal: two-finger scrolling works on OPPO/ColorOS keyboard touchpads** — on an OPPO Pad 3 Pro keyboard, two-finger scrolling did nothing in the terminal while it worked everywhere else on the tablet, and two previous attempts at this didn't help. wxjiee found why by capturing the raw input events on the affected tablet: ColorOS doesn't report that gesture as a scroll event at all. It sends a plain touch stream from the touchpad, flagged by Android as an official two-finger swipe, with every scroll value at zero — so the earlier fixes, which both waited for a scroll event, never ran. Haven now recognises that flagged gesture and scrolls from it, feeding tmux and vim wheel events as usual. A touchpad click-and-drag is flagged differently and is untouched, as are taps and press-and-hold text selection. Verified by wxjiee on the affected hardware, and checked here for no change to ordinary touchscreen use. (#419, patch by wxjiee)

## v5.83.16

🔎 **Agent API: you can now read the output of a session that has already ended** — when a connection ends the instant it starts (a remote command that returns, a shell the server refuses, a login that drops), the terminal tab closes and every way of reading it failed with "no registered terminal tab" — at exactly the moment its output is the only thing explaining why. Haven now keeps the final screen of the last few sessions to end, readable with `read_exited_session`, so "it connected and then vanished" can be diagnosed instead of guessed at. Kept in memory only, so it doesn't survive restarting Haven.

⚙️ **Agent API: an SSH profile now reports which engine it uses** — `sshOptions` could be set when creating or editing a profile, including the directive that opts it into the experimental sshlib engine, but was never reported back. An agent could switch a profile's SSH engine and then have no way to confirm which one it was on, or why one profile behaved differently from another. `list_connections` now returns the profile's `sshOptions` along with a plain `sshEngine` of "jsch" or "sshlib".

## v5.83.15

🔑 **Security keys: importing a resident SSH key over NFC works** — discovering keys already stored on a YubiKey asked you to tap the key first and *then* typed-in PIN second. You can't hold a key against the phone and type a PIN at the same time, so the key left the field while the dialog was up and the read died with Android's "Permission Denial: Tag … is out of date" — which reads like a bug in Haven's permissions rather than "the key moved". Generating a key worked, because that path already collected the PIN up front; only the import path didn't. It does now, so the whole exchange runs as one uninterrupted tap. Verified on a device: PIN entered before any tap, then tag detected to credentials listed in 2.3 seconds. (#449, thanks onatio22)

🔌 **SSH: the experimental sshlib engine handles more than one session per connection** — opening a shell and then running a command on the same connection used to fail, and take the whole connection down with it. The cause was upstream: sshlib registered a channel under the server's channel number and never released it on close, so the moment the server reused that number the client rejected its own channel. That's fixed in sshlib 0.4.1, along with an option Haven now sets — sshlib otherwise hangs up as soon as the last channel closes, which is right for a one-shot `ssh host command` but wrong for a connection Haven keeps open and multiplexes. Measured on the new version: twelve open-and-close cycles on one connection, where the first previously failed. The engine is still opt-in and JSch is still the default — this removes the main reason it had to be. (#58, connectbot/cbssh#238)

⚙️ **Connections: the experimental sshlib engine is described accurately again** — the SSH engine picker still said sshlib was "SFTP file browsing/transfer only" with "terminal and tunnels stay on JSch". That stopped being true in v5.83.8: it carries the whole connection — terminal, one-shot commands, file transfer and local/remote/dynamic port forwarding. What it still refuses is a jump host or proxy, hardware keys, OpenSSH certificates and multi-factor logins, and a second session on one connection can drop it. The picker now says that, in every language. It remains opt-in; JSch is still the default. (#58)

💬 **Security keys: a key that moves away mid-read says so** — both of Android's wordings for that ("is out of date" and "Tag was lost") now become "hold it flat against the phone without moving it until the operation completes — this can take a few seconds". Enumerating resident keys walks every service registered on the key, so it isn't a touch-and-lift.

## v5.83.14

🖱️ **Terminal: a tap no longer goes missing after the copy menu appears** — in an app that asks for the mouse (zellij, tmux, htop…), a tap that landed while Haven's text selection was showing was spent dismissing that selection and never reached the app. So once a selection appeared — say a press held slightly too long turned into one — the next tap did nothing visible, and you had to tap a second time before the app saw a click. That reads exactly like mouse reporting being broken. The click now belongs to the app: one tap dismisses the selection *and* is delivered. Outside mouse-mode apps nothing changes — a tap still just dismisses the selection.

Measured on a device rather than reasoned about: with a selection showing, two identical taps at the same cell previously put only one click on the wire. Now one tap clears the selection and forwards the click at exactly the tapped cell. (#435)

## v5.83.13

⌨️ **Terminal: selecting text in vim, less or plain tmux is responsive again** — v5.83.12 gave a press 900ms before it turns into a text selection, meant only for apps that ask for the mouse. It applied too widely: Haven also hooks the gestures of full-screen apps that take swipes as arrow keys but leave taps alone — vim, less, nano, a tmux session without mouse mode — and those got the longer hold too, so press-and-hold to select felt broken there for no benefit. The delay now follows the app's actual mouse-tracking state.

🖱️ **Tapping a zellij tab is still being looked at** — the v5.83.12 fix has not resolved it for the reporter, so if a tap still opens the copy menu instead of clicking, that case is open and being worked on. Mouse-mode detection has been ruled out as the cause: zellij's startup sequence is now pinned by a test and Haven reads it correctly. (#435)

🔌 **SSH: the experimental sshlib engine could silently lose a command's output** — running a one-shot remote command on the opt-in second SSH engine could return empty output for a command that had actually printed something. The underlying library hands output over an internal channel and discards anything still in flight when the connection closes the channel, which a short-lived command routinely triggers. Haven now starts reading both streams before the command is even sent. This only affects the experimental sshlib engine, not the default one. Reported upstream as connectbot/cbssh#245. (#448)

## v5.83.12

🖱️ **Terminal: tapping a zellij or tmux tab clicks it again, instead of opening the copy menu** — with an app that asks for the mouse (zellij, tmux, htop…), a tap only reached the app if it was *quick*. Long-press starts Haven's own text selection so the visible select-and-Copy workflow works inside a multiplexer, but that meant a click had to beat the system long-press timeout of around 400–500ms — and aiming carefully at a small target like a zellij tab routinely takes longer, so the press turned into a selection and the app never saw the click. Fast, careless taps worked, which is exactly why this looked fine. A press now gets 900ms before it becomes a selection, but only while the app has mouse mode on: a careful tap clicks, a deliberate press-and-hold still opens the copy menu, and nothing changes outside mouse-mode apps. (#435, thanks paour)

📡 **Mosh: a session that can't come back now reconnects instead of "retrying" forever** — when a mosh session went silent, Haven kept retransmitting indefinitely behind a "no server contact — retrying" banner that never resolved, and only closing the tab and reconnecting by hand recovered it. That was deliberate: silence usually means the network is away, and waiting it out is the whole point of mosh. But it is not the *only* cause — if the session is gone server-side, no amount of waiting helps. Haven now gives up after 45 seconds of silence **and** several unanswered recovery attempts **and** only when the device actually has a working network, then reconnects on its own. A phone in a pocket, a tunnel or a dead spot is still waited out indefinitely, exactly as before. Reconnects are limited to three with increasing gaps before it stops and leaves it to you, so an unreachable server isn't hammered. A session that never connects in the first place — server gone, port blocked — now recovers the same way instead of hanging silently. (#421, thanks dkoppenh)

## v5.83.11

🔑 **USB: a forwarded security key is usable on the remote host again, not just visible** — exporting a phone-attached YubiKey over USB/IP (Connection settings → USB forward device) produced a device that *enumerated* on the Linux host but never worked: no `hidraw` node appeared, so `ssh-keygen -t ed25519-sk`, `fido2-token` and browsers saw nothing, and the host's kernel log showed `usbhid: can't add hid device: -32`. The HID driver's first act is to read the report descriptor, which is an *interface*-addressed USB control request, and Android only routes those to an interface the app has claimed — Haven claimed interfaces for bulk transfers but never for control transfers, so that read stalled and the driver gave up. Haven now claims the addressed interface first. Verified end to end against a YubiKey 5 forwarded over an SSH tunnel: the key binds, and FIDO2 works with the touch happening on the phone. (Composite keys still expose FIDO only — the smartcard/CCID interface is deliberately withheld, because a host-side smartcard daemon polling it starves the FIDO side on Android's serialised USB access.)

🤖 **Agent API: the USB auto-forward device is readable and settable** — `usbForwardVidPid`, the profile field that drives the whole export-and-attach-on-connect path, was invisible to the agent API: `list_connections` omitted it and `update_connection` had no parameter for it, so an agent could see a broken forward but not diagnose or repair it without the UI. Both now cover it, and a malformed value is rejected at edit time rather than silently never matching a device at connect.

## v5.83.10

🌐 **Local Linux: the guest DNS setting now also covers package installs** — v5.83.9 made the guest's name servers configurable, but only refreshed `/etc/resolv.conf` when a *terminal* session started or a distro was installed. Installing a desktop (or anything else run inside the guest) goes down a different path, so on an existing distro those commands could still use the stale file — which is exactly the "installing Xfce silently hangs" case the setting was added to fix. Every command run in the guest now refreshes the resolver first. (#446)

## v5.83.9

🌐 **Local Linux: the guest's DNS is configurable, and now follows your network by default** — the Linux guest's `/etc/resolv.conf` was hardcoded to public name servers (Google + Cloudflare). On a network that only allows DNS to its own resolver — common on corporate and guest Wi-Fi — that fails *silently*: installing a desktop like Xfce simply hangs during background setup, with nothing pointing at DNS until you open a shell in the container. You can now pick **Network (DHCP)** — the new default, and the only option that works on every network — **Public (Google + Cloudflare)** for the old behaviour, or **Custom** name servers, under Desktop → Options & mounts → Guest DNS. It is rewritten on every guest launch, so changing it takes effect without reinstalling the distro, and it is also settable from the agent API — handy precisely when DNS is what's broken. (#446, thanks itskenny0)

## v5.83.8

🔐 **SSH: session keys rotate again on the sshlib engine** — Haven's second SSH engine had both of its rekey thresholds pinned to effectively "never", because client-initiated rekeying was broken upstream in sshlib 0.3.1: a byte-limit rekey killed an in-flight transfer, and an interval rekey silently wedged an idle session. Haven reported it (connectbot/cbssh#231) and it's fixed in sshlib 0.4.0, so that workaround is gone and connections re-key on the normal schedule (1 GiB / 1 hour) again.

🧪 **SSH: sshlib is now a full engine, opt-in and experimental** — putting `HavenSshEngine sshlib` in a profile's SSH Options now runs that profile's *whole* connection on sshlib — terminal, remote-command, one-shot commands, SFTP and port forwarding — instead of only its SFTP. JSch remains the default for every profile that doesn't opt in. The engine deliberately refuses what it can't do yet — jump hosts and proxies, FIDO2 security keys, OpenSSH certificates and multi-factor chains — with a clear error rather than quietly behaving differently, so move those profiles back to JSch. **Known limitation:** an upstream sshlib bug means a connection that opens more than one command channel can be refused and drop the connection — if you hit it, that's [connectbot/cbssh#238](https://github.com/connectbot/cbssh/issues/238), and the fix is to remove `HavenSshEngine sshlib` from that profile's SSH Options to go back to JSch. Haven names the issue in the error itself so you don't have to guess. Treat the engine as a preview rather than a daily driver; JSch remains the default and is completely unaffected. (#58)

## v5.83.7

♿ **Terminal: the keyboard-toolbar keys are now proper accessibility targets** — the configurable toolbar keys (Esc, Paste, the arrows, symbols and custom keys) were drawn with a low-level touch handler for press-and-hold key repeat that never exposed a "click" action. So screen readers like TalkBack couldn't activate them, and Haven's own agent-driving/self-hosting loop couldn't tap them either. They now expose a standard button action — keeping the press-and-hold repeat — so assistive tech and automated UI checks can operate every key. (accessibility / self-hosting loop)

🤖 **Agent API: `restart_app` finishes the self-update loop** — an agent can already stream a new build to the device (`install_apk_from_backend`), but Haven's persistent foreground service kept the old process alive, so the update only took effect after a manual Force-stop. The new `restart_app` verb kills and relaunches Haven's own process to apply a staged update (the MCP link drops on restart and reconnects), removing the last manual step from remote install-and-verify.

## v5.83.4

⌨️ **Terminal: the floating text input's selection toolbar now appears** — selecting text inside the floating text input box (v5.82.0) showed the selection handles but never the Copy / Cut / Paste / Select-all toolbar, so there was no way to act on a selection. The box is a focusable popup with no real DecorView, and Compose 1.11's new text-context-menu path silently no-ops there. Haven now renders the menu inside the popup's own window, so the toolbar shows and works. (#444, thanks kanazawahere)

⛶ **Terminal: the fullscreen button can be moved to any corner** — the ⛶ button that toggles terminal fullscreen was pinned to the top-right, where it could sit over content. Long-press and drag it, and it snaps to whichever corner you release it nearest; the choice is remembered per app. (#445, thanks PurpleMyst)

## v5.83.3

📁 **Files: the folder picker on the Local tab is no longer a trap** — the built-in "Local" Files tab showed "Upload folder" and "Upload file" buttons that couldn't work there (uploads target a connected remote, so on Local they just failed with "Not connected"). Worse, "Upload folder" sat right next to "Add folder location" and opened the same Android folder picker — so picking, say, your Termux home to *browse* it easily went through the wrong button and did nothing. Those upload buttons are now hidden on the Local tab, leaving "Add folder location" as the clear way to add a folder to browse. (#415, thanks timerloggedout-spec)

## v5.83.2

🔌 **RDP: connecting to VirtualBox works past login (empty Font Map)** — after v5.81.10 fixed the certificate handshake, RDP to a VirtualBox VM authenticated ("access granted") but then died immediately with a protocol decode error. VirtualBox's built-in RDP server sends an *empty* Server Font Map in the connection-finalisation handshake, and Haven's decoder rejected it as malformed. The Font Map is only a "you may start drawing now" signal and its contents are unused, so Haven now accepts an empty/short one and continues — the same leniency mstsc and FreeRDP have. Reported for VirtualBox; should also help other RDP servers that send a minimal Font Map. (#422, thanks pawlosck)

## v5.83.1

🔌 **Agent API: profiles' remote command is settable over MCP** — `create_connection` and `update_connection` now take `remoteCommand` (run via an SSH exec request instead of a login shell, e.g. `tmux new -A -s work`) and `requestPty`, and profiles report them back through `list_connections`. Previously the v5.83.0 remote-command field could only be set in the connection editor. (#436)

## v5.83.0

⌨️ **SSH profiles can run a remote command on connect — reliable tmux attach** — a new per-profile "Remote command (advanced)" field, with a "Request terminal (PTY)" toggle, runs a command via an SSH `exec` request instead of an interactive login shell. Because it runs *before* shell startup files (`.bashrc` and any auto-tmux hook), setting it to `tmux new -A -s work` attaches to — or creates — that exact named session every time, with no risk of racing a startup hook into the wrong or a duplicate session. It works over mosh too (passed as `mosh-server -- <command>`), so mosh's roaming resilience is preserved — unlike a server-side forced command, which mosh can't bootstrap through. The setting round-trips through encrypted backups. (#436, thanks kanazawahere)

## v5.82.0

⌨️ **Terminal: floating text input** — a new toolbar key opens a draggable, resizable text box floating over the terminal, so you can compose a whole command with your normal keyboard (autocorrect, swipe typing, voice input, cursor movement) and send it in one shot, instead of fighting the raw terminal cell character-by-character. Embedded newlines and tabs show inline as ↩ / ⇥ so you can see exactly what will be sent, and the text is bracketed-paste-wrapped on send, so a multi-line block arrives as a paste instead of executing line-by-line. Unsent drafts are kept per tab and survive rotation; the window position/size is remembered. The key sits on the default toolbar and can be moved/hidden like any other key. Ported from ConnectBot's Text Input dialog (Apache-2.0).

## v5.81.13

🔄 **RDP: sessions survive a server-side "reactivation" instead of dying** — an RDP server is allowed to renegotiate the session mid-flight (a Deactivation-Reactivation sequence): FreeRDP's shadow server does it right after connect to resize you to its display, and Windows does it when the desktop resolution changes. Haven treated it as a fatal protocol error and the session died — this is what v5.81.12 made fail *honestly*, and this release makes it not fail at all. Haven now re-runs the capability exchange, adopts the new desktop size (the viewer resizes), and carries on. Verified end-to-end against a FreeRDP shadow server whose display size differs from the phone's: the session now connects, resizes, and renders where it previously died within a second. A Windows resolution change mid-session should now survive too, though that exact scenario is untested. (#438)

## v5.81.12

🪦 **Remote desktops: a dead session no longer pretends to be connected** — when an RDP/SPICE session died right after the handshake (a protocol error, a server restart, a network drop the session loop shrugged off), the desktop tab kept claiming "connected" while showing a frozen or black frame — and worse, tapping Connect again silently did nothing until you closed the zombie tab by hand. Fatal protocol errors now surface as real errors, a server-side session end flips the tab to a new "disconnected" state (shown in the connections list and `list_desktop_sessions`), reconnecting replaces the dead tab instead of no-opping, and the session's end is written to the connection audit log. Verified on-device against a server that kills the session milliseconds after connect. (#437)

🔌 **Agent API: `disconnect_profile` now closes desktop tabs** — for directly-connected (non-SSH-tunnelled) VNC/RDP/SPICE profiles, the MCP `disconnect_profile` verb tore down the transport but left the desktop tab open. It now closes the tab too, so `list_desktop_sessions` reflects reality. (#437)

## v5.81.11

🟦 **Windows RDP: the remaining black squares are fixed (NSCodec)** — the logcat on #418 finally showed what the persisting black rectangles actually are: not the progressive "upgrade" tiles v5.81.8 targeted, but regions Windows compresses with an embedded **NSCodec** sub-stream inside ClearCodec, which Haven logged and skipped on the (wrong) assumption Windows doesn't emit it for desktop UI. Windows 10 1909 and Windows 11 25H2 both do. Haven now decodes NSCodec — plane RLE, AYCoCg colour recovery, chroma subsampling — so those regions paint instead of staying black. Verified against 7 new decoder unit tests ported from the FreeRDP reference; not yet confirmed against a live Windows desktop, so feedback on #418 is very welcome. The same logcat confirmed the v5.81.8 upgrade-tile toggle does engage — the squares it couldn't fix were these NSCodec regions. (#418, thanks ZGLinus)

## v5.81.10

🔌 **RDP: connecting to VirtualBox (and other v1-certificate servers) works again** — RDP to a headless VirtualBox VM failed at the TLS handshake with "server certificate problem (UnsupportedCertVersion)". Haven's certificate pinning ran the server's certificate through a parser that rejects the older X.509 **v1** format outright — and VirtualBox's built-in RDP server presents a v1 certificate. Haven now accepts v1 certificates: it still pins the exact certificate on first connection and still verifies the server holds the matching private key, so the man-in-the-middle protection is unchanged; only the needless version check is dropped. (#422, thanks pawlosck)

📶 **Mosh: sessions recover after a network change instead of hanging** — when the phone roamed between networks (Wi-Fi ↔ mobile, or a VPN blip), a mosh session could wedge: the red "no server contact — retrying" banner stayed up and never came back, and you had to close and reopen. The socket rebuild that recovers a roamed connection closed the old socket before making the new one, so if the network wasn't ready at that instant the session was left with a dead socket and stopped trying. It now keeps the working socket until the replacement is ready and retries on the next cycle, so the session reconnects on its own once connectivity returns. This is the real fix behind #421 — v5.81.7 only stopped the banner freezing. (#421, thanks dkoppenh)

🖱️ **Terminal: touchpad two-finger scroll now actually scrolls** — the real fix for the OPPO Pad 3 Pro report. Android delivers a physical touchpad's two-finger scroll on a separate "indirect pointer" channel, which the terminal wasn't listening on — so the gesture scrolled the app's own lists but did nothing in the terminal (a mouse wheel uses a different channel and already worked). The terminal now handles that channel, so touchpad scroll moves the scrollback and forwards to apps like tmux/vim/less. The v5.81.6 attempt (declaring scroll semantics) couldn't route it. I still can't reproduce it here without the hardware, so please confirm. (#419, thanks wxjiee)

## v5.81.9

🖥️ **RDP: KDE's KRDP server now works (H.264/AVC420)** — KRDP (the RDP server built into KDE Plasma) encodes its screen only as H.264 and won't fall back to the codecs Haven already supported, so connecting to a Plasma desktop over RDP showed a black screen. Haven now decodes H.264/AVC420 on-device using the phone's hardware video decoder (MediaCodec), so KRDP renders — verified against a live KRDP session. It's **on by default**. This also changes how Haven negotiates graphics with Windows and xrdp: they keep working, but Windows now uses AVC420 rather than the higher-quality AVC444 (that's a later addition). If a Windows or xrdp desktop looks wrong, turn it off under Settings → Diagnostics → "RDP: H.264/AVC420 decoding". (#425, thanks ysalmon)

## v5.81.8

🧪 **Windows RDP: experimental fix for the black squares (opt-in)** — the v5.81.5 colour fix left scattered black squares on some Windows RDP desktops, because Haven decodes the first pass of each RemoteFX-Progressive tile but not the later "upgrade" refinement passes. This adds that decoder — but it's **off by default and experimental**, because it isn't yet verified against real Windows and a bad decode could look worse than the black squares. To try it: Settings → Diagnostics → "RDP: decode progressive upgrade tiles". If the picture looks worse, turn it off. Feedback on #418 very welcome. (#418, thanks ZGLinus)

## v5.81.7

📶 **Mosh: the "no server contact — retrying" banner no longer gets stuck** — when a mosh session actually ended (the server exited, or a fatal transport error), the red "No server contact for Ns — retrying" banner could freeze on screen forever, reading as a reconnect that never happens. The banner now clears when the transport closes, so it only shows while a live connection is genuinely stalling. This is a first fix toward #421 (mosh disconnects when scrolling tmux scrollback); the underlying disconnect is still being investigated. (#421, thanks dkoppenh)

## v5.81.6

🖱️ **Terminal: touchpad two-finger scroll on some tablets** — on certain OEM tablets (reported on OPPO Pad 3 Pro) a Bluetooth-keyboard touchpad's two-finger scroll moved the app's own lists but did nothing in the terminal. Those touchpad drivers only send a scroll to a view that advertises itself as scrollable, which the terminal wasn't doing. The terminal now declares vertical scroll semantics (a mouse wheel already worked), which should route the gesture through — and, as a bonus, makes the terminal scrollable to TalkBack. Candidate fix, since I can't reproduce it here — feedback welcome. (#419, thanks wxjiee)

## v5.81.5

🎨 **Windows RDP: colour is back** — connecting to a Windows desktop over RDP rendered the whole screen as a flat embossed grey (looked like a relief carving, wallpaper and all). The RemoteFX-Progressive decoder was dropping the low-frequency (DC) part of every tile in the "extrapolate" mode that Windows 8/10/11 always use, so flat areas collapsed to mid-grey and only edges survived. The decoder now reconstructs the DC band in that mode too, and colour returns. (#418, thanks ZGLinus)

## v5.81.4

🗂️ **Linux desktop: your files (/sdcard) now show up** — when you launched a desktop from Haven, the file manager opened `/sdcard` (and `/storage`) to an empty list, even though the terminal could see them. Shared storage is now mounted into the desktop and into apps launched inside it, so your Downloads, DCIM and the rest are reachable there like they are in the terminal. Honours the existing "share storage with guest" setting. (#420, thanks sugerpersion)

## v5.81.3

🗂️ **Mosh & Eternal Terminal: the Files tab now actually lists** — a Mosh (or Eternal Terminal) connection showed a Files tab, but opening it just said "File browser failed" over an empty list. Browsing rides the SSH connection kept alive from the Mosh handshake, and Haven wasn't wiring that connection into the file browser, so it could never list. It now does — the tab lists the remote folder like any SSH/SFTP tab. (#413, thanks dkoppenh)

## v5.81.2

🔌 **Tasker / MacroDroid plugin: pick your variables from beside the command field** — the "run a command on a Haven server" action's edit screen now has a "…" button next to the command field. It lists the variables your automation host makes available and inserts the one you choose at the cursor, so you no longer have to type them by hand. The command is also now declared as variable-bearing, so your Tasker/MacroDroid variables are reliably substituted into it before it runs. (#367, thanks ehoeve786)

🗂️ **SFTP: no more wrong permissions on rclone connections** — rclone's SFTP backend can't report Unix file modes, so Haven had been filling the permission column with a fabricated `-rw-r--r--` — misleading for anything like a `0600` key. It now leaves that column blank for an rclone-SFTP listing instead of showing a made-up value; for real, editable permissions, use a native SSH/SFTP connection. (#413, thanks dkoppenh)

🗂️ **Mosh: correctly hide the Files tab when the bootstrap SSH has silently dropped** — the tab should show only while the underlying SSH is alive, but JSch can keep reporting a quietly-closed session as connected, leaving a Files tab that never lists. Haven now probes the transport with a bounded round-trip, so a dead connection hides the tab as intended. (#413, thanks dkoppenh)

## v5.81.1

🛠️ **Fix a rare crash when switching back to a saved SFTP tab** — restoring a cached SFTP connection pre-warmed its session in the background without error handling, so if the server tripped JSch's "inputstream is closed" glitch during the handshake, the app could crash. It now fails quietly and the next action opens a fresh session with the normal retry. (#416, thanks mintleaf84)

## v5.81.0

📁 **Files: add any folder as a browsable, editable location** — pick a folder once with Android's folder picker (your Termux home, a USB drive, the Downloads tree, a cloud provider like Nextcloud…) and it becomes its own tab in the Files screen. Browse it, and open a text file to edit it in place — make your changes, tap save, and Haven writes them straight back through the folder's provider. The access is remembered across restarts, and you can drop a location any time from the unlink button on its tab. Plain-text and extension-less files (common in a Termux home) now open in the editor with a single tap. Split out from #273. (#415, thanks timerloggedout-spec)

## v5.80.0

🔌 **Tasker / MacroDroid plugin: use a command's output in your macro** — the "run a command on a Haven server" action can now hand its result back to Tasker/MacroDroid as local variables: `%hstdout` (the output), `%hstderr` (any errors), and `%hexit` (the exit code, `-1` if the connection failed). Turn on "wait until the command finishes" and the variables are ready for the next step — branch on the exit code, show the output in a notification, or feed it into whatever comes next. (#367, thanks ehoeve786)

## v5.79.1

🗂️ **SFTP: recover from an "inputstream is closed" glitch when listing folders** — some servers (notably local VM SSH servers) could trip JSch's `inputstream is closed` error partway through a directory listing, and the browser would just fail. Haven now resets the SFTP channel and retries the listing once instead of surfacing the error. (#412, thanks mintleaf84)

## v5.79.0

🔌 **Tasker / MacroDroid plugin: run a command on a Haven server** — a native automation action. Pick one of your saved SSH connections, type a shell command (your Tasker/MacroDroid variables are substituted into it before it runs), and optionally wait for it to finish or watch it run live in a terminal. Add it as a plugin action in Tasker or MacroDroid — or drive it with a plain Send-Intent. (#367, thanks ehoeve786)

🗂️ **Mosh: no more empty Files tab** — a Mosh connection now only shows a Files tab while its underlying SSH connection is alive. Mosh's own transport can't carry file browsing, so a dropped SSH connection used to leave a Files tab that never listed anything. (thanks dkoppenh)

## v5.78.0

🔐 **rclone remotes now show real file permissions** — an SFTP (or any) connection set up through rclone used to display a generic `-rw-r--r--` for every file and `drwxr-xr-x` for every directory, regardless of the actual mode, because Haven's rclone listing dropped the per-file metadata that carries permissions. Haven now reads the real Unix mode from rclone's metadata for backends that expose it (SFTP, local); cloud backends without Unix permissions (Drive, S3, …) keep a sensible default. (#413, thanks dkoppenh)

✋ **Tap a file's permissions to change them** — the permissions editor (octal or read/write/execute checkboxes, single file or multi-selection) has been here since v5.13.0 but was only reachable by long-press. Now the `rwxr-xr-x` text on each row is a tappable link that opens the editor directly; the long-press menu still works. (#414, thanks dkoppenh)

🧱 **Dependency refresh** — Kotlin 2.4.10, rclone 1.74.4, jsch 2.28.4, sshd-core 2.19, tink-android 1.23, x509-cert 0.3, rustls 0.23.42, zxing 3.5.4, and a batch of other library updates.

## v5.77.0

🗂️ **Files: the show-hidden toggle now applies to the tab you switch to** — the eye / show-hidden button is a single global toggle, but switching between Files tabs (Local, an SFTP server, …) used to restore each tab's list exactly as it was last filtered. So turning show-hidden on in one tab and switching to another left the second tab still hiding dotfiles while the eye icon said they were showing. Each tab now re-applies the current show-hidden (and name-filter) state when you switch to it, so the list always matches the icon. Device-verified on two tabs (Local + an SFTP host): dotfiles appear and disappear on the tab you switch to, in step with the toggle.

## v5.76.0

⌨️ **Full-screen terminal apps now reflow for the on-screen keyboard automatically** — opening the keyboard used to push the top line of a full-screen app (mutt's header, vim's status line, less, htop) off-screen unless you'd turned on **Settings → Terminal → "Resize terminal for keyboard"**. Now any app on the terminal's alternate screen resizes itself to fit above the keyboard, so its header stays visible — without touching the setting. Ordinary shell prompts are unchanged (they still scroll, so long output isn't squeezed into a few rows). Device-verified: with the keyboard up, entering the alternate screen drops the terminal from 40 to 25 rows and exiting restores it. (#407, thanks gitcodeerrors)

## v5.75.0

🧹 **Closing a local Linux terminal now really stops it** — closing a local Linux (proot) terminal used to leave its background processes running: proot doesn't stop its own children when the launcher is signalled, so the guest kept holding memory until you force-killed the app (the "proot is hard to kill" complaint). Haven now reaps the whole process tree on close. And the optional **Auto-stop idle Linux guest** (v5.74.0) — which didn't actually reclaim anything on-device — now really does, including a guest whose terminal has already detached in the background. (#409, #411, thanks sugerpersion)

## v5.74.0

⏱️ **Auto-stop the idle Linux guest** — an optional timeout that stops the on-device Linux guest (its terminals and desktops) after Haven has sat in the background for a while, to reclaim memory. Off by default; turn it on in **Settings → Advanced → "Auto-stop idle Linux guest"** and pick 5, 15, 30 or 60 minutes. A running guest service keeps the guest up, and returning to Haven before the timeout cancels the stop. Note: a long job left running in a backgrounded terminal would be stopped too, which is why it's off by default. (#409, thanks sugerpersion)

## v5.73.0

🔌 **USB-serial connections are now first-class across Haven** — a USB-serial terminal (Arduino, Duet3D, ESP32, a USB-TTL adapter…) is now integrated the same way Bluetooth and BLE serial already were. It shows up in the agent's session list, the agent can type into it and read it back, and it can be exposed as a local TCP port via the serial↔TCP bridge (v5.72.0) so a tunnel or SSH port-forward carries the device off-phone. USB-serial tabs are also captured in workspaces now, and disconnecting a USB-serial connection works from every screen. Device-verified end-to-end against a USB-CDC adapter.

## v5.72.0

🧹 **Closing a serial terminal tab now actually closes it** — closing the tab of a Bluetooth, Bluetooth-LE or USB serial connection did nothing: the session stayed connected and the tab reappeared straight away. The close path didn't know about the three serial transports, so it quietly did nothing. Closing (and disconnecting from the Connections screen) now tears the serial session down properly, the same as SSH, Mosh or a local shell. Verified end-to-end over BLE against an nRF peripheral.

🔀 **Bridge a serial device to a local TCP port** — a live Bluetooth, Bluetooth-LE or USB serial session can now be exposed as a raw TCP port on the phone (127.0.0.1) through the agent (MCP), so an SSH port-forward or a tunnel can carry the device off-phone — read a sensor or drive a board remotely while the on-phone terminal keeps working. Raw bytes both ways, no framing; the terminal tab keeps running while it's bridged. Verified end-to-end: a host reached an nRF over BLE through the bridge and got its echo back byte-for-byte.

## v5.71.0

📡 **Bluetooth LE serial connections** — connect to a Bluetooth-LE UART peripheral — an nRF board, an HM-10 module, or a BLE RS232 adapter — and get a full terminal, the same as SSH, Mosh, or the Classic Bluetooth-serial console. Unlike Classic Bluetooth serial, a BLE peripheral doesn't need to be paired: add a connection, tap **Scan**, pick the advertising device, and connect. The GATT service is auto-detected (Nordic UART Service, then HM-10). Verified end-to-end against an nRF UART peripheral. (This is the BLE counterpart some Bluetooth adapters need — a WF610-style dual-mode box can now be reached over LE, not only Classic SPP.)

## v5.70.0

🔌 **USB-serial devices that gate on DTR now work** — Haven now raises the DTR and RTS lines when it opens a USB-serial connection, exactly as a desktop terminal (PuTTY, screen, minicom) does. Some devices stay silent — sending and receiving nothing — until the terminal asserts DTR: many Arduino sketches that wait on `while (!Serial)`, and boards that only start streaming once a client "opens" the port. Verified end-to-end against a USB-CDC device. (#408)

🎛️ **Full serial line settings in the USB-serial editor** — a USB-serial connection now lets you set data bits, parity, stop bits and flow control alongside the baud rate, so you can talk to a device that isn't the usual 8N1 (a 7E1 sensor, a hardware-flow-control link, and so on). Defaults stay 8N1 with no flow control. (#408)

## v5.69.0

🔌 **USB-serial terminal connections** — plug a USB-serial device into the phone — an Arduino, a Duet3D G-code board, an ESP32, or a USB-to-TTL adapter — and get a full terminal, the same as SSH, Mosh or the Bluetooth-serial console. Add one from the connection editor, pick the attached device and a baud rate, and connect; Android asks for USB permission on the first connect. Works with the common adapter chipsets (CDC-ACM, CH34x, FTDI, CP21xx, Prolific). (#408)

☁️ **Two cloud-storage connections of the same type no longer overwrite each other** — setting up, say, two SFTP connections used to save both under one internal rclone remote, so the second clobbered the first and both listed the same host's files. Each connection now gets its own unique remote, so same-provider connections stay independent. If you already have a colliding pair, re-create one after updating to give it a fresh remote. (#410, thanks dkoppenh)

🖥️ **GNOME Remote Desktop: a clear message instead of a black screen on redirect** — GRD hands a connecting client off with a server-redirection message that Haven couldn't decode, so the session went black with no explanation. Haven now recognises the redirect and reports it precisely — naming the target — instead of dying silently. (Automatically *following* the redirect is still to come.) (#117)

🌍 **Serial-connection screens fully translated** — the Bluetooth-serial and USB-serial connection editors are now available in all supported languages, not only English.

## v5.68.70

🎨 **mutt and other full-screen terminal apps get their colours back** — since v5.51.0 Haven repainted the 16 standard ANSI colours to match your chosen scheme. That's fine for most prompts, but full-screen apps like mutt pick specific ANSI colours on purpose — so mutt's background turned an unreadable yellow and its headers lost contrast. Haven now leaves the 16 ANSI colours at their standard values by default, so those apps look the way they're meant to again. If you liked the theme-matched colours, a new **Settings → Appearance → "Apply scheme's ANSI palette"** toggle turns them back on. (#407, thanks for the version bisect that pinned it to v5.51.0)

📟 **Bluetooth-serial console connections** — connect to a device's serial console over a paired Bluetooth (Classic SPP) adapter and get a full terminal, the same as SSH or Mosh. Add one from the connection editor and pick a paired device — handy for switches, routers and embedded boards with no network access. (#406)

📡 **Following a hotspot-tethered device, third revision** — when your phone *is* the hotspot, Android hands it a fresh random subnet each session and never names that network to apps, so the previous re-discovery still searched the wrong place. Haven now enumerates the phone's own network interfaces to find the tethered device directly. (#367/#376, thanks ehoeve786 — still awaiting an on-device confirm)

## v5.68.69

📡 **Following a moved device now works when your phone is the hotspot** — yesterday's fix got the re-discovery to actually run, but it then looked on the wrong network. It searched the phone's internet-facing network (your mobile data), when the device it's hunting for is on the *hotspot* the phone itself provides. It now also searches the network the device was last seen on — which, since an address change keeps a device on the same local network, is exactly where it still is. The everyday "everything on one Wi-Fi" case is unchanged. (#367/#376, thanks ehoeve786)

## v5.68.68

🖥️ **Closing a fullscreen desktop tab no longer locks you out of the app** — tap the X while a VNC/X11 tab was fullscreen and the tab closed, but Haven never came back out of fullscreen: no top bar, no bottom bar, and because the same state also switches off swiping between tabs, the way out was disabled by the very thing you needed to escape. Not even rotating helped; only force-stopping the app. Now the bars come back, and as a backstop a fullscreen state can't outlive the session it belonged to. (#386, thanks sugerpersion)

📡 **Automations follow a device that changes address again** — Haven has been able to re-find a saved host by its SSH key since v5.68.44, but in practice it never once ran. The check deciding "did the host fail to answer, or did it answer and reject me?" — the thing that stops a wrong password sending Haven hunting around your network — didn't recognise the most common way a moved device fails, because Android words that particular error differently from the ones it was looking for. So `run_command` just reported the dead address instead of going and finding the box. Tapping the profile by hand had the same blind spot. (#367/#376, thanks ehoeve786)

⌨️ **The keyboard can finally read the terminal's input line** — Haven never answered when a keyboard asked what was actually in the field; it just said "nothing". Most keyboards cope, but a predictive one that keeps its own copy of what you're typing has nothing to correct it against, so after you press Enter it can keep building on the line it already ran — typing `ls` twice sent `lsls`. It now reports the real contents, and keeps them updated. If you use SwiftKey in Standard keyboard mode, this is the one to try. (#298, thanks agross for the diagnostic log that finally pinned it)

## v5.68.67

🛠️ **F-Droid build: the last component that was still using the wrong tool** — the previous two releases pointed most of the Wayland stack at our own `wayland-scanner`, but one component (wlroots) is built from a second place in the script that never got told, so on F-Droid it went on looking for a scanner the build image doesn't have. Every component is now told once, centrally, so a new one can't be forgotten. Equally important: the check for this no longer asks "did it build on my machine" — which could never fail, because this machine happens to have the very tool F-Droid lacks — but asks *which* tool each component actually used. No change to the app itself.

## v5.68.66

🛠️ **One more F-Droid build fix, found by running their build rather than guessing at it** — the Wayland stack's symbol-stub generator sorts two lists and compares them, and the two tools disagree about ordering unless the locale is set to C. It exits with an error *after* the library has already been built, so the build fails holding a finished-looking file. Nobody had ever seen it, because since v5.68.41 the F-Droid build has died earlier and never reached this step. No change to the app itself.

## v5.68.65

🛠️ **F-Droid builds, take two** — v5.68.62 was supposed to unblock F-Droid and didn't. The Wayland desktop stack needs a `wayland-scanner` that runs on the build machine and matches our vendored Wayland exactly; v5.68.62 started building one from our own source, but the cross build never actually *used* it — it went on quietly resolving the build image's copy, which is the very thing that was breaking. Once the now-unnecessary system package was dropped from the F-Droid recipe there was nothing left to mask it, and the build stopped at "wayland-scanner not found". Our scanner is now the one it finds, and an image that ships a different version can no longer hijack the lookup. No change to the app itself.

## v5.68.64

🔗 **The terminal stopped mistaking filenames for web links** — a tap on ordinary text like `nginx.conf`, `php.ini` or a line of a Java stack trace would underline it as a link and throw you out to a browser at an invented address such as `https://nginx.co`. Two things were wrong with the link detector: it matched the *start* of any word whose dotted tail happened to begin with a domain ending, and it counted `.in`, `.cc` and `.app` as domain endings even though in a terminal those are almost always `Makefile.in`, `main.cc` or a package name. A detected link now has to end where the word ends. Real links are untouched, bare ones like `google.com` included. (#385, thanks sugerpersion)

## v5.68.63

🔗 **Android binaries in the guest no longer moan about the linker config** — with "Expose Android system to guest" on, everything you ran from `/system/bin` opened with a "failed to find generated linker configuration" warning, because Haven wasn't exposing Android's `/linkerconfig/ld.config.txt`. It couldn't simply mount the folder — Android won't let the app look at it — but it can read the file inside, and mounting that is enough. The warning is gone and nothing else changes. (#384, thanks sugerpersion)

## v5.68.62

🛠️ **F-Droid builds work again** — every F-Droid build since v5.68.41 has failed before compiling a single file, so none of the releases after it ever reached F-Droid users. The Wayland desktop stack is cross-compiled here, and that needs a `wayland-scanner` that runs on the build machine and matches our vendored Wayland exactly; we were borrowing the build image's copy, and F-Droid's image moved to a newer one than we vendor. Haven now builds the scanner from its own source, so the image's version no longer matters and this can't break again on their next update. No change to the app itself.

## v5.68.61

⏱️ **A jump-host connection that goes quiet now fails instead of spinning forever** — a connection through a jump host runs over a tunnelling channel rather than a socket, so the connect timeout never applied to it: if the machine on the far side accepted the channel but said nothing, Haven waited indefinitely, showed no error, and wrote nothing to the connection log. It now gives the far side a deadline to say hello, and reports what happened — naming the hop that went quiet — instead of leaving a spinner turning. Only that first hello is on the clock; typing a password, entering a TOTP code or touching a security key is never rushed. (#383)

## v5.68.60

🖥️ **The terminal can no longer lose a shell's first output** — the same JSch trap fixed for jump hosts in v5.68.59 also sat on the interactive shell: Haven opened the shell channel and only bound its streams afterwards, and anything the remote sent in that gap (login banner, MOTD, first prompt) was silently discarded. It bit far more rarely there than on a jump host — a shell's first output waits for the remote shell to start, while a jump target's SSH banner is already in flight — so no one reported it; it was found while fixing #381 and is closed the same way, by binding the channel's streams before it is opened. (#382)

## v5.68.59

🔗 **Connecting through a jump host no longer stalls on the first attempt** — with `ssh -J`, the first tap connected the jump host and then hung: the target's spinner span forever, nothing opened, and no connection log was written. Haven was opening the tunnelling channel before binding its streams, so the target's SSH banner — sent the instant the channel opens — landed in a gap where JSch silently discards incoming bytes, and the connect then waited forever for a greeting that was never resent. Tapping again usually won the race, which is why it "worked the second time" while leaving a dead session behind. The channel's streams are now bound before it is opened. (#381, thanks BlackDex)

## v5.68.58

🖱️ **The mouse wheel works in the terminal** — with a hardware mouse, the scroll wheel did nothing; only click-drag scrolled. Wheel events carry no pressed pointer, so the terminal's gesture handler never woke for them and they were dropped. Each notch now goes wherever a swipe would: to an app that asked for the mouse (tmux mouse mode, vim, less), as arrow keys on a full-screen TUI, or through Haven's own scrollback.

🔁 **Reconnecting drops you back into the session you left** — a Mosh or Eternal Terminal profile that uses a session manager (tmux/zellij/screen) now re-attaches to the session it was last on instead of stopping to ask. Your shell comes back exactly where it was, even after the app restarts. The picker still appears when there's a real choice to make: nothing remembered, the remembered session gone, or several to pick from.

🔗 **Copying a folder no longer follows symlinks into a loop** — a symlink met while copying is copied as a link rather than descended into, so a link pointing back up its own tree can't spin forever.

Also in this release: SFTP and SMB now create missing parent directories when asked to make a nested path (they previously created a single level and failed), and a batch of internal tidying — shared shell-quoting, the file-browser copy/paste routed through one backend interface, and the connection editor's four SSH-tunnel blocks collapsed into one.

## v5.68.57

🔑 **Passphrase-protected keys work without pinning them to every profile** (#381) — when a connection had no specific key assigned, Haven's "try any saved key" fallback only offered plaintext keys and silently skipped passphrase-protected ones. So if your only key has a passphrase (with the passphrase stored in Haven), it wasn't offered unless you explicitly assigned it to each host — which is why a jump host could fail "Auth fail for methods publickey" until the key was pinned to it. The auto-selection now offers a stored-passphrase key too. Thanks to BlackDex for the thorough testing that isolated this.

## v5.68.56

🔑 **Jump-host connections with a passphrase-protected key work again** (#381) — if a jump host had both a saved password and a key whose passphrase is stored in Haven, connecting *through* it failed with "Auth fail for methods publickey" (while connecting to the same host directly worked). The jump leg was handing the saved login password to the key as its passphrase, so the key couldn't be decrypted and was never offered. The jump now uses the key's own stored passphrase, matching a direct connect. Thanks to BlackDex for the diagnostic logs.

## v5.68.55

🔬 **Terminal input diagnostics for the SwiftKey composition bug** (#298) — added detailed InputConnection logging (what the on-screen keyboard reads back from the terminal field, plus the line-boundary reset) so the long-standing "a word from the previous command sticks to the next one" problem with prediction-heavy keyboards can finally be diagnosed from a captured log rather than a video. No behaviour change. If you hit this, turn on Settings → Diagnostics → Logcat Capture (or Verbose connection logging), reproduce it, and the log now shows exactly what the keyboard did.

## v5.68.54

🔎 **Jump-host connection failures are now diagnosable** (#381) — a connection made through a jump host (ProxyJump) used to record nothing in the connection log when the jump leg failed, and captured no verbose SSH detail, so an auth failure on the jump host left you with no way to see *why*. Jump-host connects now log their result to the connection log, and — with Verbose connection logging on (Settings → Diagnostics) — capture the full SSH protocol trace, so a failed jump shows which key and signature algorithm the server rejected. (Diagnostics for the jump-host auth reports in #381.)

## v5.68.53

🩹 **A session manager that fails to start no longer kills the tab** (#294) — if you pick tmux/zellij and it's installed but can't start (for example tmux failing to create its socket under proot, or an option an older build rejects), the local shell used to exit instantly with the tab dying and no clue why. Now the failure is left on screen (and in the connection log), and you drop into a normal login shell instead of being ejected. A clean detach or quit still ends the tab as before.

## v5.68.52

❌ **One-tap close on the active terminal tab** (#306) — the selected tab now shows a close (×) button, so ending a session no longer needs a long-press to reach the tab menu. A tab whose session manager (tmux/zellij) is still running keeps its session alive as before — this just makes closing the tab you're looking at a single tap. Thanks to sugerpersion for the nudge.

## v5.68.51

🛡️ **Confirm before deleting a distro's rootfs** (#379) — in the Desktop distro menu the delete button sat one tap from Open-shell, so a mistap could silently wipe a whole rootfs. Deleting now asks first, naming the distro and warning that its installed packages and files are lost (it re-provisions the next time you open it). Thanks to the reporter for flagging the easy mistap.

## v5.68.50

🤖 **Agent endpoint: manage trusted SSH host CAs** (#133) — new tools `list_trusted_host_cas`, `add_trusted_host_ca`, and `delete_trusted_host_ca` let an automation add or remove a trusted host CA (the certificate authority that lets a server connect without a fingerprint prompt) without touching the Keys screen — the same data plane the known-hosts tools already had. Adding or removing a trust anchor prompts for consent.

🔎 **Agent endpoint: the UI tools now see and drive dialogs and menus** — `dump_haven_ui` and `tap_haven_ui` previously reached only the main screen, so an automation couldn't read or tap a dropdown menu or dialog that popped over it. They now cover those pop-up windows too. (The on-screen consent prompt stays a human-only gate — injected input can never reach it.)

## v5.68.49

🔐 **Trust SSH hosts by their CA** (#133) — Haven now honours OpenSSH host certificates (`@cert-authority`). Add a trusted SSH host-CA public key and any server that presents a valid certificate signed by that CA connects with no per-host fingerprint prompt — signature, validity window, principals and revocation are all checked during the handshake. Hosts without a valid CA-signed certificate fall back to the usual trust-on-first-use prompt, unchanged. A trusted host CA is added under Keys → Certificate authorities, and now saves on its own without needing a full OIDC provisioner set up (#380). Known limitation: RSA host CAs aren't validated by the current SSH library (a signature-algorithm quirk) — Ed25519 and ECDSA host CAs work.

## v5.68.48

⌨️ **Optional Termux-style key grid for the toolbar** (#372) — a new "Uniform key grid" switch in Settings → Keyboard & input → Keyboard toolbar lays every key out in equal-width cells: the whole row fits on screen with no side-scrolling, columns line up across both rows, the entire cell is the tap target, and longer labels wrap inside their cell. Arrow keys join the grid as ordinary cells. Off by default — the classic adaptive-width layout is unchanged. Thanks to sugerpersion for the suggestion.

## v5.68.47

📦 **`fakeroot` and `makepkg` work out of the box in proot distros** (#375) — Android kernels ship without SysV IPC, so fakeroot's default transport died with "Function not implemented" (Arch `makepkg` being the usual casualty). It turns out the bundled proot has carried a SysV IPC emulation extension all along — it was just never switched on. All proot launch paths (shells, one-shot commands, desktops) now run with `--sysvipc`: message queues, semaphores and shared memory are emulated inside the guest. Device-verified with `ipcmk` and `fakeroot true` on an emulated-architecture guest, the most demanding configuration. The stock Arch fakeroot now works without the AUR `fakeroot-tcp` bootstrap; the v5.68.42 shim remains for guests that prefer the TCP variant. Thanks to sugerpersion for pushing on this.

## v5.68.46

🔑 **SSH agent forwarding now works with passphrase-protected keys** (#377) — the stored passphrase decrypts the key as it's added to the in-app agent, so forwarded identities actually authenticate on the far side. Automations get matching agent-endpoint controls: `storedPassphrase` and a per-connection `forwardAgent` toggle on `update_connection`. Thanks to BlackDex for the report.

🤖 **Agent endpoint: terminal feed/snapshot no longer bind a stale emulator** (#378) — opening a local shell over the agent endpoint just as the Terminal tab was being built could wire `feed_terminal_output`/`read_terminal_snapshot` to an invisible 24×80 emulator while the on-screen tab ran its own; fed bytes never rendered and snapshots reported frozen geometry. The session registry now converges every ordering on the visible tab's terminal — device-verified: snapshot geometry matches the tab and fed markers render on screen.

⌨️ **Compose (中) mode can be switched off again** — the 0.1.1 terminal-engine merge dropped the exit path, so once compose mode was on, neither the toolbar toggle nor the agent verb could leave it. Toggle-off is restored and commits any pending composition into the terminal instead of dropping it.

🧹 **Agent endpoint: `list_known_hosts` / `forget_known_host` verbs** — inspect and prune trusted SSH host keys from automations, e.g. after redeploying a server changes its identity.

## v5.68.45

🔄 **Terminal engine synced with upstream connectbot/termlib 0.1.0** — 89 upstream commits merged into Haven's fork: vsync-aligned damage batching with less redraw work, scroll position preserved across snapshot updates, a public URL-scanning API, and the Kotlin 2.3.21 toolchain. Haven's device-verified IME, gesture, and keyboard-reflow stacks carry over unchanged.

🔗 **Better URL taps** — trailing sentence punctuation is trimmed before opening (a URL ending "…/issues/78." no longer takes the dot into the browser), URLs are underlined from their first row (previously only wrapped continuation rows drew underlines), and a screen stacking several URLs on adjacent lines can no longer glue them into one giant link. Wrapped-URL handling — Claude Code's `⎿` decorations, markdown tables, hanging-indent tails, column-boundary wraps — re-verified on device with real taps, 5/5 cases opening exactly the right URL.

⌨️ **Compose (中) mode is now sticky** — Enter commits the line and Escape cancels the buffer, but the mode itself stays active until you toggle it off. Previously every Enter dropped you back to direct input mid-conversation.

## v5.68.44

📍 **New: connections follow a device when its address changes** (#376) — a device on a phone hotspot (or any DHCP network) can get a different IP every time it connects, leaving the saved connection pointing at a dead address. When a connect now fails on a private address, Haven sweeps the local network on the profile's port and — only when exactly one machine presents the profile's already-trusted SSH host key — updates the saved address and retries. The host key is the device's identity; the IP was only ever a hint. Fails closed on any ambiguity, and never applies to profiles you haven't trusted interactively first. Works for taps in the app and for automations using the agent endpoint's `run_command`/`connect_profile` (the MacroDroid case from #367). Thanks to ehoeve786 for the use case.

🤖 **Fixed: agent input reaches Mosh, Eternal Terminal, and Reticulum terminals** (#366) — `send_terminal_input` only knew SSH and local sessions, so typing into a mosh session via the agent endpoint failed with "No local session" even though snapshots of the same session worked. Input now routes to whichever transport owns the session, and the error when none does names all five transports.

## v5.68.43

🖥️ **Fixed: desktop sessions get a clean Linux environment** (#373) — X11/VNC, nested-Wayland, and native desktops inherited the Android app process's environment (`BOOTCLASSPATH`, `ANDROID_*`, zygote sockets — 13 stray variables measured on device) and carried no `LANG`. Desktop sessions now start from a clean guest environment matching the terminal path — which also means desktops follow your chosen terminal locale from now on (#374's fix, extended to desktops). Session variables (DISPLAY, dbus, XDG runtime) are layered on top as before. Thanks to sugerpersion for pressing on this — it was a real bug.

## v5.68.42

🌐 **Fixed: your chosen terminal locale actually applies** (#374) — picking a locale (e.g. `zh_CN.UTF-8`) set `LANG` but left `LC_ALL` pinned to `C.UTF-8`, and `LC_ALL` outranks `LANG` for every category — so the choice silently didn't take. Local sessions now export `LC_ALL` alongside `LANG` (which also overrides the stale default in already-installed guests' `.profile`), and freshly installed guests default `LC_ALL` to follow `LANG`. glibc distros still need the locale generated (`dpkg-reconfigure locales`) before programs render it. The locale is also settable via the agent endpoint now (`terminal_locale` preference). Thanks to sugerpersion for the report.

☁️ **Fixed: disconnecting rclone cloud storage works** (#363) — tapping Disconnect on an rclone storage connection (or disconnecting via the agent endpoint) silently did nothing and the card stayed "connected" forever; the rclone session type had been left out of the central disconnect path. Disconnecting mid-OAuth now also cancels the pending auth attempt instead of leaving it running to its timeout. Thanks to hung319 for the report.

🛠️ **Fixed: fakeroot in new proot guests** (#375) — Android kernels lack SysV IPC, so stock `fakeroot` dies with "Function not implemented" under proot (breaking package-build tools that wrap it). Freshly installed guests now prefer the TCP variant via a small `fakeroot` shim where the distro ships one (Debian/Ubuntu do). Existing guests can switch by hand: `update-alternatives --set fakeroot /usr/bin/fakeroot-tcp`. Arch packages only the SysV build, so this can't help there yet. Thanks to sugerpersion for the report.

## v5.68.41

🖥️ **Fixed: X11 desktops now start a dbus session bus** (#370) — launching an X11-over-VNC desktop (Xfce4, or a Custom command (X11) session) left `DBUS_SESSION_BUS_ADDRESS` unset, so desktop components that need a session bus failed to come up — you'd get a bare grey Xvnc screen instead of your desktop. Startup now establishes a dbus session bus before running the session command, so Xfce4's daemons and whatever your custom command launches find the bus. This is also the likely cause of the "Custom command (X11) ignores my command and just starts VNC" report (#361): the command was running but its session couldn't start without dbus. Best-effort — desktops that ship no `dbus-launch` (e.g. Openbox, which needs none) are unaffected. Thanks to sugerpersion for the report.

## v5.68.40

🤖 **New: `run_command` — one-shot SSH commands for automations** (#367) — MacroDroid, Tasker, and cron-style agents can now run a command on a saved SSH connection and read the output back in the same HTTP response, no plugin required: point the automation's HTTP Request action at Haven's agent endpoint (`http://127.0.0.1:8730/mcp` — the URL is shown in Settings → Agent endpoint) with your pairing token and a single `tools/call` POST, and the response body carries `{ exitCode, stdout, stderr }` ready to parse into a variable. It reuses the live connection when the profile is already connected (which is also how FIDO2/encrypted-key profiles work with it); otherwise it makes a one-shot headless connect using the profile's stored password or an unencrypted key. Safety unchanged from the rest of the agent surface: pairing + per-call consent by default, a standing policy scoped to the tool and a specific connection makes it run unattended, host keys are fail-closed TOFU (an unknown or changed host key is refused — connect interactively once to establish trust), and every call is audited. Commands are bounded by a timeout (default 30 s) that returns partial output instead of hanging the macro. Thanks to ehoeve786 for the request.

🖥️ **Fixed: uninstalling one desktop no longer breaks the others** (#368) — with two X11 desktops installed (Custom command (X11) and Native X11 (GPU)), uninstalling one wrongly removed the shared `xterm` package the other relies on, so the desktops' install states fought each other in a loop. Uninstalling a desktop now keeps any package another installed desktop still needs — so removing one leaves the rest intact. This also fixes the same latent hazard for the VNC desktops, which share `tigervnc`. Thanks to sugerpersion for the report.

## v5.68.39

🔌 **Mosh sessions survive network outages of any length** — the client no longer kills a session after 8 seconds of silence. It turns out mosh-server explicitly announces shutdown when your shell exits; Haven's client now listens for that announcement, so silence only ever means the network is away. The transport keeps retrying with the same session key until connectivity returns (exactly like desktop mosh), rebinds its socket periodically so IP changes — Wi-Fi to mobile data, switching networks — recover on their own, and the old "Disconnected — closing in Ns" countdown is now a calmer "No server contact for Ns — retrying" indicator that clears the moment the server answers. Typing `exit` still closes the tab promptly, because that's the announced shutdown, not a guess. Thanks to Biotoza for the report and the groundwork in #365.

## v5.68.38

🧰 **Dependency and toolchain updates** — no user-facing changes, just keeping the build current and secure: Kotlin 2.4.0 (with its matching KSP), OkHttp 5.4.0, the RDP transport's uniffi bindings to 0.32, and sha2 0.11 in the RDP native library. The RDP native library (`librdp_transport.so`) was rebuilt for all three ABIs against the updated bindings, and the whole app was re-verified green (build, unit tests, lint). If your RDP connections behaved before, they behave the same now.

## v5.68.37

🗂️ **Reopening a workspace is reliable now** — restoring a saved workspace with several terminals no longer stalls behind the session picker or stacks duplicate tabs. Each host comes up once and its tmux/zellij/screen sessions attach over that single connection, with all hosts brought up in parallel — so one slow or password-prompting connection no longer holds up the rest of the workspace. Relaunching a workspace you've already opened reuses what's live instead of duplicating tabs, and a session that has since been closed on the host is reattached (and noted as recreated) rather than coming back empty. Workspaces saved before the session-name update heal themselves: the first successful restore pins each tab's session, so the next restore is exact.

🏷️ **Save current** lists each open session as `‹host› tmux ‹name›` (host, session manager, session name) instead of an opaque id, so you can tell which session each row is before you save it.

## v5.68.36

🗂️ **Workspaces reopen your tmux sessions automatically** — restoring a saved workspace now reattaches each terminal to the exact tmux/zellij/screen session it was on, instead of dropping you into the session picker for every tab. Haven records each tab's session when you **Save current** and, on restore, dials the connection and attaches straight to that session by name — so a workspace with four terminals comes back as your four sessions with no prompting. Re-save any workspace made before this update once, so its tabs pick up their session names.

## v5.68.35

🔑 **The Keys tab is always available** (#360) — key and identity management no longer hides on a fresh install. Previously the Keys tab appeared only once you had a key, a step-ca CA, or an SSH connection, so a first-run user who prefers to add keys *before* their first connection had to find key management buried in Settings. It's now always present, like the Desktop and Files tabs.

## v5.68.34

🪪 **New: reusable SSH identities** (#360) — a named identity bundles a username, an optional password, and an optional SSH key, entered once and assignable anywhere. Manage identities on the Keys tab (**Add identity**); assign one per host from the new **Identity** picker in the connection editor's Authentication section, or per group via long-press → **Set identity** — hosts inherit the group's identity unless they override it, including an explicit "use this connection's own credentials" opt-out. The chosen identity's credentials are applied at connect time, so nothing about how you connect changes. Fully opt-in: existing per-host logins keep working untouched. Translated into all 12 UI languages.

🔧 **Fixed: tapping an identity-only host now connects** (#360) — a connection whose username comes from an assigned identity (so its own username is blank) was diverted into the password prompt, whose Connect button stayed disabled until you typed a username — trapping the connection. Tapping such a host now connects straight away, applying the identity's username, key, and password. Verified on-device: an identity-only host authenticates with the identity's key.

🔧 **Fixed: reopening a saved workspace now restores the connection** — launching a workspace from a cold start (nothing connected yet) silently failed to bring up its SSH terminals: each tab needs a live session to attach to, and none was dialled, so it no-opped. The launcher now dials a workspace's SSH hosts that aren't up, waits for the connection, then opens the terminals on it — so "one tap reopens them all" works from a fresh launch, not only when the host was already connected.

## v5.68.32

🖥️ **New: Custom command (X11) desktop** (#361) — termux-x11-style custom sessions for the Linux VM. The Desktops view gains a **Custom command (X11)** entry: Haven still runs the X server and the VNC display, but the session command is yours — e.g. `dbus-launch startxfce4` — instead of a fixed catalog desktop. It installs only what it needs (~15 MB: X server, dbus, xterm); your WM/DE comes from the distro's own package manager. Edit the command any time from the desktop row — changes apply on the next start, no reinstall — and a blank command routes into the editor instead of launching an empty screen. The usual X11 constraint applies: software rendering, so desktops that require a GL compositor (GNOME Shell, KWin) still won't start (#261).

## v5.68.31

🔄 **New: automatic backup push** (#359) — the encrypted backup can now keep itself current on your remote. Turn on **Push automatically** under Settings → Backup → Sync to a remote: Haven re-pushes the encrypted backup a couple of minutes after settings change (a burst of edits collapses into one push), plus a daily catch-up, with each result recorded in the connection audit log. Enabling asks for your backup password once and stores it encrypted on the device so background pushes can run without prompting — the dialog says exactly that, and turning auto-push off deletes it. Push-only by design: restoring (Pull) stays a manual action, so automatic sync can't silently overwrite your local config. SFTP destinations connect on demand and suit background sync best; SMB/rclone destinations still need to be connected. Translated into all 12 UI languages.

## v5.68.30

📜 **Fixed: scrolling fought tmux/nano/vim and painted stale history over them** (#255) — with a full-screen app (tmux without `mouse on`, nano, vim, less) on screen, a one-finger swipe scrolled Haven's local scrollback — which for these apps is the frozen pre-app history, so the display showed old content and rubber-banded on every redraw. Swipes over a full-screen app now send arrow keys to the app itself (as Termux does), so tmux, nano, vim, and less scroll their own content smoothly. Normal shell scrollback, two-finger local scroll, long-press selection, and `mouse on` behaviour are unchanged; profiles that disable the alternate screen keep local scrolling.

## v5.68.29

📟 **New: "Agent log" button on the ongoing notification** (#239) — while the agent (MCP) endpoint is running, the persistent notification carries an **Agent log** action that jumps straight to the Agent Activity screen, including from a cold start or from behind the biometric lock. The expanded notification also now lists each session on its own line, so the MCP status line (`running <tool>…` / last error) is no longer truncated behind other connection names.

## v5.68.28

🖥️ **Fixed: tmux session manager failed on hosts addressed by IP** (#358) — sessions are auto-named after `user@host`, so an IP host produced a name like `user-10.0.0.5`; tmux treats `.` and `:` as pane separators and refused to attach, and the connection closed with the misleading *"Shell closed — is your session manager installed on this host?"* error. Dots and colons in session names are now replaced with dashes (`user-10-0-0-5`). Thanks @Panthaaaa for the precise diagnosis.

## v5.68.27

🛟 **Fixed: restoring a backup could leave the app crashing on launch** — if your backup was taken after you'd changed the terminal background opacity, mail font size, or app-window scale, restoring it corrupted that setting and the app then crash-looped on every open, recoverable only by clearing all app data. Restore now keeps those settings the right type, **and this update self-heals an install already stuck this way** — just update and reopen; your connections and keys are intact. (Affected the existing Restore, not only the new remote sync below.)

☁️ **New: sync your encrypted backup to a connection you already have** (#323) — Settings → Backup → "Sync to a remote": pick an existing SFTP/SMB/rclone connection and a file path, then Push (encrypt + upload) or Pull (download + restore). Same AES-256-GCM encryption as the file backup — the remote never sees your config in the clear. Manual push/pull for now; connect the destination first.

## v5.68.26

🔧 **Build/CI reliability** — raised the Gradle build heap so the release build stops intermittently failing while packaging the 32-bit ARM app (a bundletool out-of-memory that wasted release runs on reruns) (#356). No app-facing change.

## v5.68.25

🔎 **The AI-assistant screen-reader tool worked only in debug builds — now it works in the shipped app** — `dump_haven_ui`, which lets a paired assistant read Haven's on-screen controls, returned "No Compose view in the foreground window" in every release build (the code optimiser renamed the classes it looks for). It never worked for anyone running a real build. Fixed, with a CI guard so it can't silently break again.

👁️ **An assistant can now see approval sheets and dialogs, not just the main screen** (#355) — the consent/pairing sheet renders in its own window that the screen-reader tool couldn't see, so the app's most safety-critical prompt was invisible to an assistant (it could be waiting on your approval without being able to tell you what for). It's now readable, tagged by which window it belongs to. Strictly read-only: an assistant can see the sheet but cannot tap it — approval stays with you, on the device.

## v5.68.24

📁 **Uploading a folder with sub-folders to an SMB share now works** (#273) — v5.68.23 fixed this for SFTP and missed the identical bug in the SMB path, where the first file inside a sub-folder failed because its parent directory was never created. (Local and cloud/rclone destinations were never affected.)

🛡️ **An agent can now see that its action is waiting for your approval, instead of guessing** (#355) — since v5.68.22 a request that arrives while Haven is in the background waits for you rather than being denied outright, but nothing told the AI assistant that: a waiting request and a refused one looked identical from its side, so it would give up or retry pointlessly. A new read-only tool lets it observe the approval queue — what's being asked, by which client, and since when. It cannot answer a prompt: only you can, on the device. This also fixes the waiting request being invisible internally, which is what made the old behaviour indistinguishable.

## v5.68.23

📁 **Uploading a folder that contains sub-folders now works** (#273) — it didn't. Folder upload asked the destination to create each file's parent directory one level at a time, so the very first file inside a sub-folder failed ("No such file") because its grandparent didn't exist yet, and the whole upload aborted. Only completely flat folders ever uploaded successfully. Parent directories are now created properly, once per directory. Found by testing a real Termux folder on a phone rather than trusting the code comment, which claimed this already worked.

⏱️ **Measured: the v5.68.22 folder-scan speed-up, on a real Termux folder** — 400 files: 1.6 s → 0.16 s. 4,000 files: **14.4 s → 0.29 s**. The old scan cost grew with every file; the new one barely moves. If a folder upload used to sit on a blank screen for half a minute, that was roughly 8,000 files' worth of waiting.

## v5.68.22

🛡️ **An agent action that arrives while Haven is in the background now waits for you instead of being denied on the spot** (#337) — previously, if an AI agent called a tool needing your approval while you were in another app (even one Haven itself had launched, like the system installer), the call failed immediately with "denied", and nothing you'd done said no. Now the call holds, the heads-up notification tells you it's waiting, and opening Haven shows the approval sheet for that *same, still-live* call — tap Allow and it proceeds. It's still denied automatically if you never answer, and it can never be approved without you: Haven does not become a silent automation channel. Device-verified end to end, along with the pairing-loop guards from v5.68.21 (a spamming client can't stack duplicate prompts, gets a two-minute cooldown after a Deny, is rate-limited across renamed retries, and can be silenced with one tap on **Block**).

📁 **Uploading a folder from another app's storage is dramatically faster and no longer looks hung** (#273) — picking a folder from, say, Termux could sit on a blank screen for half a minute even for a few megabytes: Haven asked that app for each file's name, type and size in separate cross-process queries, roughly three round trips per file. Each folder is now read in a single query, and the scan shows "Scanning… N files" while it works, so a slow source looks busy rather than dead. It can also be cancelled mid-scan now. (Measured against a simulated provider — if you hit this with a real Termux folder, please say whether it's fixed for you.)

👻 **New "Hide from recent apps" toggle** (Settings → Advanced, off by default) (#239) — hides Haven's card in the recents screen while sessions keep running; reopen from the app icon.

🔧 **Dependency and CI maintenance** — appcompat 1.7.1, hilt 2.60.1, datastore 1.2.1, smbj 0.14.0, xz 1.12, androidx.browser 1.10.0, hilt-work 1.4.0, mockk 1.14.11, and rustls 0.23.41 (the RDP native library is rebuilt for all three architectures). Two CI flake sources removed.

## v5.68.21

🖥️ **Boot a full QEMU system VM and drive it from Haven's own viewer** (#326) — alongside the proot desktops there's now a "System VM" manager (Desktop → Manage): import a raw/qcow2 x86_64 disk image, and Haven boots it with `qemu-system-x86_64` inside the active proot, real kernel and all, with the display on a loopback VNC port rendered by the existing VNC viewer — keyboard input included. The agent gets the same lifecycle over MCP (system-VM `list/import/start/stop/delete` verbs). Honest caveats, by design: unrooted Android has no `/dev/kvm`, so the VM runs under TCG emulation — around two minutes to a login prompt and a visibly slow framebuffer (fine for a boot-once console or light desktop; heavy desktops will drag) — it needs a distro whose qemu ships VNC support (Debian's does; Alpine's stripped build doesn't), one VM at a time, and x86_64 guests only so far. This is what #325's qemu-user can't do: a real foreign-arch kernel with its own block/net stack, not just translated binaries.

🛡️ **A misbehaving MCP client can no longer trap you in a pairing loop** (#337) — a client re-sending a stale token in a retry loop used to raise a fresh "Pair?" sheet per attempt (tap Pair, it asks again — four times in a row in the reproduced case) while real consent prompts starved behind them. Retries for a name already on screen now join that sheet instead of stacking duplicates, an explicit Deny silences that client's re-asks for two minutes, at most three pairing sheets can be raised per minute across *all* client names (the reproduced spammer rotated its name per call), and the pairing sheet gains a one-tap **Block** button that silences the client for the session (undo via Settings → Forget remembered allows). The consent sheet also now says when more requests are waiting behind the visible one, so a second client's prompt isn't mistaken for the action you just triggered. Block is translated in all 11 languages.

🔧 **Agent-created VNC/RDP/SPICE connections land on the right port** (#353) — `create_connection` advertised `vncPort`/`rdpPort`/`spicePort` arguments but only honoured the generic `port`, so e.g. a SPICE profile aimed at 5930 silently landed on 5900.

📦 **Debian 13 (Trixie) — the current Debian stable — joins the distro picker** (#253) — offered alongside Debian 12 (Bookworm), which stays for anyone who wants oldstable. Same proot-distro tarball lineage as Bookworm, all three architectures (arm64/x86_64/armv7), checksums verified by download against proot-distro's published values. The mirror picker works on it unchanged.

## v5.68.20

🖥️ **Foreign-architecture Linux distros are now offered in the distro picker** (#325) — the "＋ Add another distro" list only ever showed distros built for your phone's own CPU, so running, say, an x86_64 Debian on an arm64 phone meant knowing to hand-type a rootfs URL into Import rootfs. Every built-in distro now also appears as an emulated variant for each foreign architecture this build can run ("＋ Debian 12 (Bookworm) x86_64 — emulated, slower"), installed through the same path as before (the download is arch-detected and transparently run under qemu-user). It's discovery, not a new mechanism — and it's clearly labelled "emulated, slower" so the speed trade-off is obvious. Verified on an arm64 device: all five built-ins offered as x86_64 variants.

🔌 **Opening a USB drive with several attached now lets you pick which one** (#287) — "Open USB drive…" assumed a single drive and errored out ("pass deviceName") when more than one mass-storage device was plugged in; only the agent (MCP) path could choose. It now shows a short picker listing the attached drives. Opening a single drive, or none, is unchanged.

## v5.68.19

⌨️ **Local shells now track bracketed-paste and mouse modes** (#336) — an agent-opened local shell had no DECSET scan at all, and a local shell adopted into the Terminal UI got dead stub flows installed over the working ones, so `bracketPasteMode` read false forever. Two consequences fixed: `send_to_agent` now bracket-pastes multi-line messages to a REPL running in a local shell (verified on-device against bash 5.2 in the Alpine proot — a two-line message lands as one submitted paste, and drops back to plain input when the REPL exits), and an adopted local tab's own paste-wrapping now follows the live stream instead of never wrapping.

## v5.68.18

🔒 **Remote-desktop connections now pin the server's TLS certificate on first use** — a security review of every connection type found the VNC (VeNCrypt/X509) and RDP TLS paths accepted *any* certificate, leaving both open to man-in-the-middle interception. Both now record the certificate the first time you connect and refuse a changed one until you explicitly accept it — the same trust-on-first-use model as SSH host keys, sharing one trust store. From the same review: silent SSH connects (background and agent paths) fail closed on an unknown host key instead of proceeding; mail accounts configured for TLS now *require* STARTTLS rather than silently falling back when the server doesn't offer it; VNC remote→local clipboard sync is opt-in (default off), so a compromised server can't quietly read what lands on the phone's clipboard; backup encryption moved from 100k to 600k PBKDF2 iterations under a versioned envelope; rootfs archive extraction guards against zip-slip path traversal and deletes symlink-safely; and the terminal's native JNI layer got bounds/overflow hardening. The new host-key and clipboard strings are translated in all 11 languages.

🤖 **`send_to_agent` no longer garbles messages to plain shells** — it always wrapped the message in bracketed-paste markers, so a target that never enabled bracketed paste (a plain busybox/dash shell) received the markers as literal text and mangled the command. It now wraps only when the target has actually turned bracketed paste on (#226).

🔌 **The agent (MCP) endpoint now self-heals and no longer stalls on non-ASCII** — two fixes to the agent transport that the SSH terminal beside it already got right. The endpoint's accept loop is a background thread that the OS can kill when it trims the app; nothing was restarting it, so a still-up carrier could sit in front of a dead endpoint until you toggled the setting. It now revives on the same triggers the SSH sessions use (return-to-foreground and network-available). Separately, the request parser counted characters against a byte length, so any tool call carrying a multibyte character (an emoji, CJK, an accented letter) stalled until a 70-second timeout — it now reads the body by byte length and returns instantly. Both were reproduced and fixed on-device.

🔒 **Agent endpoint security hardening** — a staged review of the agent (MCP) transport, bringing it to the same bar as the SSH stack (`docs/design/mcp-backbone.md`). The request parser now caps body and header size (an oversized `Content-Length` could exhaust memory) and rejects cross-origin browser requests to the loopback endpoint. Beyond that, three changes tighten *who* an agent client is and *what* it may do:

- **Pairing tokens.** A paired client is now identified by a 256-bit secret it was issued when you approved it — not by the name it claims. It sends that token on every request; only its SHA-256 is stored on the device. A client that presents no token (or a wrong one) is treated as new and must be approved again. Approving a client on the phone is the one and only way in.
- **Un-pairing takes effect immediately.** Removing a client (from the tool or Settings → Agent endpoint → Paired clients) now revokes its token on the spot, not just after the next app restart.
- **Tunnelled traffic is never treated as on-device.** The "trust local clients" option applies only to genuine on-device clients; a client reaching the endpoint through a reverse tunnel still has to be approved, even though it arrives on `127.0.0.1`. Loopback trust is also **off by default** now.

Each of these was verified on-device against the live endpoint. Existing clients re-approve once on first connect after updating; configure your client (or the failover proxy) to send the token it's issued to stay paired across reconnects.

📖 **The agent's full tool surface is documented** — `docs/mcp-tools.md` lists every tool an agent can call, its arguments, and exactly when Haven asks for your approval (every call / once per session / never), generated from the live code so it can't drift. Under the hood the transport was re-architected into a shared protocol module and per-domain tool providers, with no change to how any tool behaves.

## v5.68.17

🖼️ **Agent-presented web pages, images and PDFs get a fullscreen view and clearer window controls** — pages the AI opens on screen now run with JavaScript and DOM storage enabled (previously many rendered as a blank white view), and the window chrome matches Haven's other windowed apps: an explicit ✕ closes the window (the old top-bar affordance read as "minimise"), and web/image content has a fullscreen toggle beside it that opens an immersive view with an exit control, rather than overlaying the content.

## v5.68.16

🖥️ **RDP to Linux xrdp servers now renders — previously a blank screen** — two long-standing gaps found by smoke-testing against a modern EGFX-capable xrdp: Haven never registered the DisplayControl virtual channel (xrdp aborts *all* channel processing when it's refused, so no frame ever arrived), and xrdp's Planar-codec tiles — which it uses for the greeter and much session content — were silently ignored. Both fixed: DisplayControl is registered and answered with the session's monitor layout, and Planar tiles decode through the RDP 6.0 bitmap decoder. Verified host-side (framebuffer dump) and on-device: the xrdp login greeter renders pixel-perfect. Windows RDP is unaffected.

⌨️ **Keyboard works immediately when switching Desktop → Terminal** — the terminal only claimed the keyboard on first composition, but adjacent screens stay composed while swiping, so returning to the terminal showed the keyboard while the keys still went to the desktop tab until you switched away and back again. The terminal now re-claims input every time its screen becomes active.

✂️ **Selection handles follow reading order** — after a backward drag (right-to-left or bottom-to-top), the *start* handle now sits on the top-left-most character as a left-to-right reader expects, instead of wherever the finger first went down. (The copied text was always correct; only the handles were swapped.)

🔧 **Toolchain and dependency refresh** — Android Gradle Plugin 9.2.1 + compileSdk 37 (unlocking hilt 2.59.2 and lifecycle 2.11), ironrdp 0.9-era stack (session 0.10, connector 0.9, input 0.6, new egfx crate), Robolectric 4.16.1, tailscale 1.100. No user-visible behaviour change expected from these beyond the fixes above.

## v5.68.15

🎯 **Pinch-zoom no longer breaks touch→text mapping in the terminal** — the gesture handler kept the pre-zoom character metrics captured in its closure (its `pointerInput` never restarts on a font change), so after any pinch-zoom every tap, long-press selection, handle drag and forwarded mouse click mapped through the old cell size while the screen drew at the new one: selecting a line grabbed the wrong text, worsening away from the top-left. Metrics are now read through `State` inside the handler, so touch mapping always matches what's rendered. Reported live while trying to copy a command after zooming out. (A crash reported around the same interaction is still under investigation — a stack trace is needed; if you hit it, logcat output on the issue tracker helps.)

🌍 **110 untranslated strings localised in all 11 languages** — everything added since the last i18n pass had shipped English-only: the desktop options/custom mounts/rootfs-import/USB-drive screens, rclone config import, deeplink connect confirmations, age encrypt/decrypt actions and identities, audio bridge and prompt-character settings, and the two-finger gesture accessibility descriptions.

📦 **Dependency refresh** — jsch 2.28.3, JavaMail 1.6.8, Navigation 2.9.8, tink 1.22.0, Compose BOM 2026.06, biometric alpha07, ironrdp-cliprdr 0.6 + ironrdp-tls 0.2.1, tailscale 1.100.0, and the GitHub Actions pins (checkout v7, artifact v7/v8, gh-release v3).

## v5.68.14

Follow-ups to the v5.68.13 rootfs-import work (#328) and the self-update path (#331), both found while verifying on-device.

📦 **Imported proot-built rootfs: long symlink targets no longer truncated** (#328) — v5.68.13 flattened the `.l2s.` link2symlink artifacts a Termux/proot-built rootfs carries, but the import's tar reader only handled GNU long *names* (type `L`), not long *link targets* (type `K`). Every Termux `.l2s.` target is an absolute path well over 100 characters, so it was read from the truncated 100-byte header field, lost its `.l2s.` basename, and slipped past the flattening. Type `K` is now parsed like `L`; a GNU-format tar with a 105-char link target was verified to import to a clean tree on-device. (Long link targets in the rarer PAX tar format are still unhandled — use GNU `tar`, which is the default for `tar(1)` and busybox.)

📥 **Truncated APK downloads are rejected, not staged** (#331) — a dropped connection mid-download produced a partial APK that still started with the zip magic bytes, so it passed the sanity check and was handed to the installer, which failed on-device with "problem parsing the package" — while the install had already reported success. Downloads (URL and backend) are now checked against the advertised length; a short read is deleted and surfaced as a failure with the byte counts, so it's retryable rather than a mystery.

## v5.68.13

Agent↔agent turn primitives over MCP, plus terminal-agent plumbing and port-forward fixes found while verifying them on-device (#226).

🤖 **New MCP tools: `await_turn` / `read_last_turn` / `isAgentRepl`** — turn-based conversation with whatever runs in a terminal session: block until the session is idle at a prompt (OSC 133 segments when the shell emits them, Claude-Code-aware screen heuristics otherwise — including NUL-padded fresh screens, stale shell-integration rows left under a running REPL, and ASCII spinner frames), then read the last completed turn (semantic command output, or the last bulleted block scraped above the REPL's input box with dividers and tmux status lines stripped). `list_sessions` marks which session is an agent REPL. Device-verified against plain busybox shells, an OSC 133-integrated prompt, and a live Claude Code session (#226).

🔧 **Agent-opened shells: the agent's view stays live** — `feed_terminal_output` injected into the UI tab's emulator instead of the one the agent tools read (silent no-op), and any Terminal-tab rebuild silently disconnected the agent emulator from the PTY (frozen snapshots while raw scrollback kept flowing). The agent tee now lives beside the scrollback ring and survives tab adoption and reattach.

🔌 **Local port forwards: honest activation and TIME_WAIT-proof rebind** — re-binding a `-L` forward right after a bulk transfer through it could fail against TIME_WAIT sockets (jsch binds without SO_REUSEADDR) yet still be reported active, leaving a listed-but-dead tunnel. Binds now retry "already in use" for ~2.3s, and `add_port_forward` reports `activated:false` with the reason when the bind genuinely failed (the rule stays saved for the next connect).

📦 **Imported rootfs: proot build artifacts flattened** (#328) — a rootfs built under a proot (Termux proot-distro, or a Haven guest) carries `.l2s.` symlink chains wherever dpkg hard-linked its database backups, with absolute paths of the *build* system baked in (e.g. `/data/data/com.termux/…`). Imported verbatim those links dangle — the root of the "`dpkg-divert: error creating new backup file … Operation not permitted`" reports. Import now materializes each such link from its sibling payload, so debootstrap/proot-built tarballs come in clean.

## v5.68.12

Keyboard fixes for SwiftKey and the compose overlay, plus a usable prompt on Void (#298, #253).

⌨️ **SwiftKey: lines no longer concatenate with the previous command** — SwiftKey keeps its internal composition context across Enter, so after one executed command the next word could reach the shell prefixed with the dead line (`nasls`, `naslsls` — with the old text visibly still in SwiftKey's suggestion bar). Haven now restarts the IME session at the Enter line boundary in Standard keyboard mode, the canonical signal for the keyboard to drop its prediction context. Regression-checked on-device with SwiftKey, Gboard and HeliBoard (no flicker or lost keystrokes); the failing configuration itself is reporter-specific, so confirmation on #298 is still open.

📝 **Compose (中) overlay no longer hides earlier words while you type the next** — the accumulated buffer and the keyboard's in-flight word were drawn at the same spot, so keyboards that compose every word (HeliBoard) appeared to erase the previous word until Enter. Both now render as one run. Device-verified with HeliBoard.

🐧 **Void Linux: usable shell prompt out of the box** — the seeded `/root/.profile` used bash-only prompt syntax, which Void's dash shell printed literally (`\[\033[32m\]\u@proot…`) with no line editing (arrow keys echoing `^[[H`). New installs/imports get a shell-aware prompt, and if bash is installed (`xbps-install -S bash`) the login shell hands over to it automatically (#253).

## v5.68.11

Mosh startup failures now show their real error instead of the install guide (#297).

📡 **Mosh: the real `mosh-server` error is finally surfaced** — when `mosh-server` was installed but refused to start (most commonly the server's UTF-8 locale isn't generated), Haven still showed the "mosh isn't installed" setup guide. The v5.60.7 fix for this defeated itself: its missing-binary check matched the phrase "No such file" anywhere in the output — and the locale error's own text contains exactly that phrase, so the most common failure was re-classified as "not installed" and the detailed error never appeared. The check now only matches output lines that actually name `mosh-server`, so a locale failure shows the real message (including the `locale-gen` hint). The reporter's exact error output is now a regression test.

## v5.68.10

Two fixes: compose (中) mode swallowed Enter, and imported rootfs lost hard-linked files.

⌨️ **Compose (中) mode: Enter now executes the line** — with the compose overlay active, Enter committed the buffered text but silently dropped the newline (and with an empty buffer, dropped the keypress entirely), so composed lines echoed concatenated on one prompt and never ran. Enter now submits the committed text like a normal keystroke. Device-verified with Gboard and HeliBoard: `ls` ⏎ executes every time. (Same #298 symptom family as v5.68.8's Standard-mode fix, different layer.)

📦 **Imported rootfs tarballs: hard-linked files no longer vanish** — in a wrapped tarball (the shape of every proot-distro-style import), hard-link entries pointed at an unstripped archive path, so the linked file was silently missing from the extracted rootfs; hard links that did extract came out with the app's umask instead of the archive's mode (losing exec bits on linked binaries). Both fixed (#328); the v5.68.5 mode restore itself was also verified exact on-device. If a previously imported rootfs behaves oddly, re-import it.

## v5.68.9

Agent-driven APK installs no longer time out on slow links (#331).

📲 **`install_apk_from_url` now stages in the background with pollable progress** — downloading a large APK over a slow link (e.g. updating Haven remotely while traveling) held the MCP request open for the whole transfer, so the call timed out while the install silently continued, leaving the agent blind. The tool now validates the URL synchronously, then downloads and installs in the background, returning `{pending, staging}` immediately. Both install tools (`install_apk_from_url`, `install_apk_from_backend`) publish a live `activeInstall` snapshot in `get_app_info` — phase (connecting / downloading / installing) plus bytes transferred — and the terminal outcome lands in `lastInstall`, including download failures that were previously invisible. Device-verified over a WireGuard-jump travel network, including a real mid-download network abort surfacing as a clean pollable error.

## v5.68.8

Fixes lines being lost or concatenated on Enter with the Standard keyboard (#298).

⌨️ **Enter now reliably executes the line in Standard keyboard mode** — with a composing keyboard (HeliBoard, swipe/gesture input, and others) in Standard mode, pressing Enter could fail to submit the typed line: the shell either executed an empty line while the text stayed stuck in the composition (Enter "only drew a new prompt"), or received the text with the Enter silently dropped — so successive commands concatenated on one prompt (`ls` ⏎ `ls` ⏎ `exit` arrived as `lslsexit`). Two distinct holes fixed: an accepted composition that was never sent to the shell, and newlines being stripped from keyboards that submit the line as a single commit (which also broke multi-line clipboard paste). Device-verified before/after with HeliBoard: the same key sequence that produced `lslsexit` now executes three lines and exits the shell. Known remaining gap: in the opt-in 中 compose-overlay mode, Enter can still be swallowed — tracked separately.

## v5.68.7

Optional: run Android's own native binaries inside a Local Linux shell (#304).

📦 **New "Expose Android system to guest" toggle (off by default)** — when enabled (Desktop → Manage → Options, or MCP `bind_android_system`), Haven binds Android's read-only `/system`, `/vendor`, `/apex`, `/product`, `/system_ext` and `/odm` into the proot guest, so the local Linux environment can run Android's own native tools — e.g. `/system/bin/getprop`, `toybox`. Left off by default because it exposes device and vendor internals; the partitions are mounted read-only, so the guest can't modify them. Device-verified: with the toggle on, `getprop ro.product.model` and `toybox uname` run inside the guest. (`/linkerconfig` isn't bound — it's SELinux-blocked for the app and unnecessary; Android's linker falls back to a default and still resolves its libraries.)

## v5.68.6

Shows your device model as the terminal "Host" line in neofetch/fastfetch (#304).

📟 **`neofetch`/`fastfetch` now show your device model instead of a blank Host** — inside a Local Linux (proot) shell these tools couldn't determine the hardware "Host", so the line came out empty: under proot there's no DMI, the device-tree model node is SELinux-unreadable, and `getprop` isn't reachable. Haven now seeds the device model (from `Build.MANUFACTURER`/`Build.MODEL`) where both tools look — `/tmp/sysinfo/model` for neofetch, and a bind over `/sys/firmware/devicetree/base/model` for fastfetch — across every proot launch path (terminal, one-shot, and desktop). Device-verified: Host now reads e.g. `OnePlus CPH2655`. (The separate request to bind Android's `/system`/`/vendor` into the guest is not included — it carries real SELinux/cross-device risk and needs a concrete use-case first.)

## v5.68.5

Fixes rootfs file permissions being lost on extraction (#328).

🔧 **Custom rootfs imports and distro installs now keep their file permissions** — Haven's tarball extractor was applying the Android app's restrictive umask (0077) instead of the permissions stored in the tar, so extracted directories came out `0700` and files `0600` regardless of the archive. On a custom-imported rootfs this could leave `/var/lib/dpkg` under-permissioned and make `apt`/`dpkg` fail with `error creating new backup file … Operation not permitted`. The extractor now restores each entry's exact mode from the tar. Re-import an affected rootfs to pick up correct permissions; an existing install can be repaired with `chmod 755 /var /var/lib /var/lib/dpkg`.

## v5.68.4

Two fixes: SSH hardware-key auth ordering, and a Native X11 desktop teardown crash.

🔑 **"Any hardware key" no longer prompts ahead of a primary software key (SSH)** — with a software key as your primary auth method and "Any hardware key" as a secondary fallback (and 2+ hardware keys enrolled), Haven asked you to present a hardware key during connect setup — *before* it even tried the primary software key that would have logged you in. It now defers that prompt: the software key is offered first, and the hardware-key pool is only exercised if it fails. When "Any hardware key" is your primary/only method, the present-your-key prompt is unchanged.

🖥️ **Native X11 (labwc) desktop no longer crashes the app on teardown** — stopping or restarting the on-device GPU desktop could crash Haven with a native use-after-free in the Wayland compositor (`liblabwc_android.so`) as it tore down. Fixed by clearing a dangling scene-node reference the moment the surface is destroyed. (Separate from backgrounding, which keeps the compositor alive.)

## v5.68.3

Fixes duplicated terminal input on the default keyboard for some IMEs (#298).

⌨️ **Typed input no longer doubles in the terminal (Secure keyboard mode)** — with the default (Secure) keyboard, a keyboard that *composes* words as you type — swipe/gesture typing, Samsung Keyboard, and some third-party IMEs — could send each word to the shell twice: you'd type `ls` and the shell would receive `lsls`. The duplicated characters also left the prompt non-empty, so Ctrl+D wouldn't exit the shell. The word is now sent once, reconciling only autocorrect/trailing-space differences. The earlier #298 fix covered only Standard keyboard mode; Secure — the default — had a separate gap. Verified with new regression tests; on-device confirmation for specific keyboards is still welcome.

## v5.68.2

Build-only fix so Haven builds from source on F-Droid (#327). No app-facing change from v5.68.1.

🔧 **Fixes the from-source FFmpeg build on F-Droid** — `build-ffmpeg/build.sh`'s SDK-CMake auto-detection ran `ls .../cmake/3.31.* .../cmake/3.22.*` and, when only one version is installed (as on F-Droid's buildserver, which installs just CMake 3.31.x), `ls` exits non-zero and `set -euo pipefail` silently aborted the whole FFmpeg build. This only affected builds that compile FFmpeg from source (F-Droid / reproducible builds); the GitHub release APKs ship the committed `.so` and were never affected, so v5.68.2's binaries are equivalent to v5.68.1's.

## v5.68.1

Brings the nested-Wayland desktops to 32-bit ARM (#327).

🖥️ **Nested-Wayland desktops (Sway, Cage, Hyprland, niri) now work on armv7** — the `libhaven_wayvnc_shim.so` capture-fallback shim (which runs inside the distro alongside `wayvnc`) is now cross-built for `armeabi-v7a` too, so those compositors render instead of grey-screening on the 32-bit build. Combined with the already-working VNC desktops (Openbox, Xfce4), the only local desktop still arm64-only on armv7 is the on-device GPU compositor (*Native X11 (GPU)*, which needs `liblabwc_android.so`). Not yet tested on real 32-bit hardware.

## v5.68.0

Adds a 32-bit ARM (armv7) build so Haven runs on older / 32-bit-only Android devices (#327).

📱 **New `armeabi-v7a` (armv7) flavor** — Haven previously shipped only `arm64-v8a` and `x86_64`, so 32-bit-only devices couldn't install it. There's now an `armv7` build with the full 32-bit native stack: PRoot + loader, the Go bridge (`libgojni` — WireGuard/MCP, rclone, mail), the Rust RDP and SPICE transports, the terminal (`termlib`), the OCR/scan libs (tesseract/leptonica), and FFmpeg (media conversion — now built for `x86_64` too, not just arm64). All five proot distros (Alpine, Debian, Ubuntu, Arch Linux ARM, Void) have armv7 rootfs images wired in. Local Linux desktops **over VNC (Openbox, Xfce4)** work on armv7 too — the X server and desktop run inside the distro, so they need no arm64-only libs. What's **arm64-only** on armv7 (same as the x86_64 build) is the on-device GPU compositor (the *Native X11 (GPU)* desktop — `liblabwc_android.so` + virgl + Xwayland) and the nested-Wayland compositors (Sway, Cage — their VNC shim isn't built for 32-bit in this release); remote desktops (RDP/VNC/SPICE) and everything else work. The x86_64 and app-level paths are verified in an emulator (app launches, proot/`apt` run, FFmpeg encodes H.264); not yet tested on real 32-bit hardware.

## v5.67.2

Fixes undeletable files inside proot distros (#329).

🧹 **A broken `link2symlink` stub no longer becomes un-removable** — PRoot's `--link2symlink` extension represents hard links as hidden `.l2s.` symlink chains. If those hidden backing files went missing (an interrupted `dpkg` run, or a rootfs copied/tarred without the `.l2s.*` files), the leftover stub could no longer be `stat`'d — so `ls`, `rm`, and `find` all failed on it with `Operation not permitted`, and `rm -rf` of any directory containing one aborted with "Directory not empty". PRoot now fails soft on a broken chain: the stub behaves like an ordinary dangling symlink and can be removed normally. Verified on host and on-device (arm64): a stub whose `.l2s.` files were deleted now `lstat`s cleanly (was EPERM) and `rm` removes it.

## v5.67.1

Candidate fix for `apt`/`dpkg` failing inside proot distros with a backup-file permission error (#328, #324) — pending confirmation from the reporter.

📦 **PRoot prefers a real hard link for `dpkg`'s `-old` database backups** — `dpkg` backs up its database files (`/var/lib/dpkg/status`, `/var/lib/dpkg/diversions`) by hard-linking them to a `-old` copy, which surfaced for one reporter as `dpkg-divert: error: error creating new backup file '/var/lib/dpkg/diversions-old': Operation not permitted`. PRoot's bundled `--link2symlink` extension was rewriting *every* hard link into its symlink-emulation unconditionally; PRoot now attempts a real hard link first and only falls back to that emulation when the underlying `link()` fails. Where a real hard link succeeds, `dpkg`'s backups match a normal Linux system (no `.l2s.` artifacts). **Caveat:** on the test device (OnePlus, Android 15) native hard links are denied to the app by the platform, so the change falls back to the existing emulation there and has no observable effect — the reporter's failure could not be reproduced, so this is not yet confirmed to fix it. The earlier #324 rootfs-import hardening (v5.66.3) was based on a wrong diagnosis (a directory at a dpkg DB path fails earlier with "Is a directory", not this backup error); it was left in place as harmless hardening. The change is verified to not regress `apt`/`dpkg` (host + on-device).

## v5.67.0

Encrypted (LUKS), writable, and multi-drive USB support (#287); MCP reconnects reliably; five reliability fixes found along the way.

🔐 **Encrypted (LUKS) drives now unlock** — a locked partition (previously reported read-only-locked with no way in) can be unlocked with its passphrase and mounted, against the drive's already-running helper VM — no reboot needed.

✏️ **Writable mounts** — "Open USB drive (writable)" mounts read-write instead of read-only, for edits and repairs. Every write flushes immediately (no write-back cache to lose to an unexpected kill), and closing a drive explicitly syncs and unmounts before the VM shuts down.

🗄️ **Multiple drives at once** — open more than one USB drive concurrently (up to a phone-resource limit), each in its own helper VM.

🧰 **Recovery/forensics toolset** — the helper Linux now bundles `testdisk`/`photorec`, `gdisk`/`sgdisk`, `parted`, `smartmontools`, and `ddrescue`, usable from a terminal into the drive's VM.

🔌 **MCP reconnects reliably without a force-stop** — MCP used to carry its tunnel over its own separately-authenticated background SSH session, whose headless auth can't use FIDO2 keys and would retry a doomed login forever once its other keys stopped working. MCP now rides your already-connected interactive SSH session instead — a Settings status row and `get_app_info`'s new `mcpCarriers` field show which route is actually carrying it.

🔧 **Five reliability fixes found during testing**: a keep-alive against Android suspending an idle USB device mid-session (which used to block all further enumeration until a physical replug), de-duplicated "USB: …" bookmarks by the drive's serial number instead of piling up a new one on every replug, a mount fallback that only exists for ext4/xfs was being tried on every filesystem (wasting the one fallback a non-ext4/xfs stick gets), raw USB transfers weren't synchronized against each other and could silently truncate above ~16KB — surfacing as the device resetting mid-write, most visibly formatting a LUKS header — and unlocking a LUKS partition could report success even when the mount had actually failed, because the guest's terminal echoes a command back as it's typed and that echo alone could satisfy the "done" check before the command had run; unlocking now verifies the real mount state before reporting back.

Drivable over MCP (`unlock_usb_drive_partition`, `open_usb_drive`'s `writable` param, `list_usb_drives`' `vms[]` array). Updated guide: [Reading USB drives](https://github.com/GlassHaven/Haven/blob/main/docs/features/usb-drives.md).

## v5.66.3

Hardens the custom rootfs importer against malformed tarballs (#324).

🛡️ **Rootfs import handles a path reused with the wrong type** — Haven's tarball extractor (used for both built-in distro downloads and "Import rootfs…") now clears a path first if a later tar entry reuses it as a different type than an earlier one (e.g. a leftover directory placeholder later replaced by a regular file). Previously this could silently no-op or throw instead of letting the later entry win, potentially leaving an extracted file as the wrong type. Found while investigating a report of `dpkg` failing with "Operation not permitted" creating `/var/lib/dpkg/status-old` on a custom-imported rootfs — proot's hardlink emulation returns exactly that error when asked to link a directory instead of a file. Not yet confirmed as the root cause of that specific report (still waiting on the reporter to check whether `/var/lib/dpkg/status` is a directory on their rootfs), but it's a real correctness gap in the importer either way. Covered by 5 new unit tests.

## v5.66.2

Fixes importing a rootfs from a plain-HTTP LAN mirror (#284).

🌐 **Import a custom rootfs from a self-hosted HTTP mirror** — importing from an `http://` URL on your local network (a home-lab package/rootfs mirror without TLS) failed with "Cleartext HTTP traffic ... not permitted". Android blocks plain HTTP by default, and the declarative allowlist can only name specific domains, not an arbitrary LAN IP. Haven now falls back to a direct download for this one explicit, user-typed URL when that happens — every other network request in the app is unaffected. Verified against a real local HTTP mirror serving a real Alpine rootfs, end to end (download → extract → a working guest shell).

## v5.66.1

USB-drive connections reopen with a tap, and a CI fix.

🔖 **"USB: …" connections reopen with a tap** — a USB-drive connection used to go dead as soon as its little Linux VM stopped (eject, phone sleep, app restart), leaving a bookmark that just failed. Tap it again (with the drive still plugged in) and Haven now reboots the VM and reconnects automatically — no need to go back through "Open USB drive…" each time. If the drive isn't plugged in, Haven tells you to plug it back in instead of failing silently.

🔧 **Fixed a broken CI check** — a set of unit tests hadn't been updated for a recent internal change and were failing to compile, which had started blocking the automated test run on `main`. Fixed; no user-facing change.

## v5.66.0

The "Open USB drive" feature (#287), made faster and more reliable from a round of testing.

💾 **The USB helper Linux is kept, so later opens are quick** — the small on-device Linux that reads your drive is now **set up once and kept**, instead of rebuilt on every open. The **first** open still takes a few minutes (it downloads and installs the helper); every open after that skips straight to booting it — much quicker. A new **"Delete USB helper Linux"** option (**Desktop → Manage**) reclaims the ~280 MB if you want it back (it rebuilds itself, once, next time).

📂 **The drive opens in Files by itself** — when a drive is ready, Haven now switches to **Files** and lands on its contents (under `/mnt`, e.g. `/mnt/sda1`), instead of leaving you to find it.

🔌 **High-speed drives now mount reliably** — the USB/IP layer was reporting **every** exported device as *full-speed* (an old assumption from FIDO keys). A high-speed flash drive imported as full-speed makes the VM mis-read it, so it sometimes wouldn't appear. Haven now reports the drive's **real speed**, and **waits for the drive to actually enumerate** rather than assuming a fixed time — so a slower phone or a bigger/slower drive still mounts.

Drivable over MCP (adds `delete_usb_appliance`; `list_usb_drives` now reports `applianceProvisioned`). Updated guide: [Reading USB drives](https://github.com/GlassHaven/Haven/blob/main/docs/features/usb-drives.md).

## v5.65.0

A new way to read USB drives the phone can't open, a fuller email tool surface, and a USB/IP fix.

💾 **Read USB drives the phone can't open (#287)** — plug in a USB flash drive or SSD and open its files, **even Linux-formatted (ext4/GPT) or other drives Android can't read itself**. Just go to **Desktop → Manage → "Open USB drive…"** — no setting to enable first; the open is a deliberate, read-only action. Haven hands the drive to a small on-device Linux virtual machine (which *does* have the kernel drivers a phone lacks), mounts it **read-only**, and surfaces the files as an ordinary **"USB: …" connection** — so the normal file browser, a terminal into the drive, and the MCP file tools all work unchanged. Because an un-rooted phone has no hardware virtualisation, the VM is emulated and **slow** (it's for pulling files off a drive, not a daily-driver desktop) — a live progress line shows what it's doing while it boots. Drivable over MCP (`open_usb_drive` / `list_usb_drives` / `close_usb_drive`). New guide: [Reading USB drives](https://github.com/GlassHaven/Haven/blob/main/docs/features/usb-drives.md). *Read-only, one drive at a time, no encrypted (LUKS) drives yet; webcams/microphones still can't pass.*

📧 **More email tools for the agent (MCP)** — the IMAP/Gmail mail surface is filled out: `search_mail` (server-side IMAP SEARCH), `save_mail_draft`, `create_mail_folder` / `delete_mail_folder`, and `modify_mail_message` (mark read/unread, flag, move, copy/apply-label, delete). `send_mail` now threads replies correctly (`In-Reply-To`/`References`), `list_mail_messages` paginates and reads Cc, and a dropped IMAP idle socket reconnects instead of erroring. Device-verified on Gmail.

🔑 **USB/IP re-export fix** — exporting a phone USB device over USB/IP (to a remote host *or* the new on-device VM), stopping, and re-exporting within one app session failed with "Address already in use". The server now releases its port cleanly on stop, so re-export works.

## v5.63.0

More reporter-requested local-Linux-desktop control, a bring-your-own-rootfs path, and a security-key fix.

🔗 **Custom mounts (#301)** — **Desktop → Manage → Custom mounts** lets you expose extra Android paths inside a distro's guest, on top of the system mounts. Per-distro, read-write, any path (so a work-profile user can mount `/storage/emulated/9/…`, or share a folder between two distros). Picks up in the interactive shell, desktop sessions, and `run_in_proot`. Also drivable over MCP (`get_custom_binds` / `set_custom_binds`).

📦 **Import a custom rootfs (#284)** — **Desktop → Manage → Import rootfs…** brings your own rootfs tarball (`.tar.gz` or `.tar.xz`) — a proot-distro image, a `docker export`, or a second copy of a distro you already have. It's extracted and registered as a first-class distro (appears in the picker, `set_active_distro`, desktop installs) and used as-is (no packages forced). Also drivable over MCP (`import_distro`).

🧬 **Multiple instances of a distro (#302)** — falls out of the import path: give the import a new id and you get a second, isolated Ubuntu/Debian/… alongside your working one (clean vs. tinkered, per-project, testing). Each instance is a full rootfs.

🔑 **Security keys ignore non-FIDO USB devices** — FIDO2 auth no longer breaks when a USB audio dongle (or any non-FIDO USB device) is attached. Haven now matches only a real CTAPHID interface, so an audio dongle's volume-button HID is ignored, and a USB device that turns out to hold no usable key falls through to your NFC key instead of failing the connection.

## v5.62.0

Three reporter-requested additions for the local Linux desktop and the connect flow.

🔌 **Remap low ports (#300)** — a new toggle in **Desktop → Manage** lets guest services bind privileged ports (below 1024). With it on, a service on port N inside the guest becomes reachable at **N+2000** (e.g. `80` → `2080`), working around Android blocking the app from binding low ports directly. Off by default; it affects every privileged port, including a guest sshd.

🗂️ **Share device storage toggle (#301)** — also in **Desktop → Manage**, and on by default. Turn it off to stop a local session mounting your shared storage (`/storage` and `/sdcard`) into the guest, keeping your photos and downloads hidden from the local Linux environment.

🔗 **`haven://connect` deep link (#305)** — a new link to launch a connection, e.g. `haven://connect?host=<h>&user=<u>&port=<p>&transport=mosh&session=<s>`. If it matches one saved connection it asks for confirmation, then connects and attaches the named session; otherwise it opens the New Connection form pre-filled. Nothing is connected or saved without a tap (links carry no credentials). Useful for a self-hosted dashboard that drops you straight into a host or tmux session in one tap.

## v5.61.1

Fixes and refinements to the SPICE viewer and desktop gestures, from the first round of testing.

🎨 **SPICE colours corrected** — red and blue were swapped on-device; SPICE frames now render with correct colours. (Known issue still under investigation: colours can briefly flip during video streaming.)

👌 **Two-finger desktop gestures** — viewport control now lives on two fingers across SPICE, RDP and VNC: pinch to zoom, drag to pan the view **or** scroll the remote (toggle in the viewer toolbar), and a two-finger tap for a middle click. The previous three-finger gesture didn't work on OnePlus/OxygenOS, which intercepts three-finger touches system-wide before they reach the app.

🔑 **Security-key SSH tunnels** — a SPICE, VNC, RDP or SMB connection tunnelled through a jump host set to **"Any hardware key"** now fires the FIDO touch prompt instead of falling back to a password prompt.

⌨️ **Standard keyboard (#298)** — characters composed by an IME / gesture typing now flush to the shell when you press Enter.

The SPICE decoder is now developed in its own repository — [GlassOnTin/spice-kotlin](https://github.com/GlassOnTin/spice-kotlin) (AGPL-3.0) — and pulled into Haven as a submodule.

## v5.61.0

🖥️ **SPICE remote desktop (#286)** — a native SPICE client for QEMU/KVM and libvirt VMs, alongside the existing VNC and RDP viewers. The display channel decodes the SPICE image codecs (raw, **LZ**, **GLZ**, **ZLIB-GLZ**, and **QUIC**) plus the image cache, server draw operations, hardware-cursor shape/position, and multiple display surfaces. Input covers keyboard, absolute pointer, mouse buttons and the scroll wheel; the viewer shares the VNC/RDP gestures (two-finger pinch-zoom and pan). SSH tunnelling is supported. Add SPICE connections in the Connections tab or via the agent (MCP). Decoding is verified pixel-correct against QEMU and Windows Server 2025 guests.

🔑 **"Any hardware key" authentication** — a new authentication method that lets a connection authenticate with **any** enrolled FIDO2/security key (touch whichever one is present), instead of pinning to a single key. Edit Connection → Authentication methods → add **Any hardware key (FIDO)**.

🔒 **Listing several keys now requires _all_ of them** — adding more than one key to a connection's authentication methods now means "present every listed key" (AND), not "any one of them". Use **Any hardware key** for the either-of behaviour. (A true "must present both" challenge also depends on the server's `AuthenticationMethods publickey,publickey`.)

Also: the FIDO security-key path is now honoured on **jump hosts** (`-J`); a heads-up notification appears while a connect waits on a security-key touch; and a dark-theme readability sweep across the VNC/RDP/SPICE viewer toolbars, SSH key names, and a couple of black-on-dark text spots.

## v5.60.7

Two terminal fixes.

**Standard keyboard mode (#298):** a toolbar Ctrl/Alt tapped before a typed character could get stuck, so Ctrl+D didn't work and Enter was sent as Ctrl+Enter (showing up as garbage like `^[[13;5u`, breaking zsh's first-run wizard). Control combos now reach the shell immediately and the modifier is consumed. Secure mode (the default) was never affected.

**Local proot shell (#299):** bash/zsh process substitution — `diff <(cmd) <(cmd)` and `echo <(cmd)` — failed with "write error: Broken pipe". Fixed `/dev/fd` handling in the bundled proot.

## v5.60.6

🔑 **Security-key SSH reconnect no longer crashes** — a FIDO2/YubiKey (SK) SSH profile that re-authenticated after a dropped connection could crash with a `NullPointerException`: the auto-reconnect path rebuilt the SSH client without carrying over the security-key authenticator. Reconnect now re-authenticates correctly. As a safety net, any other connect path missing the authenticator now fails with a clear, diagnosable error instead of a bare crash.

## v5.60.5

🔎 **Local shell exits are now diagnosable (#294)** — a local Linux (proot) shell that exits immediately, e.g. a session manager like tmux/zellij that won't start, now records its exit code and last output in the connection log (Settings → View connection log) instead of vanishing without a trace.

**For agents/MCP:** `set_preference` / `get_preference` gain `connection_logging_enabled`, so connection logging can be toggled over MCP to diagnose a failing connection (enable → reproduce → `get_connection_log`).

## v5.60.4

🪟 **Terminal background transparency** — a new background-opacity setting (global, with a per-connection override). Set it below 100% and your device wallpaper shows through the terminal and every other Haven screen instead of a solid background.

🔐 **Fix #296** — post-quantum SSH key exchange (ML-KEM / `mlkem768x25519-sha256`) stopped working after the previous update's jsch bump, so connections to servers that require PQ KEX failed with "Algorithm negotiation fail". Restored by updating the bundled cryptography library (BouncyCastle → 1.84).

## v5.60.3

☁️ **Fix #295** — the rclone cloud-remote editor no longer pre-fills option fields with a bogus `[]` default, and **Save** is now gated on running **Configure** first, so a remote can't be saved half-configured.

## v5.60.2

Cleanup of the MCP / agent settings screen.

## v5.60.1

🔑 **Security-key SSH + a new multiplexer tab no longer hangs** — opening a second tmux/screen session on a FIDO2/YubiKey (SK) profile re-dialed and re-authenticated instead of reusing the live connection, which crashed (NPE) and then hung because the touch prompt never surfaced on the Terminal screen. The new tab now reuses the already-authenticated connection (no second touch), and the FIDO touch/PIN prompt is shown on the Terminal screen when a connect does need it.

⌨️ The extra keyboard rows now stay visible in fullscreen.

## v5.60.0

🪟 **tmux/screen session restore over SSH (#290)** — two fixes for profiles that attach to a multiplexer:

- The terminal emulator is now created at connect time, so a multiplexer's startup probes (DA2 / XTVERSION) are answered live instead of leaking escape sequences like `0c)\` onto your prompt.
- A remembered key passphrase is now stored against the key, not the host — so it's correctly reused on the session-picker path instead of being dropped.

**For agents/MCP:** the tmux/screen session picker can be observed and answered over MCP, and `create_connection` accepts a `sessionManager` field.
