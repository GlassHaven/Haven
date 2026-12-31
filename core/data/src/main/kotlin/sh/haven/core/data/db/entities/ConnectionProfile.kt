package sh.haven.core.data.db.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.PrimaryKey
import java.util.UUID

@Entity(tableName = "connection_profiles")
data class ConnectionProfile @Ignore constructor(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val sshPassword: String? = null,
    val authType: AuthType = AuthType.PASSWORD,
    val keyId: String? = null,
    /**
     * Ordered list of auth methods to attempt in a single connect, encoded
     * one-per-token (newline-separated): `PASSWORD`, `KEY:<keyId>`, or
     * `KEYBOARD_INTERACTIVE`. Empty string = "derive from the legacy
     * [authType]/[keyId] fields" (pre-#166 profiles, before the 55→56
     * migration backfills them). Lets a profile satisfy multi-factor SSH
     * chains like `publickey,password` (#166). Parse via [authMethodSpecs].
     */
    @ColumnInfo(defaultValue = "")
    val authMethods: String = "",
    /**
     * When true, a TOTP auth element shows the keyboard-interactive dialog
     * with the generated code pre-filled for one-tap confirm/edit instead
     * of auto-submitting it (#178). Default false = auto-submit.
     */
    @ColumnInfo(defaultValue = "0")
    val totpConfirmBeforeSend: Boolean = false,
    /**
     * When true, this connection authenticates with password (and
     * keyboard-interactive) only — saved SSH keys in the keystore are never
     * offered to the server, even when no password is stored. Lets a profile
     * target a password-only server without the auto-key-offer suppressing the
     * password prompt (#121). Default false = keys are auto-offered as before.
     */
    @ColumnInfo(defaultValue = "0")
    val ignoreSavedKeys: Boolean = false,
    val colorTag: Int = 0,
    val lastConnected: Long? = null,
    val sortOrder: Int = 0,
    val connectionType: String = "SSH",
    /**
     * For SAF "local folder" profiles (#415, `connectionType == "SAF"`): the
     * persisted `DocumentsProvider` tree Uri the user granted via
     * `OpenDocumentTree`. Null for every other type. The grant itself is held
     * by `takePersistableUriPermission`; this only records which tree the
     * profile browses so [SafFileBackend] can be rebuilt after a restart.
     */
    val safTreeUri: String? = null,
    val destinationHash: String? = null,
    val reticulumHost: String = "127.0.0.1",
    val reticulumPort: Int = 37428,
    val jumpProfileId: String? = null,
    val sshOptions: String? = null,
    val vncPort: Int? = null,
    val vncUsername: String? = null,
    val vncPassword: String? = null,
    val vncSshForward: Boolean = true,
    val vncSshProfileId: String? = null,
    /**
     * VNC pixel format negotiated with the server. One of "BPP_24_TRUE"
     * (default), "BPP_16_TRUE", "BPP_8_TRUE", or "BPP_8_INDEXED". Lower
     * depths use less bandwidth on slow links — RealVNC uses 8-bit
     * indexed for mobile data, which is what users on 3 Mbps paths
     * need to make Haven usable (Nesos-ita, #107).
     */
    val vncColorDepth: String = "BPP_24_TRUE",
    val sessionManager: String? = null,
    val useMosh: Boolean = false,
    val useEternalTerminal: Boolean = false,
    val etPort: Int = 2022,
    val rdpPort: Int = 3389,
    val rdpUsername: String? = null,
    val rdpDomain: String? = null,
    val rdpPassword: String? = null,
    val rdpSshForward: Boolean = false,
    val rdpSshProfileId: String? = null,
    /**
     * Request Network Level Authentication (CredSSP) during the RDP
     * handshake. Default true. Turn off to force SSL-only security —
     * needed for some servers where ironrdp's CredSSP doesn't interop
     * (seen with Windows Server 2025 Datacenter on #109). The server
     * must have "Require Network Level Authentication" disabled for
     * SSL-only mode to connect.
     */
    val rdpUseNla: Boolean = true,
    /**
     * #920: use Kerberos authentication inside CredSSP / NLA (SPNEGO).
     * Requires `rdpUseNla = true` and a hostname/FQDN target so the
     * `TERMSRV/<hostname>` SPN can be built. Off by default.
     */
    @ColumnInfo(defaultValue = "0")
    val rdpUseKerberos: Boolean = false,
    /**
     * #920: optional manual KDC server (`host`, `host:port`, or `tcp://host:88`).
     * When null/blank and `rdpUseKerberos` is true, Haven discovers the KDC via
     * `_kerberos._tcp.<realm>` DNS SRV records on the active network.
     */
    @ColumnInfo(defaultValue = "NULL")
    val rdpKdcUrl: String? = null,
    /**
     * RDP colour depth in bits per pixel. Default 32 — required by
     * Windows when the EGFX `SUPPORT_DYN_VC_GFX_PROTOCOL` early-cap
     * flag is set (v5.24.69+). 16 worked against every server type
     * before EGFX, but Windows now TCP-FINs the connection mid-MCS
     * if the legacy color_depth in the GCC core data is `Bpp8`.
     *
     * Empirical matrix as of v5.24.69:
     *   16: Windows ✗ (server TCP-FIN after MCS Connect with EGFX
     *        flag set), xrdp ✓
     *   24: Windows ✗ (server resets connection), xrdp ✓
     *   32: Windows ✓ (EGFX path), xrdp untested visually under
     *        the patched ironrdp — pre-EGFX matrix said xrdp ✗
     *        (custom RLE).
     *
     * Migration 40_41 auto-bumps existing 16-valued profiles to 32
     * iff `rdpUseNla = 1`, since NLA-on strongly correlates with
     * Windows-class servers. Profiles with NLA off keep 16, since
     * those tend to be xrdp / Linux-RDP setups.
     */
    val rdpColorDepth: Int = 32,
    /**
     * #890: negotiate MS-RDPECLIP (`cliprdr`) two-way clipboard sync for this
     * RDP connection. Off by default so untrusted servers cannot read or write
     * the device clipboard without explicit per-connection opt-in
     * (security-review #15).
     */
    val rdpClipboard: Boolean = false,
    /**
     * #890: RDP sound playback routing: `"PLAY_ON_DEVICE"` (default, streams
     * via `RDPSND` / `AUDIO_PLAYBACK_DVC`), `"PLAY_ON_SERVER"`
     * (`INFO_REMOTECONSOLEAUDIO`), or `"DISABLED"` (`INFO_NOAUDIOPLAYBACK`).
     */
    val rdpAudioMode: String = "PLAY_ON_DEVICE",
    /**
     * #890: optional persisted SAF tree URI (`OpenDocumentTree`) exposed to the
     * remote PC as a redirected folder over `MS-RDPEFS` (`rdpdr`). Null keeps
     * drive redirection off by default.
     */
    val rdpSharedFolderUri: String? = null,
    /**
     * #890: negotiate `Microsoft::Windows::RDS::Location` (`MS-RDPEL`) and
     * forward GNSS/network location fixes to this RDP host. Off by default.
     */
    val rdpLocation: Boolean = false,
    /**
     * #890: negotiate `RDCamera_Device_Enumerator` (`MS-RDPECAM`) and expose
     * device cameras to this RDP host. Off by default.
     */
    val rdpCamera: Boolean = false,
    /**
     * #890: negotiate `AUDIO_INPUT` (`MS-RDPEAI`) and redirect device microphone
     * audio to this RDP host. Off by default.
     */
    val rdpMicrophone: Boolean = false,
    // SPICE-specific fields (#286). SPICE auth is a single ticket/password (no
    // username/domain); the framebuffer is always 32bpp so there's no color-depth knob.
    val spicePort: Int? = null,
    val spicePassword: String? = null,
    val spiceSshForward: Boolean = false,
    val spiceSshProfileId: String? = null,
    /**
     * #607: preferred SPICE still-image compression mode sent via
     * `SPICE_MSGC_DISPLAY_PREFERRED_COMPRESSION` (`"AUTO"`, `"LZ4"`, `"AUTO_LZ"`,
     * `"AUTO_GLZ"`, `"QUIC"`, `"GLZ"`, `"LZ"`, or `"OFF"`). Default `"AUTO"`.
     */
    @ColumnInfo(defaultValue = "'AUTO'")
    val spiceCompression: String = "AUTO",
    /**
     * #606: optional per-profile keyboard layout override (BCP-47 tag such as
     * `"es-ES"`, `"en-US"`, `"de-DE"`, `"fr-FR"`). Null uses the device locale.
     * On RDP this sets both the Client Core Data KLID announcement and client-side
     * character-to-scancode synthesis; on SPICE (which has no layout announcement
     * PDU) this maps typed characters to the guest VM's configured keyboard layout.
     */
    val keyboardLayout: String? = null,
    // GLKVM (PiKVM kvmd fork, #GLKVM). Auth is web-UI user + password; TLS is
    // TOFU-pinned via the shared known_tls_certs store so no cert column exists.
    val glkvmPort: Int? = null,
    val glkvmPassword: String? = null,
    // Target machine's OS keyboard layout the layout table types against ("uk"/"us").
    val glkvmTargetLayout: String? = null,
    val glkvmSshForward: Boolean = false,
    val glkvmSshProfileId: String? = null,
    /**
     * GLKVM mouse mode: `"AUTO"` (follow the device's active mouse output),
     * `"ABSOLUTE"` or `"RELATIVE"` (switch to it on connect when the device
     * offers both). Null = Auto; see [resolvedGlkvmMouseMode].
     */
    val glkvmMouseMode: String? = null,
    val smbPort: Int = 445,
    val smbShare: String? = null,
    val smbDomain: String? = null,
    val smbPassword: String? = null,
    val smbSshForward: Boolean = false,
    val smbSshProfileId: String? = null,
    val proxyType: String? = null,       // "SOCKS5", "SOCKS4", "HTTP", or null (none)
    val proxyHost: String? = null,
    val proxyPort: Int = 1080,
    /** Proxy username when the SOCKS5/SOCKS4/HTTP proxy requires authentication (#227). null = no proxy auth. */
    val proxyUser: String? = null,
    /** Proxy password for SOCKS5 (RFC 1929) / HTTP-CONNECT Basic auth (#227). Ignored for SOCKS4 (userid only). */
    val proxyPassword: String? = null,
    val groupId: String? = null,
    /**
     * Reusable credential bundle for SSH-family connects (#360). Semantics:
     * null = inherit the group's [ConnectionGroup.identityId] when set;
     * [SshIdentity.NONE_ID] = explicitly use this profile's inline
     * credentials even inside a group with an identity; any other value =
     * that [SshIdentity]. Resolved at connect time by
     * `SshIdentityRepository.applyTo` — the inline fields below are left
     * untouched at rest.
     */
    val identityId: String? = null,
    /** Last session manager session name used (for group launch restore). */
    val lastSessionName: String? = null,
    /** Disable alternate screen buffer (DECSET 1049) so scrollback works in screen/vim. */
    val disableAltScreen: Boolean = false,
    /** rclone remote name (e.g. "gdrive"). */
    val rcloneRemoteName: String? = null,
    /** rclone provider type (e.g. "drive", "s3", "dropbox"). */
    val rcloneProvider: String? = null,
    /**
     * Embedded email (#EMAIL). Currently `"imap"` (JVM Jakarta Mail). Only
     * meaningful when [connectionType] == "EMAIL".
     */
    val emailProvider: String? = null,
    /** IMAP server hostname. */
    val emailServer: String? = null,
    /**
     * SMTP submission host. Null = reuse [emailServer] (self-hosted where IMAP
     * and SMTP share a host). Real providers split them — e.g. Gmail is
     * imap.gmail.com / smtp.gmail.com — so a send must target this.
     */
    val emailSmtpServer: String? = null,
    /** IMAP port. Default 993 (implicit TLS). */
    val emailPort: Int = 993,
    /** SMTP submission port. Default 465 (implicit TLS). */
    val emailSmtpPort: Int = 465,
    /** Use implicit TLS for IMAP/SMTP. Default true. */
    val emailTls: Boolean = true,
    /** Account username / email address. */
    val emailUsername: String? = null,
    /** IMAP/SMTP password or app password. Encrypted at rest. */
    val emailPassword: String? = null,
    /**
     * Legacy column retained for Room schema and backup compatibility; unused
     * since Proton Mail support was removed.
     */
    val emailMailboxPassword: String? = null,
    /**
     * Ordered email auth methods (mirrors [authMethods]). Empty = derive from [emailProvider].
     */
    @ColumnInfo(defaultValue = "")
    val emailAuthMethods: String = "",
    /**
     * OPENAI (`connectionType == "OPENAI"`): optional path prefix prepended
     * before the versioned paths, e.g. `/api` for a server that serves
     * `<prefix>/v1/models` rather than bare `/v1/models`. Null/empty = no
     * prefix. The base URL itself reuses the [host]/[port] columns.
     */
    val openaiPathPrefix: String? = null,
    /**
     * OPENAI: API key sent as the `Authorization: Bearer` header. Null/empty
     * for keyless local servers (e.g. llama-server). Encrypted at rest.
     */
    val openaiApiKey: String? = null,
    /**
     * OPENAI: optional default system prompt prepended to chat sessions and
     * one-shot `openai_chat` calls when the caller has not supplied its own
     * system message. Null/blank = none (endpoint template default).
     */
    val openaiSystemPrompt: String? = null,
    /**
     * OPENAI: personal memory vault policy for this AI profile ("OFF" / null,
     * "AUTO_NOTICE", "ASK", or "READ_ONLY"). Vault entries live in `chat_memories`
     * isolated by [id] so memories never cross between local and cloud profiles.
     */
    val openaiMemoryMode: String? = null,
    /**
     * OPENAI: when true, reading, injecting, or editing this profile's personal
     * memory vault requires an active `BiometricGate` unlock.
     */
    val openaiMemoryBiometricLock: Boolean = false,
    /**
     * OPENAI: which wire protocol the endpoint speaks. Null/empty = OPENAI
     * (OpenAI-compatible `/v1/chat/completions`). Other values: OLLAMA
     * (Ollama's native /api), ANTHROPIC (Messages API), GEMINI
     * (generativelanguage). See `AiProtocol` in :core:openai — kept as a raw
     * string here because :core:data does not depend on that module.
     */
    val aiProtocol: String? = null,
    /**
     * OPENAI: which carrier a routed endpoint's HTTP rides. "SSH" = local
     * forward through the carrier's live SSH session, "RETICULUM" = mesh
     * bridge to the endpoint host:port. Null = direct dial (the common
     * case). One (type, carrier) pair, so a profile can never store two
     * carriers — the mutual exclusion the Route-through picker and the
     * desktop flag+id pairs get from the editor.
     */
    val aiRouteType: String? = null,
    /** Carrier profile id for [aiRouteType]; null when unrouted. */
    val aiRouteProfileId: String? = null,
    /** Use native Android shell instead of PRoot for local connections. */
    val useAndroidShell: Boolean = false,
    /**
     * Explicit shell backend for `LOCAL` profiles (#837): `"PROOT"`,
     * `"ANDROID_SHELL"`, or `"SHIZUKU"`. Null on pre-#837 rows, which fall
     * back to [useAndroidShell] via [resolvedLocalShellMode].
     */
    val localShellMode: String? = null,
    /**
     * Opt-in `su` elevation for `ANDROID_SHELL` `LOCAL` profiles (#894).
     * Off by default so regular Android shells never invoke `su`.
     */
    @ColumnInfo(defaultValue = "0")
    val localShellRoot: Boolean = false,
    /**
     * Optional initial working directory for `ANDROID_SHELL` `LOCAL` profiles
     * (#894), e.g. `"/"` or `"/sdcard"`. Null/blank keeps the app-private
     * `filesDir` default.
     */
    val localWorkingDir: String? = null,
    /**
     * Opt-in colorized `mksh` prompt for `ANDROID_SHELL` `LOCAL` profiles (#897).
     * Off by default so existing profiles retain Android's `/system/etc/mkshrc` prompt.
     */
    @ColumnInfo(defaultValue = "0")
    val localColorPrompt: Boolean = false,
    /**
     * Optional custom `PS1` prompt override for `ANDROID_SHELL` `LOCAL` profiles (#897).
     * Null/blank uses either the colorized prompt (when [localColorPrompt] is true) or
     * `/system/etc/mkshrc`.
     */
    val localCustomPs1: String? = null,
    /**
     * Optional custom shell executable path or name for `ANDROID_SHELL` `LOCAL` profiles
     * (#897), e.g. `"/data/adb/ksu/bin/zsh"` or `"/data/local/tmp/zsh"`. Null/blank keeps
     * `"/system/bin/sh"`.
     */
    val localShellCommand: String? = null,
    /**
     * For LOCAL profiles: open the proot shell directly in this distro
     * (e.g. `debian-bookworm`, `alpine-3.21`) instead of the global active
     * distro. Null = follow the active distro (the original behaviour, so
     * existing profiles are unchanged). Ignored unless
     * [resolvedLocalShellMode] is [LocalShellMode.PROOT]. Each distro has its
     * own rootfs, so distinct profiles can run different OSes side by side.
     */
    val prootDistroId: String? = null,
    /** Custom mosh-server command (overrides the default `mosh-server new -s -c 256 -l LANG=en_US.UTF-8`). */
    val moshServerCommand: String? = null,
    /** Enable SSH agent forwarding (OpenSSH `ForwardAgent`) — exposes non-encrypted stored SSH keys to the remote session. */
    val forwardAgent: Boolean = false,
    /**
     * Address-family preference for hostname resolution (#137).
     *  - "AUTO": dual-stack, system resolver picks (default).
     *  - "IPV4_ONLY": skip AAAA records, dial first A.
     *  - "IPV6_ONLY": skip A records, dial first AAAA.
     * Per-connection — networks with broken IPv4 vs broken IPv6 are
     * both real cases (pannal, #137 thread).
     */
    val addressFamily: String = "AUTO",
    /**
     * Local address to bind the outgoing SSH socket to — ssh -b (#636).
     * Literal IP preferred; a hostname is resolved first. Direct
     * connections only — with a proxy or jump host the engines refuse the
     * connect rather than binding the wrong hop. Null lets the system pick.
     */
    val bindAddress: String? = null,
    /** IFAC network name for Reticulum gateway isolation (maps to ifacNetname). */
    val reticulumNetworkName: String? = null,
    /** IFAC passphrase for Reticulum gateway isolation (maps to ifacNetkey). */
    val reticulumPassphrase: String? = null,
    /** Command to send automatically after SSH login (e.g. "cd /app && clear"). */
    val postLoginCommand: String? = null,
    /**
     * Per-connection replacement for the session-manager command template (#731).
     * The built-in tmux/zellij/screen templates are POSIX shell
     * (`exec sh -c '...'`), which a Windows OpenSSH server (cmd/PowerShell)
     * cannot parse — the line errors and the session silently drops to a plain
     * login shell. This field carries a host-specific command (e.g.
     * `wsl -e sh -c "tmux new-session -A -s {name}"`) for one profile while
     * Linux profiles keep the built-in template. `{name}` is substituted with
     * the sanitized session name. When set it wins over the global
     * session-command override (Settings → Session persistence); null falls
     * through to the global override, then the built-in template.
     */
    val sessionCommandOverride: String? = null,
    /** When true, post-login command runs before the session manager (default); when false, runs inside it. */
    val postLoginBeforeSessionManager: Boolean = true,
    /**
     * Command requested when the SSH channel is opened. Unlike [postLoginCommand],
     * this uses SSH's exec request instead of typing into an interactive shell,
     * so login-shell hooks such as `.bashrc` are not involved. Null keeps the
     * historical interactive shell behaviour.
     */
    val remoteCommand: String? = null,
    /**
     * Request a PTY for [remoteCommand]. Default true because interactive
     * programs such as tmux require one; ignored when [remoteCommand] is null.
     */
    @ColumnInfo(defaultValue = "1")
    val requestPty: Boolean = true,
    /**
     * USB/IP auto-forward: the VID:PID (e.g. "1050:0406") of a phone-attached
     * USB device to export over usbip when this SSH profile connects. Null = off.
     * Stored as VID:PID (not the volatile /dev/bus/usb path) so it survives a
     * replug; resolved to the current device at connect time. On connect Haven
     * opens the device, starts the userspace usbip server on loopback, adds a
     * remote forward for port 3240, and best-effort runs `usbip attach` on the
     * remote so the device appears there as a real node (e.g. a YubiKey for
     * `ssh-keygen -t ed25519-sk`, touch on the phone). SSH-only.
     */
    val usbForwardVidPid: String? = null,
    /**
     * Preferred file-transfer transport for SSH profiles. "AUTO" (default)
     * tries SFTP and falls back to legacy SCP when the sftp-server subsystem
     * is unavailable; "SFTP" forces SFTP; "SCP" forces legacy scp -t/-f.
     * Ignored for non-SSH profiles.
     */
    val fileTransport: String = "AUTO",
    /**
     * Optional id of a [TunnelConfig] to route this profile's connection
     * through (per-app WireGuard / Tailscale — see #102). Null means
     * "connect directly via the system network".
     */
    val tunnelConfigId: String? = null,
    /**
     * Per-profile terminal colour-scheme override (#144). Null = inherit
     * the user's global preference. Non-null = a `TerminalScheme.key`: a
     * built-in scheme's name (e.g. "DRACULA", "NORD") or the key of a scheme
     * the user made. Lets users distinguish servers at a
     * glance instead of relying on the tab-colour dot alone. Unknown
     * names fall back to inherit so an old client reading a future
     * scheme doesn't error.
     */
    val terminalColorScheme: String? = null,
    /**
     * Per-profile terminal background opacity (0.0 = fully transparent,
     * 1.0 = opaque). Null = inherit the global preference. When the
     * effective value is below 1, the terminal renders over the device
     * wallpaper (see TerminalScreen's window FLAG_SHOW_WALLPAPER toggle).
     */
    val terminalBackgroundOpacity: Float? = null,
    /**
     * Per-profile auto-reconnect controls (#150). Today the SSH session
     * manager auto-reconnects unconditionally on transport drop with a
     * hard-coded 5-attempt cap. These three columns expose that policy
     * to users:
     *
     *  - [autoReconnect] gates the on-disconnect retry loop. Default
     *    true preserves existing behaviour.
     *  - [reconnectMaxAttempts] caps the loop. 0 means unlimited —
     *    useful for tunnel-only profiles holding port forwards alive.
     *  - [reconnectOnNetworkChange] gates the NetworkMonitor-driven
     *    "WiFi/cellular flip → reconnect" path independently. Some
     *    users want on-disconnect reconnect but not the network-flip
     *    one (and vice versa).
     */
    val autoReconnect: Boolean = true,
    val reconnectMaxAttempts: Int = 5,
    val reconnectOnNetworkChange: Boolean = true,
    /**
     * Tunnel-only mode (#150 Phase B). When true, a connect to this
     * profile brings up the SSH transport and registers the
     * configured port-forward rules but DOES NOT allocate a PTY or
     * open a terminal tab. The session lives in the background
     * carrying just the forwards — equivalent to `ssh -N -L … host`.
     *
     * Defaults to false so existing profiles keep their interactive
     * behaviour. Compose with autoReconnect + maxAttempts=0 to get
     * autossh-style indefinite-keepalive port forwards.
     *
     * Only meaningful for SSH-family profiles. Ignored on
     * VNC/RDP/SMB/RCLONE/RETICULUM/LOCAL.
     */
    val tunnelOnly: Boolean = false,
    /**
     * Whether the MCP agent may operate on this connection. When false, agent tools
     * that target this profile are refused, and the per-row MCP indicator shows a
     * disabled state. Default true (current behaviour). Toggled from the Connections
     * row's MCP icon.
     */
    val mcpEnabled: Boolean = true,
    /**
     * Optional port-knock sequence sent before the real socket open.
     * Format: whitespace- or comma-separated `port[/proto]` tokens, e.g.
     * `"7000 8000 9000"` (all TCP) or `"7000/tcp 8000/udp 9000/tcp"`.
     * Empty / null = knocking disabled. Parsed by `KnockSequence.parse`.
     * Only meaningful for protocols with a remote TCP host (SSH, Mosh,
     * ET, VNC, RDP, SMB) — ignored for LOCAL/RCLONE/RETICULUM.
     */
    val portKnockSequence: String? = null,
    /**
     * Delay between knock packets, in milliseconds. Matches `knockd`'s
     * default `seq_timeout` window — too short and the firewall may
     * mis-order the packets; too long and `seq_timeout` expires.
     */
    val portKnockDelayMs: Int = 100,
    /**
     * fwknop Single Packet Authorization (#156) — the cryptographic
     * alternative to port knocking. When [spaKey] and [spaAccessSpec] are
     * both set, Haven sends one AES-encrypted, HMAC-authenticated UDP packet
     * before the real connect (same `preConnect` hook as the knock). Parsed
     * by `SpaConfig.parse`; empty [spaKey]/[spaAccessSpec] = SPA disabled.
     *
     * [spaKey] is the Rijndael/AES key (encrypted at rest like passwords).
     */
    val spaKey: String? = null,
    /** When true, [spaKey] is base64 (fwknop `--key-base64-rijndael`); else a passphrase. */
    val spaKeyBase64: Boolean = false,
    /** Optional HMAC-SHA256 key (encrypt-then-MAC). Empty/null = legacy no-HMAC mode. Encrypted at rest. */
    val spaHmacKey: String? = null,
    /** When true, [spaHmacKey] is base64 (fwknop `--key-base64-hmac`); else a passphrase. */
    val spaHmacKeyBase64: Boolean = false,
    /** Access request after the allow-IP: `proto/port` token(s), e.g. `"tcp/22"`. */
    val spaAccessSpec: String? = null,
    /** Allow-IP strategy: `SOURCE` (0.0.0.0, default), `RESOLVE` (public IP), or `EXPLICIT`. */
    val spaAllowMode: String = "SOURCE",
    /** Fixed allow-IP/CIDR when [spaAllowMode] is `EXPLICIT`. */
    val spaExplicitIp: String? = null,
    /** Destination UDP port for the SPA packet (fwknopd default 62201). */
    val spaPort: Int = 62201,
    /**
     * USB-drive VM bookmark (#287): the serial number of the physical drive
     * this connection reads (via `UsbDriveVmManager`'s on-device Linux VM),
     * so the connection survives the VM stopping (sleep, eject, app restart)
     * instead of pointing at a dead loopback port. Null for every other
     * profile. On connect, a non-null value means "re-find the drive by this
     * serial and (re)open its VM first if it isn't already running" — see
     * `ConnectionPreflight`.
     */
    val usbDriveSerial: String? = null,
    /**
     * Runtime-only marker (#751): this profile was dialed as a one-off
     * "connect without saving" — it was never written to the database and
     * must not be written by any connect-path save (remember-password,
     * lastSessionName). Kept on the [@Ignore]-annotated primary constructor
     * so Kotlin's generated [copy] preserves it across credential encryption,
     * identity substitution, and host rediscovery, while Room uses the
     * 119-column secondary constructor below with zero schema change.
     */
    @field:Ignore
    @get:Ignore
    var ephemeral: Boolean = false,
) {
    /** Room persistence constructor matching the 119 database columns (leaves [ephemeral] false). */
    constructor(
        id: String,
        label: String,
        host: String,
        port: Int,
        username: String,
        sshPassword: String?,
        authType: AuthType,
        keyId: String?,
        authMethods: String,
        totpConfirmBeforeSend: Boolean,
        ignoreSavedKeys: Boolean,
        colorTag: Int,
        lastConnected: Long?,
        sortOrder: Int,
        connectionType: String,
        safTreeUri: String?,
        destinationHash: String?,
        reticulumHost: String,
        reticulumPort: Int,
        jumpProfileId: String?,
        sshOptions: String?,
        vncPort: Int?,
        vncUsername: String?,
        vncPassword: String?,
        vncSshForward: Boolean,
        vncSshProfileId: String?,
        vncColorDepth: String,
        sessionManager: String?,
        useMosh: Boolean,
        useEternalTerminal: Boolean,
        etPort: Int,
        rdpPort: Int,
        rdpUsername: String?,
        rdpDomain: String?,
        rdpPassword: String?,
        rdpSshForward: Boolean,
        rdpSshProfileId: String?,
        rdpUseNla: Boolean,
        rdpUseKerberos: Boolean,
        rdpKdcUrl: String?,
        rdpColorDepth: Int,
        rdpClipboard: Boolean,
        rdpAudioMode: String,
        rdpSharedFolderUri: String?,
        rdpLocation: Boolean,
        rdpCamera: Boolean,
        rdpMicrophone: Boolean,
        spicePort: Int?,
        spicePassword: String?,
        spiceSshForward: Boolean,
        spiceSshProfileId: String?,
        spiceCompression: String,
        keyboardLayout: String?,
        glkvmPort: Int?,
        glkvmPassword: String?,
        glkvmTargetLayout: String?,
        glkvmSshForward: Boolean,
        glkvmSshProfileId: String?,
        glkvmMouseMode: String?,
        smbPort: Int,
        smbShare: String?,
        smbDomain: String?,
        smbPassword: String?,
        smbSshForward: Boolean,
        smbSshProfileId: String?,
        proxyType: String?,
        proxyHost: String?,
        proxyPort: Int,
        proxyUser: String?,
        proxyPassword: String?,
        groupId: String?,
        identityId: String?,
        lastSessionName: String?,
        disableAltScreen: Boolean,
        rcloneRemoteName: String?,
        rcloneProvider: String?,
        emailProvider: String?,
        emailServer: String?,
        emailSmtpServer: String?,
        emailPort: Int,
        emailSmtpPort: Int,
        emailTls: Boolean,
        emailUsername: String?,
        emailPassword: String?,
        emailMailboxPassword: String?,
        emailAuthMethods: String,
        openaiPathPrefix: String?,
        openaiApiKey: String?,
        openaiSystemPrompt: String?,
        openaiMemoryMode: String?,
        openaiMemoryBiometricLock: Boolean,
        aiProtocol: String?,
        aiRouteType: String?,
        aiRouteProfileId: String?,
        useAndroidShell: Boolean,
        localShellMode: String?,
        localShellRoot: Boolean,
        localWorkingDir: String?,
        localColorPrompt: Boolean,
        localCustomPs1: String?,
        localShellCommand: String?,
        prootDistroId: String?,
        moshServerCommand: String?,
        forwardAgent: Boolean,
        addressFamily: String,
        bindAddress: String?,
        reticulumNetworkName: String?,
        reticulumPassphrase: String?,
        postLoginCommand: String?,
        sessionCommandOverride: String?,
        postLoginBeforeSessionManager: Boolean,
        remoteCommand: String?,
        requestPty: Boolean,
        usbForwardVidPid: String?,
        fileTransport: String,
        tunnelConfigId: String?,
        terminalColorScheme: String?,
        terminalBackgroundOpacity: Float?,
        autoReconnect: Boolean,
        reconnectMaxAttempts: Int,
        reconnectOnNetworkChange: Boolean,
        tunnelOnly: Boolean,
        mcpEnabled: Boolean,
        portKnockSequence: String?,
        portKnockDelayMs: Int,
        spaKey: String?,
        spaKeyBase64: Boolean,
        spaHmacKey: String?,
        spaHmacKeyBase64: Boolean,
        spaAccessSpec: String?,
        spaAllowMode: String,
        spaExplicitIp: String?,
        spaPort: Int,
        usbDriveSerial: String?,
    ) : this(
        id = id,
        label = label,
        host = host,
        port = port,
        username = username,
        sshPassword = sshPassword,
        authType = authType,
        keyId = keyId,
        authMethods = authMethods,
        totpConfirmBeforeSend = totpConfirmBeforeSend,
        ignoreSavedKeys = ignoreSavedKeys,
        colorTag = colorTag,
        lastConnected = lastConnected,
        sortOrder = sortOrder,
        connectionType = connectionType,
        safTreeUri = safTreeUri,
        destinationHash = destinationHash,
        reticulumHost = reticulumHost,
        reticulumPort = reticulumPort,
        jumpProfileId = jumpProfileId,
        sshOptions = sshOptions,
        vncPort = vncPort,
        vncUsername = vncUsername,
        vncPassword = vncPassword,
        vncSshForward = vncSshForward,
        vncSshProfileId = vncSshProfileId,
        vncColorDepth = vncColorDepth,
        sessionManager = sessionManager,
        useMosh = useMosh,
        useEternalTerminal = useEternalTerminal,
        etPort = etPort,
        rdpPort = rdpPort,
        rdpUsername = rdpUsername,
        rdpDomain = rdpDomain,
        rdpPassword = rdpPassword,
        rdpSshForward = rdpSshForward,
        rdpSshProfileId = rdpSshProfileId,
        rdpUseNla = rdpUseNla,
        rdpUseKerberos = rdpUseKerberos,
        rdpKdcUrl = rdpKdcUrl,
        rdpColorDepth = rdpColorDepth,
        rdpClipboard = rdpClipboard,
        rdpAudioMode = rdpAudioMode,
        rdpSharedFolderUri = rdpSharedFolderUri,
        rdpLocation = rdpLocation,
        rdpCamera = rdpCamera,
        rdpMicrophone = rdpMicrophone,
        spicePort = spicePort,
        spicePassword = spicePassword,
        spiceSshForward = spiceSshForward,
        spiceSshProfileId = spiceSshProfileId,
        spiceCompression = spiceCompression,
        keyboardLayout = keyboardLayout,
        glkvmPort = glkvmPort,
        glkvmPassword = glkvmPassword,
        glkvmTargetLayout = glkvmTargetLayout,
        glkvmSshForward = glkvmSshForward,
        glkvmSshProfileId = glkvmSshProfileId,
        glkvmMouseMode = glkvmMouseMode,
        smbPort = smbPort,
        smbShare = smbShare,
        smbDomain = smbDomain,
        smbPassword = smbPassword,
        smbSshForward = smbSshForward,
        smbSshProfileId = smbSshProfileId,
        proxyType = proxyType,
        proxyHost = proxyHost,
        proxyPort = proxyPort,
        proxyUser = proxyUser,
        proxyPassword = proxyPassword,
        groupId = groupId,
        identityId = identityId,
        lastSessionName = lastSessionName,
        disableAltScreen = disableAltScreen,
        rcloneRemoteName = rcloneRemoteName,
        rcloneProvider = rcloneProvider,
        emailProvider = emailProvider,
        emailServer = emailServer,
        emailSmtpServer = emailSmtpServer,
        emailPort = emailPort,
        emailSmtpPort = emailSmtpPort,
        emailTls = emailTls,
        emailUsername = emailUsername,
        emailPassword = emailPassword,
        emailMailboxPassword = emailMailboxPassword,
        emailAuthMethods = emailAuthMethods,
        openaiPathPrefix = openaiPathPrefix,
        openaiApiKey = openaiApiKey,
        openaiSystemPrompt = openaiSystemPrompt,
        openaiMemoryMode = openaiMemoryMode,
        openaiMemoryBiometricLock = openaiMemoryBiometricLock,
        aiProtocol = aiProtocol,
        aiRouteType = aiRouteType,
        aiRouteProfileId = aiRouteProfileId,
        useAndroidShell = useAndroidShell,
        localShellMode = localShellMode,
        localShellRoot = localShellRoot,
        localWorkingDir = localWorkingDir,
        localColorPrompt = localColorPrompt,
        localCustomPs1 = localCustomPs1,
        localShellCommand = localShellCommand,
        prootDistroId = prootDistroId,
        moshServerCommand = moshServerCommand,
        forwardAgent = forwardAgent,
        addressFamily = addressFamily,
        bindAddress = bindAddress,
        reticulumNetworkName = reticulumNetworkName,
        reticulumPassphrase = reticulumPassphrase,
        postLoginCommand = postLoginCommand,
        sessionCommandOverride = sessionCommandOverride,
        postLoginBeforeSessionManager = postLoginBeforeSessionManager,
        remoteCommand = remoteCommand,
        requestPty = requestPty,
        usbForwardVidPid = usbForwardVidPid,
        fileTransport = fileTransport,
        tunnelConfigId = tunnelConfigId,
        terminalColorScheme = terminalColorScheme,
        terminalBackgroundOpacity = terminalBackgroundOpacity,
        autoReconnect = autoReconnect,
        reconnectMaxAttempts = reconnectMaxAttempts,
        reconnectOnNetworkChange = reconnectOnNetworkChange,
        tunnelOnly = tunnelOnly,
        mcpEnabled = mcpEnabled,
        portKnockSequence = portKnockSequence,
        portKnockDelayMs = portKnockDelayMs,
        spaKey = spaKey,
        spaKeyBase64 = spaKeyBase64,
        spaHmacKey = spaHmacKey,
        spaHmacKeyBase64 = spaHmacKeyBase64,
        spaAccessSpec = spaAccessSpec,
        spaAllowMode = spaAllowMode,
        spaExplicitIp = spaExplicitIp,
        spaPort = spaPort,
        usbDriveSerial = usbDriveSerial,
        ephemeral = false,
    )

    data class CredentialField(
        val name: String,
        val displaySuffix: String,
        val read: (ConnectionProfile) -> String?,
        val write: (ConnectionProfile, String?) -> ConnectionProfile,
    )

    companion object {
        /**
         * Single authoritative registry of secret/credential columns on
         * [ConnectionProfile]. Drives [sh.haven.core.data.repository.ConnectionRepository]
         * (at-rest encryption, decryption, and legacy plaintext migration) and
         * [sh.haven.core.data.keystore.ProfileCredentialSection] (audit, fetch, and wipe).
         */
        val CREDENTIAL_FIELDS: List<CredentialField> = listOf(
            CredentialField("sshPassword", "SSH password", { it.sshPassword }, { p, v -> p.copy(sshPassword = v) }),
            CredentialField("vncPassword", "VNC password", { it.vncPassword }, { p, v -> p.copy(vncPassword = v) }),
            CredentialField("rdpPassword", "RDP password", { it.rdpPassword }, { p, v -> p.copy(rdpPassword = v) }),
            CredentialField("spicePassword", "SPICE password", { it.spicePassword }, { p, v -> p.copy(spicePassword = v) }),
            CredentialField("glkvmPassword", "GLKVM password", { it.glkvmPassword }, { p, v -> p.copy(glkvmPassword = v) }),
            CredentialField("smbPassword", "SMB password", { it.smbPassword }, { p, v -> p.copy(smbPassword = v) }),
            CredentialField("proxyPassword", "proxy password", { it.proxyPassword }, { p, v -> p.copy(proxyPassword = v) }),
            CredentialField("spaKey", "SPA key", { it.spaKey }, { p, v -> p.copy(spaKey = v) }),
            CredentialField("spaHmacKey", "SPA HMAC key", { it.spaHmacKey }, { p, v -> p.copy(spaHmacKey = v) }),
            CredentialField("reticulumPassphrase", "Reticulum passphrase", { it.reticulumPassphrase }, { p, v -> p.copy(reticulumPassphrase = v) }),
            CredentialField("emailPassword", "email password", { it.emailPassword }, { p, v -> p.copy(emailPassword = v) }),
            CredentialField("emailMailboxPassword", "legacy email mailbox password", { it.emailMailboxPassword }, { p, v -> p.copy(emailMailboxPassword = v) }),
            CredentialField("openaiApiKey", "OpenAI API key", { it.openaiApiKey }, { p, v -> p.copy(openaiApiKey = v) }),
        )
    }
    enum class AuthType {
        PASSWORD,
        KEY,
    }

    /**
     * Parsed [authMethods], in attempt order. Falls back to a one-element
     * list derived from the legacy [authType]/[keyId] when [authMethods] is
     * blank (pre-#166 rows the migration hasn't touched, or in-memory
     * profiles built without setting it).
     */
    val authMethodSpecs: List<AuthMethodSpec>
        get() = AuthMethodSpec.parseList(authMethods).ifEmpty {
            listOf(
                when (authType) {
                    AuthType.KEY -> AuthMethodSpec.Key(keyId)
                    AuthType.PASSWORD -> AuthMethodSpec.Password
                },
            )
        }

    /**
     * One auth method in a connect attempt. Serialised one-per-line via
     * [serialize]; the ordered list satisfies multi-factor SSH chains
     * (e.g. `publickey,password`) in a single connect. (#166)
     */
    sealed interface AuthMethodSpec {
        fun serialize(): String

        /** Static password (stored in [ConnectionProfile.sshPassword]). */
        data object Password : AuthMethodSpec {
            override fun serialize() = "PASSWORD"
        }

        /** Public-key auth using the saved key [keyId] (null = any usable software key). */
        data class Key(val keyId: String?) : AuthMethodSpec {
            override fun serialize() = if (keyId.isNullOrEmpty()) "KEY" else "KEY:$keyId"
        }

        /**
         * "Present whichever hardware/FIDO key you have" — offers every enrolled
         * `sk-*` key as an either-of pool (the user taps one; only that one is
         * offered, #237). Distinct from listing several [Key]s, which requires
         * ALL of them (a server-driven multi-key chain). [Key]`(null)` ("any
         * software key") never includes hardware keys, hence this separate spec.
         */
        data object AnyHardwareKey : AuthMethodSpec {
            override fun serialize() = "ANY_HARDWARE_KEY"
        }

        /** Interactive PAM prompts (OTP etc.) — answered live, never stored. */
        data object KeyboardInteractive : AuthMethodSpec {
            override fun serialize() = "KEYBOARD_INTERACTIVE"
        }

        /**
         * OATH-TOTP auto-fill (#178): the keyboard-interactive "Verification
         * code:" prompt is answered from the stored TOTP secret [secretId]
         * (null = any single stored secret). Like [KeyboardInteractive] this
         * is handled by the live prompter, not registered as a JSch
         * credential — so it contributes no entry to the resolved auth list.
         */
        data class Totp(val secretId: String?) : AuthMethodSpec {
            override fun serialize() = if (secretId.isNullOrEmpty()) "TOTP" else "TOTP:$secretId"
        }

        companion object {
            fun parseList(text: String?): List<AuthMethodSpec> =
                text?.lineSequence()
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.mapNotNull(::parse)
                    ?.toList()
                    .orEmpty()

            fun serializeList(specs: List<AuthMethodSpec>): String =
                specs.joinToString("\n") { it.serialize() }

            private fun parse(token: String): AuthMethodSpec? = when {
                token == "PASSWORD" -> Password
                token == "KEYBOARD_INTERACTIVE" -> KeyboardInteractive
                token == "KEY" -> Key(null)
                token == "ANY_HARDWARE_KEY" -> AnyHardwareKey
                token.startsWith("KEY:") -> Key(token.removePrefix("KEY:").ifEmpty { null })
                token == "TOTP" -> Totp(null)
                token.startsWith("TOTP:") -> Totp(token.removePrefix("TOTP:").ifEmpty { null })
                else -> null
            }
        }
    }

    /** Typed view of [fileTransport]. Unknown values fall back to [FileTransport.AUTO]. */
    enum class FileTransport { AUTO, SFTP, SCP }

    val fileTransportEnum: FileTransport
        get() = runCatching { FileTransport.valueOf(fileTransport) }.getOrDefault(FileTransport.AUTO)

    // Names mirror core/ssh ConnectionConfig.AddressFamily by construction (#137);
    // the two convert via name lookup, so keep them in lockstep.
    enum class AddressFamily { AUTO, IPV4_ONLY, IPV6_ONLY, IPV6_PREFERRED, IPV4_PREFERRED }

    val addressFamilyEnum: AddressFamily
        get() = runCatching { AddressFamily.valueOf(addressFamily) }.getOrDefault(AddressFamily.AUTO)

    val isSsh: Boolean get() = connectionType == "SSH"
    val isReticulum: Boolean get() = connectionType == "RETICULUM"
    val isMosh: Boolean get() = isSsh && useMosh
    val isEternalTerminal: Boolean get() = isSsh && useEternalTerminal
    val isVnc: Boolean get() = connectionType == "VNC"
    val isRdp: Boolean get() = connectionType == "RDP"
    enum class RdpAudioMode {
        PLAY_ON_DEVICE,
        PLAY_ON_SERVER,
        DISABLED;

        companion object {
            fun fromRaw(raw: String?): RdpAudioMode =
                entries.firstOrNull { it.name == raw } ?: PLAY_ON_DEVICE
        }
    }

    val resolvedRdpAudioMode: RdpAudioMode
        get() = RdpAudioMode.fromRaw(rdpAudioMode)
    val isSpice: Boolean get() = connectionType == "SPICE"
    /** GLKVM (PiKVM-style KVM over the kvmd HTTPS API) — desktop viewer tab. */
    val isGlkvm: Boolean get() = connectionType == "GLKVM"
    val isSmb: Boolean get() = connectionType == "SMB"
    enum class LocalShellMode {
        PROOT,
        ANDROID_SHELL,
        SHIZUKU;

        companion object {
            fun fromRaw(raw: String?, legacyUseAndroidShell: Boolean = false): LocalShellMode =
                when (raw) {
                    SHIZUKU.name -> SHIZUKU
                    ANDROID_SHELL.name -> ANDROID_SHELL
                    PROOT.name -> PROOT
                    else -> if (legacyUseAndroidShell) ANDROID_SHELL else PROOT
                }
        }
    }

    val resolvedLocalShellMode: LocalShellMode
        get() = LocalShellMode.fromRaw(localShellMode, useAndroidShell)

    /** Which kvmd mouse output a GLKVM profile asks for; see [glkvmMouseMode]. */
    enum class GlkvmMouseMode {
        AUTO,
        ABSOLUTE,
        RELATIVE;

        companion object {
            fun fromRaw(raw: String?): GlkvmMouseMode = entries.firstOrNull { it.name == raw } ?: AUTO
        }
    }

    val resolvedGlkvmMouseMode: GlkvmMouseMode
        get() = GlkvmMouseMode.fromRaw(glkvmMouseMode)

    val isLocal: Boolean get() = connectionType == "LOCAL"
    val isProotShell: Boolean get() = isLocal && resolvedLocalShellMode == LocalShellMode.PROOT
    val isAndroidShell: Boolean get() = isLocal && resolvedLocalShellMode == LocalShellMode.ANDROID_SHELL
    val isShizukuShell: Boolean get() = isLocal && resolvedLocalShellMode == LocalShellMode.SHIZUKU

    // UML guest (#uml): a whole Linux kernel running as the app's own process.
    // Fields are unused (the kernel args are fixed in UmlGuestManager), so no
    // Room columns are involved; [isTerminal] above already covers it.
    val isGuest: Boolean get() = connectionType == "GUEST"

    val isRclone: Boolean get() = connectionType == "RCLONE"
    val isEmail: Boolean get() = connectionType == "EMAIL"

    /**
     * OpenAI-compatible API endpoint (chat / models over HTTP). The base URL's
     * host and port are stored in [host]/[port]; the API key in
     * [openaiApiKey] and the optional versioned-path prefix in
     * [openaiPathPrefix]. Reachable directly or through [tunnelConfigId]
     * routing — an SSH session's LOCAL port forwards are already reachable
     * at their loopback bind.
     */
    val isOpenai: Boolean get() = connectionType == "OPENAI"
    /**
     * Full base URL for an [isOpenai] profile, e.g. `http://127.0.0.1:8317`.
     * [host] is either a bare host (composed with [port], scheme `http`) or a
     * full base URL with scheme (e.g. `https://api.example.com:8443`), in
     * which case [port] is ignored. [openaiPathPrefix] is appended, given a
     * leading `/` if missing.
     */
    val openaiBaseUrl: String
        get() {
            val trimmedHost = host.trim().trimEnd('/')
            val base = when {
                trimmedHost.contains("://") -> trimmedHost
                port == 443 -> "https://$trimmedHost"
                else -> "http://$trimmedHost:${if (port > 0) port else 80}".trimEnd('/')
            }
            val prefix = openaiPathPrefix?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
            return if (prefix == null || base.endsWith("/$prefix") || base.endsWith("/$prefix/v1")) base else "$base/$prefix"
        }

    /** SAF-backed "local folder" file location (#415) — browses a persisted [safTreeUri] tree. */
    val isSaf: Boolean get() = connectionType == "SAF"

    /**
     * First-class client-mode `stunnel` TLS tunnel connection (#937) backed by an
     * embedded [TunnelConfig] (`type == STUNNEL`, linked via [tunnelConfigId]) and
     * multi-rule `-L` / `-D` port forwards in [PortForwardRule].
     */
    val isTls: Boolean get() = connectionType == "TLS"

    /**
     * Plaintext telnet terminal connection (#964). Host/port live in [host] and
     * [port] — no new column, so no Room schema bump. The PTY is allocated by
     * the server's telnetd, so this is a byte stream over TCP and not a local
     * PTY; [isTerminal] below already covers it.
     */
    val isTelnet: Boolean get() = connectionType == "TELNET"

    /** Opt-in UID-0 local filesystem tab (#799) — synthetic in-memory profile, never persisted in Room. */
    val isRoot: Boolean get() = connectionType == "ROOT"

    // Bluetooth-serial (SPP/RFCOMM) console (#406). The paired device's MAC is
    // stored in [host] — no new column, so no Room schema bump. A byte-stream
    // terminal, so isTerminal below already covers it.
    val isBtSerial: Boolean get() = connectionType == "BTSERIAL"
    /** The bonded Bluetooth device address for a [isBtSerial] profile. */
    val btDeviceAddress: String get() = host

    /** BLE-serial (GATT Nordic UART / HM-10) console — a byte-stream terminal. */
    val isBleSerial: Boolean get() = connectionType == "BLESERIAL"
    /** The BLE device MAC for a [isBleSerial] profile (auto-detects NUS/HM-10). */
    val bleDeviceAddress: String get() = host

    // USB-serial console (#408). Same no-new-column trick as BTSERIAL: the
    // `vendorId:productId` device key lives in [host] and the baud rate in
    // [port], so no Room schema bump. Line format defaults to 8N1, which covers
    // Arduino / Duet3D G-code / ESP32. A byte-stream terminal — isTerminal
    // below already covers it.
    val isUsbSerial: Boolean get() = connectionType == "USBSERIAL"
    /** `vendorId:productId` hex, e.g. `1a86:7523`, matched against attached devices at connect. */
    val usbDeviceKey: String get() = host
    /** Serial baud rate; 115200 when unset. */
    val usbBaudRate: Int get() = if (port > 0) port else 115200
    /**
     * USB-serial line format (data bits, parity, stop bits, flow control) packed
     * into the otherwise-unused [sshOptions] column — no schema bump, mirroring
     * how [host]/[port] are repurposed for USB. Format is
     * `UsbSerialParams.toConfigString()`; null on a legacy profile that stored
     * only a baud rate → the parser falls back to 8N1, no flow control.
     */
    val usbSerialConfig: String? get() = sshOptions

    val isDesktop: Boolean get() = isVnc || isRdp || isSpice || isGlkvm
    val isTerminal: Boolean get() = !isDesktop && !isSmb && !isRclone && !isEmail && !isSaf && !isRoot && !isOpenai
}
