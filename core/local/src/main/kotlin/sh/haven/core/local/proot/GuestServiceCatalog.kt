package sh.haven.core.local.proot

import java.io.File

/**
 * Curated one-tap background service presets for the active PRoot Linux distro (#734).
 *
 * Mirrors [GuestAppCatalog]'s pure-data pattern, but targets long-lived loopback
 * daemons supervised by [sh.haven.core.local.GuestServiceManager] instead of
 * graphical Wayland/X11 windows.
 */
data class GuestServicePreset(
    val id: String,
    val label: String,
    val description: String,
    val port: Int,
    val packages: Map<PackageFamily, List<String>>,
    /** Rootfs-relative paths; install succeeds if at least one exists afterward. */
    val verifyBinaries: List<String>,
    val configWrites: List<PackConfigWrite> = emptyList(),
    /** Optional idempotent shell block executed after packages and config drops. */
    val postInstallScript: String = "",
    /** Foreground shell command supervised by `GuestServiceManager`. */
    val serviceCommand: String,
    val autostart: Boolean = false,
    val assets: List<PackAsset> = emptyList(),
    val supportedArches: Set<Arch> = Arch.entries.toSet(),
    val distroRules: List<DistroRule> = emptyList(),
) {
    fun isBinaryPresent(rootfsDir: File): Boolean =
        verifyBinaries.any { rel -> File(rootfsDir, rel).exists() }
}

private fun shqService(s: String) = "'" + s.replace("'", "'\\''") + "'"

/**
 * Build the `set -e` install + first-time initialization script for [preset].
 */
fun buildServicePresetInstallScript(
    preset: GuestServicePreset,
    pkgs: List<String>,
    family: PackageFamily,
    includeAssets: Boolean = true,
): String {
    val ops = PackageOps.forFamily(family)
    val sb = StringBuilder("set -e\n")
    appendGuestArchGuard(sb, preset.supportedArches)
    appendGuestDistroGuard(sb, preset.distroRules)
    sb.append("export PATH=\"/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:\$PATH\"\n")
    sb.append(ops.updateCmd()).append('\n')
    val extraSuffix = if (preset.distroRules.any { it.extraPackages.isNotEmpty() }) " \$HAVEN_EXTRA_PKGS" else ""
    sb.append(ops.installCmd(pkgs)).append(extraSuffix).append('\n')
    for (w in preset.configWrites) {
        val guard = w.stanza.lineSequence().first()
        sb.append("mkdir -p ${shqService(w.path.substringBeforeLast('/'))}\n")
        sb.append(
            "grep -qxF ${shqService(guard)} ${shqService(w.path)} 2>/dev/null || " +
                "printf '%s\\n' ${shqService(w.stanza)} >> ${shqService(w.path)}\n",
        )
    }
    if (includeAssets) {
        for (a in preset.assets) {
            val dest = "${a.destDir}/${a.url.substringAfterLast('/')}"
            sb.append("mkdir -p ${shqService(a.destDir)}\n")
            sb.append("curl -fsSL --retry 2 -o ${shqService(dest)} ${shqService(a.url)}\n")
            sb.append("printf '%s  %s\\n' ${shqService(a.sha256)} ${shqService(dest)} | sha256sum -c -\n")
        }
    }
    if (preset.postInstallScript.isNotBlank()) {
        sb.append(preset.postInstallScript.trim()).append('\n')
    }
    return sb.toString()
}

object GuestServiceCatalog {

    /**
     * Local MySQL-compatible SQL server (#734).
     *
     * PRoot specifics verified against Alpine 3.21 (`11.4`) and Ubuntu 24.04 (`10.11`):
     * - `--no-defaults` isolates Haven's instance from distro `/etc/mysql` configs
     *   that set `skip-networking`, `user=mysql`, or `/run/mysqld` paths.
     * - `--user=root` avoids `setuid(mysql)` ownership mismatches under PRoot `-0`.
     * - `--auth-root-authentication-method=normal` allows TCP `127.0.0.1:3306` root
     *   connections from both guest CLI (`mariadb`) and apps without `unix_socket`
     *   plugin rejections (`ERROR 1698`).
     * - `--innodb-use-native-aio=0` avoids Android kernel/seccomp `io_uring` /
     *   `libaio` failures inside PRoot.
     */
    val MARIADB = GuestServicePreset(
        id = "mariadb",
        label = "MariaDB",
        description = "MySQL-compatible SQL server on 127.0.0.1:3306 (mariadb / mysql client included).",
        port = 3306,
        packages = mapOf(
            PackageFamily.APK to listOf("mariadb", "mariadb-client"),
            PackageFamily.APT to listOf("mariadb-server", "mariadb-client"),
            PackageFamily.PACMAN to listOf("mariadb"),
            PackageFamily.XBPS to listOf("mariadb", "mariadb-client"),
        ),
        verifyBinaries = listOf(
            "usr/bin/mariadbd",
            "usr/sbin/mariadbd",
            "usr/bin/mysqld",
            "usr/sbin/mysqld",
        ),
        configWrites = listOf(
            PackConfigWrite(
                path = "/root/.my.cnf",
                stanza = "[client]\nhost=127.0.0.1\nport=3306\nuser=root",
            ),
        ),
        postInstallScript = """
            mkdir -p /var/lib/haven-mariadb /tmp/haven-mariadb
            if [ ! -d /var/lib/haven-mariadb/mysql ]; then
              INSTALL_DB=${'$'}(command -v mariadb-install-db || command -v mysql_install_db)
              "${'$'}INSTALL_DB" --no-defaults --user=root --datadir=/var/lib/haven-mariadb --auth-root-authentication-method=normal \
                || "${'$'}INSTALL_DB" --no-defaults --user=root --datadir=/var/lib/haven-mariadb
            fi
        """.trimIndent(),
        serviceCommand = """
            export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${'$'}PATH"
            mkdir -p /var/lib/haven-mariadb /tmp/haven-mariadb
            DAEMON=${'$'}(command -v mariadbd || command -v mysqld)
            exec "${'$'}DAEMON" --no-defaults --user=root --datadir=/var/lib/haven-mariadb --socket=/tmp/haven-mariadb/mysqld.sock --pid-file=/tmp/haven-mariadb/mysqld.pid --bind-address=127.0.0.1 --port=3306 --skip-networking=0 --innodb-use-native-aio=0
        """.trimIndent(),
    )

    /**
     * Local LLM inference server (#858) speaking Ollama's `/api` and
     * OpenAI-compatible `/v1` endpoints on `127.0.0.1:11434`.
     *
     * Install paths per guest family:
     * - Alpine (`APK`): installs the ~12 MB RSA-signed CPU-only `ollama`
     *   package (from the active repo when present, falling back to Alpine
     *   `v3.23/community` on `alpine-3.21`, verified compatible with 3.21's
     *   musl + `libstdc++`).
     * - Arch (`PACMAN`) on `x86_64`: installs `extra/ollama` (~20 MB CPU-only).
     * - Glibc guests without a repo package (`APT`, `XBPS`, `PACMAN` on
     *   `aarch64`): streams the SHA-256-pinned `v0.40.19` release archive,
     *   verifies the full archive SHA-256 before finalizing, and excludes
     *   multi-hundred-MB desktop GPU libraries (`cuda*`, `rocm*`, `mlx*`)
     *   during extraction so only `bin/ollama` + CPU `libggml*` land on disk.
     */
    val OLLAMA = GuestServicePreset(
        id = "ollama",
        label = "Ollama",
        description = "Local LLM server on 127.0.0.1:11434 (/api and OpenAI-compatible /v1; ollama CLI included).",
        port = 11434,
        supportedArches = setOf(Arch.AARCH64, Arch.X86_64),
        packages = mapOf(
            PackageFamily.APK to listOf("ca-certificates", "libstdc++"),
            PackageFamily.APT to listOf("ca-certificates", "curl", "zstd", "tar"),
            PackageFamily.PACMAN to listOf("ca-certificates", "curl", "zstd", "tar"),
            PackageFamily.XBPS to listOf("ca-certificates", "curl", "zstd", "tar"),
        ),
        verifyBinaries = listOf(
            "usr/bin/ollama",
            "usr/local/bin/ollama",
        ),
        postInstallScript = """
            mkdir -p /var/lib/haven-ollama/models
            if ! command -v ollama >/dev/null 2>&1; then
              if command -v apk >/dev/null 2>&1; then
                apk add --no-cache ollama \
                  || apk add --no-cache --repository=https://dl-cdn.alpinelinux.org/alpine/v3.23/community ollama
              elif command -v pacman >/dev/null 2>&1 && pacman -Si ollama >/dev/null 2>&1; then
                pacman -S --noconfirm --needed ollama
              else
                case "${'$'}(uname -m)" in
                  aarch64|arm64)
                    OLLAMA_ARCH="arm64"
                    OLLAMA_SHA256="29e1dd8826628d73c49655b497c70cb3f3c40f7d0d43ca8f8a150a4e6e4dbc72"
                    ;;
                  x86_64|amd64)
                    OLLAMA_ARCH="amd64"
                    OLLAMA_SHA256="8eb99f9dd91c82f4c51a2c891415bfbdf07bd43f627d82514c47dfd613d2070f"
                    ;;
                  *)
                    echo "Unsupported architecture for Ollama: ${'$'}(uname -m)" >&2
                    exit 1
                    ;;
                esac
                OLLAMA_URL="https://github.com/ollama/ollama/releases/download/v0.40.19/ollama-linux-${'$'}{OLLAMA_ARCH}.tar.zst"
                STAGE="/tmp/haven-ollama-stage"
                rm -rf "${'$'}STAGE" && mkdir -p "${'$'}STAGE"
                FD3_PATH="/proc/self/fd/3"
                [ -e "${'$'}FD3_PATH" ] || FD3_PATH="/dev/fd/3"
                {
                  curl -fsSL --retry 2 "${'$'}OLLAMA_URL" \
                    | tee "${'$'}FD3_PATH" \
                    | zstd -dc \
                    | tar -xf - -C "${'$'}STAGE" \
                        --exclude='lib/ollama/cuda*' \
                        --exclude='./lib/ollama/cuda*' \
                        --exclude='lib/ollama/rocm*' \
                        --exclude='./lib/ollama/rocm*' \
                        --exclude='lib/ollama/mlx*' \
                        --exclude='./lib/ollama/mlx*'
                } 3>&1 | {
                  GOT_SHA=${'$'}(sha256sum | awk '{print ${'$'}1}')
                  if [ "${'$'}GOT_SHA" != "${'$'}OLLAMA_SHA256" ]; then
                    rm -rf "${'$'}STAGE"
                    echo "Ollama archive SHA-256 mismatch: expected ${'$'}OLLAMA_SHA256, got ${'$'}GOT_SHA" >&2
                    exit 1
                  fi
                }
                [ -x "${'$'}STAGE/bin/ollama" ] || { rm -rf "${'$'}STAGE"; echo "Ollama binary missing after extract" >&2; exit 1; }
                mkdir -p /usr/local/bin /usr/local/lib
                rm -rf /usr/local/lib/ollama
                mv "${'$'}STAGE/bin/ollama" /usr/local/bin/ollama
                if [ -d "${'$'}STAGE/lib/ollama" ]; then
                  mv "${'$'}STAGE/lib/ollama" /usr/local/lib/ollama
                fi
                rm -rf "${'$'}STAGE"
              fi
            fi
        """.trimIndent(),
        serviceCommand = """
            export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${'$'}PATH"
            mkdir -p /var/lib/haven-ollama/models
            export OLLAMA_HOST=127.0.0.1:11434
            export OLLAMA_MODELS=/var/lib/haven-ollama/models
            DAEMON=${'$'}(command -v ollama)
            exec "${'$'}DAEMON" serve
        """.trimIndent(),
    )

    val PRESETS: List<GuestServicePreset> = listOf(MARIADB, OLLAMA)

    fun byId(id: String): GuestServicePreset? = PRESETS.find { it.id == id }
}
