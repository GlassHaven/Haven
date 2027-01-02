package sh.haven.core.data.update

import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/**
 * Pure helpers for guided edition (`full`, `storage`, `terminal`) and signing-track
 * (`GitHub Releases` vs `f-droid.org`) migration (#834).
 */
object EditionMigrationLinks {

    const val GITHUB_REPO_URL = "https://github.com/GlassHaven/Haven"
    const val GITHUB_LATEST_RELEASE_URL = "https://github.com/GlassHaven/Haven/releases/latest"
    const val FDROID_WEB_LISTING_URL = "https://f-droid.org/en/packages/sh.haven.app/"
    const val FDROID_APP_MARKET_URI = "market://details?id=sh.haven.app"
    const val FDROID_OFFICIAL_REPO_URI =
        "fdroidrepos://f-droid.org/repo?fingerprint=43238D512C1E5EB2D6569F4A3AFBF5523418B82E0A3ED1552770ABB9A9C9CCAB"

    private const val PROOT_READY_MARKER = ".haven-rootfs-ready"

    data class UninstallImpact(
        val hardwareSshKeyCount: Int,
        val installedProotCount: Int,
        val installedVmCount: Int,
    ) {
        val hasLocalDataWarnings: Boolean
            get() = hardwareSshKeyCount > 0 || installedProotCount > 0 || installedVmCount > 0
    }

    /**
     * Exact Obtainium / ObtainX `apkFilterRegEx` matching only the chosen [flavour]
     * (and [abiTag] when known) without colliding across `full`, `storage`, and `terminal`.
     */
    fun obtainiumApkFilterRegex(flavour: UpdateChecker.Flavour, abiTag: String?): String {
        val abiGroup = abiTag?.takeIf { it.isNotBlank() } ?: "(arm64|x64|armv7)"
        return when (flavour) {
            UpdateChecker.Flavour.FULL -> "^haven-[0-9].*-$abiGroup-release\\.apk$"
            UpdateChecker.Flavour.STORAGE -> "^haven-[0-9].*-$abiGroup-storage-release\\.apk$"
            UpdateChecker.Flavour.TERMINAL -> "^haven-[0-9].*-$abiGroup-terminal-release\\.apk$"
        }
    }

    /** Human-readable asset glob shown in the guided migration sheet (e.g. `haven-*-arm64-terminal-release.apk`). */
    fun expectedAssetGlob(flavour: UpdateChecker.Flavour, abiTag: String?): String {
        val abi = abiTag?.takeIf { it.isNotBlank() } ?: "<abi>"
        return when (flavour) {
            UpdateChecker.Flavour.FULL -> "haven-*-$abi-release.apk"
            UpdateChecker.Flavour.STORAGE -> "haven-*-$abi-storage-release.apk"
            UpdateChecker.Flavour.TERMINAL -> "haven-*-$abi-terminal-release.apk"
        }
    }

    /**
     * Builds an `obtainium://app/<url-encoded-json>` deep link handled by Obtainium and ObtainX,
     * pre-configured with [obtainiumApkFilterRegex] so future updates stay pinned to [flavour].
     */
    fun buildObtainiumDeepLink(flavour: UpdateChecker.Flavour, abiTag: String?): String {
        val appName = when (flavour) {
            UpdateChecker.Flavour.FULL -> "Haven"
            UpdateChecker.Flavour.STORAGE -> "Haven (Storage)"
            UpdateChecker.Flavour.TERMINAL -> "Haven (Terminal)"
        }
        val additional = JSONObject().apply {
            put("includePrereleases", false)
            put("apkFilterRegEx", obtainiumApkFilterRegex(flavour, abiTag))
        }
        val config = JSONObject().apply {
            put("id", "sh.haven.app")
            put("url", GITHUB_REPO_URL)
            put("author", "GlassHaven")
            put("name", appName)
            put("additionalSettings", additional.toString())
        }
        val encoded = URLEncoder.encode(config.toString(), Charsets.UTF_8.name())
            .replace("+", "%20")
        return "obtainium://app/$encoded"
    }

    /**
     * Counts device-bound or app-private data that an Android uninstall during a cross-key
     * (`f-droid.org` <-> `GitHub Releases`) migration will wipe and that `BackupService` does not carry.
     */
    fun inspectUninstallImpact(
        filesDir: File,
        cacheDir: File,
        hardwareSshKeyCount: Int,
    ): UninstallImpact {
        val prootRoot = File(filesDir, "proot/rootfs")
        val prootCount = prootRoot.listFiles()
            ?.count { dir -> dir.isDirectory && File(dir, PROOT_READY_MARKER).exists() }
            ?: 0

        val vmDir = File(cacheDir, "system-vm")
        val vmCount = vmDir.listFiles()
            ?.count { f -> f.isFile && f.extension.equals("qcow2", ignoreCase = true) }
            ?: 0

        return UninstallImpact(
            hardwareSshKeyCount = hardwareSshKeyCount.coerceAtLeast(0),
            installedProotCount = prootCount,
            installedVmCount = vmCount,
        )
    }
}
