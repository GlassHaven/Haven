---
layout: default
title: Terminal
---

# Terminal

Haven's terminal runs multi-tab VT100/xterm sessions over SSH, [Mosh](https://mosh.org), [Eternal Terminal](https://eternalterminal.dev) (ET), Telnet, on-device Linux ([PRoot](local-linux.md) and [UML](uml-guest.md)), [Reticulum `rnsh`](reticulum.md), and hardware serial ports. Mosh and Eternal Terminal are implemented natively in Kotlin, so roaming UDP and persistent TCP sessions work without installing external helper packages on the phone.

## Sessions, multiplexers, and viewport controls

- **Multiplexer auto-attach & session restore:** Profiles can auto-attach to `tmux`, `zellij`, `screen`, `byobu`, `psmux`, `rmux`, or `Herdr` on POSIX login shells and offer to reopen your previous tabs on launch. (Note: multiplexer wrappers expect a POSIX login shell and do not run when connecting to a Windows OpenSSH server defaulted to `cmd.exe` or PowerShell.)
- **Smart keyboard resize (`Settings -> Terminal -> Resize terminal for keyboard`):** Defaults to **Auto**. Full-screen alternate-screen TUIs (`vim`, `htop`, `less`, and split or TUI panes inside `tmux`/`byobu`) automatically resize above the soft keyboard so bottom status bars stay visible, while plain primary-screen shells keep their full row height without reflowing scrollback. When un-reflowed, drag with one or two fingers to pan down to keyboard-covered rows; typing snaps the view back to the cursor.
- **TUI mouse support:** Tap and scroll inside mouse-aware terminal apps (`tmux`, `htop`, `mc`, `nvim`). Enable **Settings -> Terminal -> One-finger mouse drag in apps** if you want single-finger swipes to send mouse drag events to TUIs instead of scrolling terminal history.
- **Selection, wrapped URLs, and OSC 133:** Long-press to select text across soft-wrapped lines, copy output, or tap underlined URLs (including multi-line wrapped links inside narrow TUI panes). On shells emitting OSC 133 prompt markers, one tap copies the last command's output.

## Keyboard toolbar, fonts, and custom color schemes

- **Configurable keyboard toolbar:** Customize two toolbar rows above the soft keyboard with `Esc`, `Tab`, `Ctrl`, `Alt`, `AltGr`, `Space` (`␣`, supporting `Ctrl+Space` / `NUL`), an `Fn` key that opens a latched `F1`–`F12` grid, arrows, navigation keys (`Home`, `End`, `PgUp`, `PgDn`, `Insert`, `Delete`), and custom macro buttons (`Ctrl+C`, `Ctrl+D`, `Ctrl+Z`, or arbitrary text/control sequences). One-tap sticky `Ctrl` and `Alt` clear automatically after the next key; double-tap locks them.
- **Bundled Nerd Font & custom fonts:** Ships with **Hack Nerd Font Mono** so Powerline, Devicons, and Nerd Font prompt glyphs render without extra setup, plus support for downloading or importing custom monospace `.ttf`/`.otf` fonts and terminal background transparency.
- **Custom 16-color themes:** Pick from built-in dark and light palettes, pair separate light/dark schemes to follow the system theme, or open the color-scheme editor under **Settings -> Terminal** to clone any palette and edit background, foreground, and all 16 normal and bright ANSI colors via HSB sliders or `#RRGGBB` hex codes with a live terminal preview. Schemes can also be overridden per connection profile.

## Desktop terminal peering (Mutiny)

Under **Settings -> AI agent (MCP) -> Pair Mutiny desktop**, you can pair Haven with a desktop running the Mutiny terminal multiplexer over an SSH port forward or a Haven userspace tunnel. Once paired, Haven can browse the desktop's live session tree, attach to and mirror desktop terminal panes in phone tabs, or hand off an active mobile session to your desktop.

## Serial consoles (Bluetooth, BLE, USB)

Serial adapters use the same connection profiles, tabs, themes, and keyboard toolbars as SSH:

- **USB serial (OTG):** Plug in an Arduino, ESP32, 3D-printer board, router console cable, or USB-TTL adapter (`CDC-ACM`, `FTDI`, `CP21xx`, `CH34x`, `Prolific`). Select the device `vendor:product` ID, baud rate, and framing (default `8N1`, no flow control). Haven asserts DTR and RTS on open so boards waiting on `while (!Serial)` begin streaming immediately.
- **Bluetooth Classic serial (SPP / RFCOMM):** Pair a Bluetooth-to-serial adapter in Android's system Bluetooth settings first, then create a Bluetooth serial profile in Haven and pick its MAC address.
- **Bluetooth Low Energy serial (GATT UART):** Connect to BLE UART peripherals (such as Nordic UART Service / nRF boards or HM-10 modules) directly from Haven without pairing in Android settings. Tap **Scan** in the profile editor to auto-detect the UART service, or enter custom service and characteristic UUIDs.

## Serial-to-TCP bridge

Any open USB, Bluetooth Classic, or BLE serial tab can be exposed as a raw TCP port on the phone's `127.0.0.1` loopback interface while keeping the local terminal tab interactive. Combined with an SSH `-R` remote port forward or a [userspace tunnel](connections.md), a remote workstation or script can talk directly to hardware plugged into your phone.

The bridge is controlled via Haven's [MCP agent tools](../mcp-tools.md): `bridge_serial_to_tcp` binds a loopback port, `list_serial_bridges` inspects active bridges, and `stop_serial_bridge` closes the listener.

## OSC escape sequences

Programs running inside a terminal session can interact with Haven using standard xterm/VT OSC sequences:

| OSC | Action | Example |
| --- | --- | --- |
| `7` | Report current working directory (pre-fills the Send-a-file picker on SFTP-backed SSH sessions) | `printf '\e]7;file:///home/user/project\a'` |
| `8` | Clickable inline hyperlinks | `printf '\e]8;;https://example.com\aOpen link\e]8;;\a'` |
| `9` | Post an alert notification when Haven is in the background | `printf '\e]9;Build finished\a'` |
| `52` | Write base64-encoded text to the Android clipboard | `printf '\e]52;c;%s\a' "$(printf 'hello' \| base64)"` |
| `133` | Shell prompt/command/output boundaries for one-tap output copy | Standard FinalTerm/shell-integration markers |
| `777` | Titled background notification | `printf '\e]777;notify;CI;All checks passed\a'` |

---

[← All features](../FEATURES.md)
