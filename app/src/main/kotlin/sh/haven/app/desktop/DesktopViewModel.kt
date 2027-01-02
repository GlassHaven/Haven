package sh.haven.app.desktop

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sh.haven.core.data.db.entities.ConnectionLog
import sh.haven.core.data.db.entities.ConnectionProfile
import sh.haven.core.data.desktop.CursorSnapshot
import sh.haven.core.data.desktop.DesktopFrameHandle
import sh.haven.core.data.desktop.DesktopInputHandle
import sh.haven.core.data.desktop.DesktopStatus
import sh.haven.core.data.preferences.AppWindowDef
import sh.haven.core.data.preferences.AppWindowOrigin
import sh.haven.core.data.preferences.UserPreferencesRepository
import sh.haven.core.data.repository.ConnectionLogRepository
import sh.haven.core.data.repository.ConnectionRepository
import sh.haven.core.et.EtSessionManager
import sh.haven.core.knock.KnockSequence
import sh.haven.core.knock.PortKnocker
import sh.haven.core.local.AppScanResult
import sh.haven.core.local.DesktopManager
import sh.haven.core.local.InstalledApp
import sh.haven.core.local.LocalSessionManager
import sh.haven.core.local.ProotManager
import sh.haven.core.local.proot.Distro
import sh.haven.core.mosh.MoshSessionManager
import sh.haven.core.glkvm.GlkvmClient
import sh.haven.core.glkvm.GlkvmScancodes
import sh.haven.core.glkvm.GlkvmTrust
import sh.haven.core.rdp.RdpSession
import sh.haven.core.spice.SpiceSession
import sh.haven.core.ssh.SshClient
import sh.haven.core.ssh.SshConnection
import sh.haven.core.ssh.SshSessionManager
import sh.haven.core.ui.CursorOverlay
import sh.haven.core.tunnel.TunnelResolver
import sh.haven.core.tunnel.TunneledConnection
import sh.haven.core.tunnel.TunneledSocket
import sh.haven.core.vnc.ColorDepth
import sh.haven.core.vnc.VncClient
import sh.haven.core.vnc.VncConfig
import sh.haven.feature.rdp.describeRdpError
import sh.haven.feature.vnc.describeVncError
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.inject.Inject
import sh.haven.core.redact.LogRedact

private const val TAG = "DesktopViewModel"

private sealed class DesktopStartOutcome {
    object Ready : DesktopStartOutcome()
    object Timeout : DesktopStartOutcome()
    data class Error(val message: String) : DesktopStartOutcome()
}

@HiltViewModel
class DesktopViewModel @Inject constructor(
    private val sshSessionManager: SshSessionManager,
    private val moshSessionManager: MoshSessionManager,
    private val etSessionManager: EtSessionManager,
    private val connectionLogRepository: ConnectionLogRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val connectionRepository: ConnectionRepository,
    private val tunnelResolver: TunnelResolver,
    private val portKnocker: PortKnocker,
    private val agentUiCommandBus: sh.haven.core.data.agent.AgentUiCommandBus,
    private val localSessionManager: LocalSessionManager,
    private val desktopSessionRegistry: sh.haven.core.data.desktop.DesktopSessionRegistry,
    private val presentationManager: sh.haven.core.data.agent.AgentPresentationManager,
    private val appWindowLauncher: AppWindowLauncher,
    private val appWindowShortcutManager: AppWindowShortcutManager,
    private val usbDriveVmManager: sh.haven.app.usb.UsbDriveVmManager,
    private val umlRecoveryManager: sh.haven.app.usb.UmlRecoveryManager,
    private val systemVmManager: sh.haven.core.local.SystemVmManager,
    private val umlDesktopManager: sh.haven.core.local.uml.UmlDesktopManager,
    private val tlsCertVerifier: sh.haven.core.data.agent.TlsCertVerifier,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val agentActivityHolder: sh.haven.core.data.agent.AgentActivityHolder =
        sh.haven.core.data.agent.AgentActivityHolder(),
    private val biometricGate: sh.haven.core.data.keystore.BiometricGate =
        sh.haven.core.data.keystore.BiometricGate(),
) : ViewModel() {

    /** Namespaced item keys pinned to the top of lists (#940). */
    val pinnedItemKeys: StateFlow<Set<String>> =
        preferencesRepository.pinnedItemKeys
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    /** Namespaced item keys locked against accidental deletion (#940). */
    val lockedItemKeys: StateFlow<Set<String>> =
        preferencesRepository.lockedItemKeys
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    fun toggleItemPinned(itemKey: String) {
        viewModelScope.launch {
            preferencesRepository.toggleItemPinned(itemKey)
        }
    }

    fun toggleItemLocked(
        itemKey: String,
        unlockPromptTitle: String,
        unlockPromptSubtitle: String,
    ) {
        viewModelScope.launch {
            val currentlyLocked = preferencesRepository.isItemLocked(itemKey)
            if (currentlyLocked) {
                val authorized = sh.haven.core.data.preferences.ProtectedItemKey.authorizeProtectedMutation(
                    currentlyLocked = true,
                    biometricGate = biometricGate,
                    promptTitle = unlockPromptTitle,
                    promptSubtitle = unlockPromptSubtitle,
                )
                if (!authorized) return@launch
                preferencesRepository.setItemLocked(itemKey, false)
            } else {
                preferencesRepository.setItemLocked(itemKey, true)
            }
        }
    }

    /** Per-connection timestamps of recent MCP agent activity, for the Desktop tab robot indicator. */
    val agentActiveProfiles: StateFlow<Map<String, Long>> = agentActivityHolder.activeProfiles

    /**
     * Non-cancelled background scope dedicated to socket/tunnel teardown in
     * [disconnectTab] and [releaseSshTunnelDependent], so [onCleared] (invoked
     * AFTER `viewModelScope` has already been cancelled) still closes live
     * VNC/RDP/SPICE/GLKVM sessions and releases WireGuard/Tailscale/SSH leases.
     */
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO,
    )

    // --- Distro / DE management (issue #162 Phase 3c) ---
    //
    // The Connections topbar used to host a dialog with the distro picker,
    // rootfs setup state, and DE install/start/stop rows. That UI moved
    // to a "Manage" view inside the Desktop tab in 3c (`DesktopManagerScreen`).
    // These StateFlows + methods are the data layer the new screen reads;
    // every accessor is a thin pass-through to ProotManager / DesktopManager
    // so the source of truth stays in one place.

    private val prootManager: ProotManager get() = localSessionManager.prootManager
    private val desktopManager: DesktopManager get() = localSessionManager.desktopManager
    private val guestServiceManager: sh.haven.core.local.GuestServiceManager
        get() = localSessionManager.guestServiceManager

    val activeDistroId: StateFlow<String> get() = prootManager.activeDistroIdFlow

    val rootfsSetupState: StateFlow<ProotManager.SetupState> get() = prootManager.state

    val desktopSetupState: StateFlow<ProotManager.DesktopSetupState>
        get() = prootManager.desktopState

    val desktopStates: StateFlow<Map<ProotManager.DesktopEnvironment, DesktopManager.DesktopInstance>>
        get() = desktopManager.desktops

    /** Bumped whenever installed distros, custom distros, or installed desktop markers change (#840). */
    val catalogRev: StateFlow<Int> get() = prootManager.catalogRev

    val installedDistros: List<Distro> get() = prootManager.installedDistros
    val availableDistros: List<Distro> get() = prootManager.availableDistros
    val availableForeignDistros: List<Pair<Distro, sh.haven.core.local.proot.Arch>>
        get() = prootManager.availableForeignDistros
    val installedDesktops: Set<ProotManager.DesktopEnvironment>
        get() = prootManager.installedDesktops

    val isRootfsReady: Boolean get() = prootManager.isReady

    fun switchActiveDistro(distroId: String) {
        prootManager.setActiveDistroId(distroId)
    }

    /** Selected package-mirror region (#263). Pass-through to ProotManager. */
    val mirrorRegion: StateFlow<sh.haven.core.local.proot.MirrorRegion>
        get() = prootManager.mirrorRegionFlow

    fun setMirrorRegion(region: sh.haven.core.local.proot.MirrorRegion) {
        prootManager.setMirrorRegion(region)
    }

    /** #300: remap privileged (<1024) guest binds up by +2000. Pass-through. */
    val remapLowPorts: StateFlow<Boolean> get() = prootManager.remapLowPortsFlow

    fun setRemapLowPorts(enabled: Boolean) {
        prootManager.setRemapLowPorts(enabled)
    }

    /** #301: share the device's /storage with the local guest. Pass-through. */
    val shareStorageWithGuest: StateFlow<Boolean> get() = prootManager.shareStorageWithGuestFlow

    fun setShareStorageWithGuest(enabled: Boolean) {
        prootManager.setShareStorageWithGuest(enabled)
    }

    /** #304: bind Android's read-only system partitions into the guest. Pass-through. */
    val bindAndroidSystem: StateFlow<Boolean> get() = prootManager.bindAndroidSystemFlow

    fun setBindAndroidSystem(enabled: Boolean) {
        prootManager.setBindAndroidSystem(enabled)
    }

    /** #446: which resolvers the local guest's /etc/resolv.conf gets. Pass-through. */
    val dnsMode: StateFlow<sh.haven.core.local.ProotDnsMode> get() = prootManager.dnsModeFlow

    fun setDnsMode(mode: sh.haven.core.local.ProotDnsMode) {
        prootManager.setDnsMode(mode)
    }

    /** #573: opt-in arm64 seccomp SIGSYS container engine vs default PRoot. Pass-through. */
    val guestEngine: StateFlow<sh.haven.core.local.ProotManager.GuestEngine>
        get() = prootManager.guestEngineFlow

    val chrootNgAvailable: Boolean
        get() = prootManager.isChrootNgAvailable

    fun setGuestEngine(engine: sh.haven.core.local.ProotManager.GuestEngine) {
        prootManager.setGuestEngine(engine)
    }

    /** #446: custom nameservers, used when [dnsMode] is CUSTOM. Pass-through. */
    val dnsServers: StateFlow<String> get() = prootManager.dnsServersFlow

    fun setDnsServers(servers: String) {
        prootManager.setDnsServers(servers)
    }

    /** #718: non-root guest username for PRoot shell and desktop sessions (`""` = root). */
    val guestUsername: StateFlow<String> get() = prootManager.guestUsernameFlow

    fun setGuestUsername(username: String) {
        prootManager.setGuestUsername(username)
    }

    /** #567: per-distro default login user (`""` = root). */
    val guestUserRev: StateFlow<Int> get() = prootManager.guestUserRev

    fun guestUsernameFor(distroId: String): String =
        prootManager.guestUsernameFor(distroId)

    fun hasGuestUsernameOverride(distroId: String): Boolean =
        prootManager.hasGuestUsernameOverride(distroId)

    fun setGuestUsernameFor(distroId: String, username: String) {
        prootManager.setGuestUsernameFor(distroId, username)
    }

    fun clearGuestUsernameFor(distroId: String) {
        prootManager.clearGuestUsernameFor(distroId)
    }

    /**
     * Local-shell open requests keyed by the resolved profile id. Collected
     * by HavenNavHost (which is always composed, unlike TerminalScreen) so
     * the request is never dropped while the user is on the Desktop tab.
     * HavenNavHost sets a pending-profile state and animates to the Terminal
     * page; TerminalScreen consumes it once composed and calls
     * addLocalTabForProfile. SharedFlow with replay=0 — a screen rotation
     * shouldn't re-open a shell. See GlassHaven/Haven#168.
     */
    /** A request to open a local shell tab, optionally joining a running desktop (#285). */
    data class LocalShellRequest(
        val profileId: String,
        val desktopDeId: String? = null,
        val prootDistroId: String? = null,
        val label: String? = null,
        val requestNonce: Long = System.nanoTime(),
    )

    private val _openLocalShellRequests = MutableSharedFlow<LocalShellRequest>(extraBufferCapacity = 4)
    val openLocalShellRequests: SharedFlow<LocalShellRequest> = _openLocalShellRequests.asSharedFlow()

    /**
     * Resolve a `LOCAL` PRoot carrier profile for [distroId] (#863 follow-up):
     * 1. Prefer a profile explicitly pinned to [distroId].
     * 2. Otherwise reuse the canonical unpinned "Local Shell" profile (or any
     *    unpinned `LOCAL` PRoot profile whose `prootDistroId` is null/blank).
     *    Never reuse a profile pinned to a DIFFERENT distro, which would
     *    override `activeDistroId` and open the wrong rootfs + title.
     * 3. Seed the canonical unpinned "Local Shell" profile if none exists.
     */
    internal suspend fun resolveLocalProotProfileForDistro(distroId: String): ConnectionProfile {
        val localProot = connectionRepository.getAll().filter {
            it.connectionType == "LOCAL" && it.isProotShell
        }
        localProot.firstOrNull { it.prootDistroId == distroId }?.let { return it }
        localProot.firstOrNull {
            it.prootDistroId.isNullOrBlank() && it.label == "Local Shell"
        }?.let { return it }
        localProot.firstOrNull { it.prootDistroId.isNullOrBlank() }?.let { return it }

        val seeded = ConnectionProfile(
            label = "Local Shell",
            host = "localhost",
            username = "",
            port = 0,
            connectionType = "LOCAL",
            useAndroidShell = false,
        )
        connectionRepository.save(seeded)
        return connectionRepository.getAll().firstOrNull {
            it.connectionType == "LOCAL" &&
                it.label == "Local Shell" &&
                it.isProotShell &&
                it.prootDistroId.isNullOrBlank()
        } ?: seeded
    }

    private fun resolveDistroLabel(distroId: String): String =
        prootManager.installedDistros.firstOrNull { it.id == distroId }?.label
            ?: sh.haven.core.local.proot.DistroCatalog.lookup(distroId)?.label
            ?: distroId

    /**
     * Open a terminal tab into the given distro. Restores the entry-point
     * removed in v5.38.0 when the Connections topbar lost its "Alpine
     * console" icon — see GlassHaven/Haven#168. Reuses a profile pinned to
     * [distroId] or the canonical unpinned "Local Shell" profile (#863),
     * switches the active distro to [distroId], and passes [distroId] + its
     * display label on [LocalShellRequest] so the tab binds to the selected
     * rootfs even if multiple distro tabs share "Local Shell".
     *
     * Emits the request on [openLocalShellRequests] rather than
     * the AgentUiCommandBus: the bus is replay=0 and TerminalViewModel only
     * collects it while TerminalScreen is composed, so a request fired from
     * the Desktop tab (Terminal not in the pager's composition window) was
     * silently dropped — the tab never opened (#168 regression). HavenNavHost
     * is always composed, so routing through it is reliable.
     */
    fun openShellForDistro(distroId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (prootManager.activeDistroId != distroId) {
                prootManager.setActiveDistroId(distroId)
            }
            val profile = resolveLocalProotProfileForDistro(distroId)
            val label = if (profile.prootDistroId == distroId) {
                profile.label
            } else {
                resolveDistroLabel(distroId)
            }
            _openLocalShellRequests.emit(
                LocalShellRequest(
                    profileId = profile.id,
                    prootDistroId = distroId,
                    label = label,
                ),
            )
        }
    }

    /**
     * Open a terminal tab whose environment joins the RUNNING desktop [de]
     * (#285) — DISPLAY / WAYLAND_DISPLAY / XDG_RUNTIME_DIR — so the user can
     * drive the desktop's apps from a shell. Reuses a profile matching the
     * active distro or the canonical unpinned "Local Shell" profile (#863);
     * unlike [openShellForDistro] it does NOT switch the active distro
     * (desktops run on the active distro, and their sockets live in the shared
     * cacheDir). The deId rides the request so the terminal resolves and merges
     * the desktop env at session creation.
     */
    fun openTerminalInDesktop(de: ProotManager.DesktopEnvironment) {
        viewModelScope.launch(Dispatchers.IO) {
            val targetDistroId = prootManager.activeDistroId
            val profile = resolveLocalProotProfileForDistro(targetDistroId)
            val label = if (profile.prootDistroId == targetDistroId) {
                profile.label
            } else {
                resolveDistroLabel(targetDistroId)
            }
            _openLocalShellRequests.emit(
                LocalShellRequest(
                    profileId = profile.id,
                    desktopDeId = de.spec.id,
                    prootDistroId = targetDistroId,
                    label = label,
                ),
            )
        }
    }

    /**
     * Make [distro] the active distro and install its rootfs.
     * Mirrors the revert-on-failure semantics from ConnectionsViewModel.addDistro:1472.
     */
    fun addDistro(distro: Distro) {
        val previousActive = prootManager.activeDistroId
        prootManager.setActiveDistroId(distro.id)
        prootManager.launchInstall {
            try {
                prootManager.installRootfs()
                if (prootManager.state.value is ProotManager.SetupState.Error && previousActive != distro.id) {
                    Log.w(TAG, "addDistro: ${distro.id} install failed, reverting active to $previousActive")
                    prootManager.setActiveDistroId(previousActive, preserveErrorState = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "addDistro: ${distro.id} install threw", e)
                if (previousActive != distro.id) {
                    prootManager.setActiveDistroId(previousActive, preserveErrorState = true)
                }
            }
        }
    }

    /**
     * Install a catalog distro for a NON-host arch — runs under qemu-user
     * emulation (#325). Routed through [ProotManager.installForeignCatalogDistro]
     * on [ProotManager]'s singleton scope so navigating away from Desktop
     * Manager mid-install does not cancel QEMU `pacman -Syu`, and retries
     * resume in place without re-downloading or wiping cached packages (#840).
     */
    fun addForeignDistro(distro: Distro, arch: sh.haven.core.local.proot.Arch) {
        if (distro.rootfsSources[arch] == null) return
        val previousActive = prootManager.activeDistroId
        val targetId = prootManager.foreignDistroId(distro, arch)
        prootManager.launchInstall {
            try {
                prootManager.installForeignCatalogDistro(distro, arch)
                if (prootManager.state.value is ProotManager.SetupState.Error &&
                    previousActive != targetId &&
                    prootManager.isRootfsInstalledFor(previousActive)
                ) {
                    prootManager.setActiveDistroId(previousActive, preserveErrorState = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "addForeignDistro: ${distro.id}/${arch.slug} threw", e)
                if (previousActive != targetId && prootManager.isRootfsInstalledFor(previousActive)) {
                    prootManager.setActiveDistroId(previousActive, preserveErrorState = true)
                }
            }
        }
    }

    /**
     * Import a custom rootfs tarball as a new distro (#284). [source] is an
     * http(s) URL or an on-device file path; progress shows via the same
     * rootfsSetupState the install path uses.
     */
    fun importRootfs(
        id: String,
        label: String,
        family: sh.haven.core.local.proot.PackageFamily,
        source: String,
    ) {
        prootManager.launchInstall {
            try {
                prootManager.importRootfs(id, label, family, source, formatFor(source))
            } catch (e: Exception) {
                Log.e(TAG, "importRootfs: $id threw", e)
            }
        }
    }

    fun ociMetadataFor(distroId: String): sh.haven.core.local.proot.OciImageMetadata? =
        prootManager.readOciMetadata(distroId)

    private fun formatFor(source: String): sh.haven.core.local.proot.RootfsFormat {
        val clean = source.substringBefore('?').lowercase()
        return when {
            clean.endsWith(".tar.xz") || clean.endsWith(".txz") -> sh.haven.core.local.proot.RootfsFormat.TAR_XZ
            clean.endsWith(".tar.zst") || clean.endsWith(".tar.zstd") -> sh.haven.core.local.proot.RootfsFormat.TAR_ZSTD
            clean.endsWith(".tar") -> sh.haven.core.local.proot.RootfsFormat.TAR
            else -> sh.haven.core.local.proot.RootfsFormat.TAR_GZ
        }
    }

    private val _exportingDistroId = MutableStateFlow<String?>(null)
    val exportingDistroId: StateFlow<String?> = _exportingDistroId.asStateFlow()

    /**
     * Export [distroId]'s rootfs to a Storage Access Framework document [uri]
     * (#793). Runs entirely on the Android host in Kotlin without spawning
     * PRoot, so a distro with a broken guest `/bin/sh` or `libc` can still be
     * backed up and rescued.
     */
    fun exportRootfsToUri(
        context: android.content.Context,
        distroId: String,
        uri: android.net.Uri,
    ) {
        if (_exportingDistroId.value != null) return
        val appContext = context.applicationContext
        _exportingDistroId.value = distroId
        viewModelScope.launch {
            try {
                val stats = withContext(Dispatchers.IO) {
                    val displayName = resolveDocumentDisplayName(appContext, uri).orEmpty()
                    val gzip = !displayName.endsWith(".tar", ignoreCase = true)
                    val out = appContext.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open destination URI: $uri")
                    out.use { stream ->
                        prootManager.exportRootfs(distroId = distroId, rawOut = stream, gzip = gzip)
                    }
                }
                android.widget.Toast.makeText(
                    appContext,
                    "Exported $distroId (${stats.fileCount} files, ${stats.bytesWritten / 1024} KB)",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } catch (e: Exception) {
                Log.e(TAG, "exportRootfsToUri: $distroId failed", e)
                android.widget.Toast.makeText(
                    appContext,
                    "Export failed: ${e.message}",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                _exportingDistroId.value = null
            }
        }
    }

    /**
     * Stage a user-picked SAF document [uri] into `cacheDir/rootfs-imports/` so
     * [importRootfs] can extract it as a local file (#793).
     */
    fun stageImportRootfsUri(
        context: android.content.Context,
        uri: android.net.Uri,
    ) {
        val appContext = context.applicationContext
        viewModelScope.launch {
            try {
                val staged = withContext(Dispatchers.IO) {
                    val rawName = resolveDocumentDisplayName(appContext, uri)
                        ?.takeIf { it.isNotBlank() }
                        ?: "imported-rootfs.tar.gz"
                    val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val dir = java.io.File(appContext.cacheDir, "rootfs-imports").apply { mkdirs() }
                    val dst = java.io.File(dir, safeName)
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open selected file: $uri")
                    input.use { src ->
                        dst.outputStream().use { out -> src.copyTo(out) }
                    }
                    dst to rawName
                }
                val (dstFile, rawName) = staged
                val current = _importRootfsDraft.value
                val baseSlug = rawName
                    .removeSuffix(".tar.gz")
                    .removeSuffix(".tgz")
                    .removeSuffix(".tar.xz")
                    .removeSuffix(".txz")
                    .removeSuffix(".tar")
                    .removeSuffix("-rootfs")
                    .lowercase()
                    .replace(Regex("[^a-z0-9._-]"), "-")
                    .trim('-', '.', '_')
                _importRootfsDraft.value = current.copy(
                    source = dstFile.absolutePath,
                    id = current.id.ifBlank { baseSlug },
                    label = current.label.ifBlank { baseSlug },
                )
            } catch (e: Exception) {
                Log.e(TAG, "stageImportRootfsUri failed", e)
                android.widget.Toast.makeText(
                    appContext,
                    "Could not read file: ${e.message}",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun resolveDocumentDisplayName(
        context: android.content.Context,
        uri: android.net.Uri,
    ): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull() ?: uri.lastPathSegment

    // --- Per-distro custom bind mounts (#301) ---

    /** Bumped when binds change, so the Manage screen recomposes the count. */
    val customBindsRev: StateFlow<Int> get() = prootManager.customBindsRev

    fun customBinds(distroId: String): List<sh.haven.core.local.proot.CustomBind> =
        prootManager.customBinds(distroId)

    fun setCustomBinds(distroId: String, binds: List<sh.haven.core.local.proot.CustomBind>) {
        prootManager.setCustomBinds(distroId, binds)
    }

    // --- Per-distro network routing (#835) ---

    val routingRev: StateFlow<Int> get() = prootManager.routingRev

    val savedTunnels: StateFlow<List<sh.haven.core.data.db.entities.TunnelConfig>> =
        (
            runCatching { tunnelResolver.observeStandaloneConfigs() }.getOrNull()
                ?: kotlinx.coroutines.flow.flowOf(emptyList())
            ).stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.Lazily,
            emptyList(),
        )

    fun routingConfig(distroId: String): sh.haven.core.local.ProotRoutingConfig =
        prootManager.routingConfig(distroId)

    fun setRoutingConfig(distroId: String, config: sh.haven.core.local.ProotRoutingConfig) {
        prootManager.setRoutingConfig(distroId, config)
    }

    fun clearRoutingConfig(distroId: String) {
        prootManager.clearRoutingConfig(distroId)
    }

    /**
     * Delete a distro's rootfs. Stops any DEs running on it first so
     * the session-viewer tabs don't outlive their backing rootfs.
     * Locked distros (#940) require fresh BiometricGate authorization.
     */
    fun deleteDistro(
        distroId: String,
        authTitle: String = "Delete locked item",
        authSubtitle: String = distroId,
    ) {
        viewModelScope.launch {
            val key = sh.haven.core.data.preferences.ProtectedItemKey.distro(distroId)
            if (preferencesRepository.isItemLocked(key)) {
                val authorized = sh.haven.core.data.preferences.ProtectedItemKey.authorizeProtectedMutation(
                    currentlyLocked = true,
                    biometricGate = biometricGate,
                    promptTitle = authTitle,
                    promptSubtitle = authSubtitle,
                )
                if (!authorized) return@launch
            }
            if (prootManager.activeDistroId == distroId) {
                desktopManager.stopAll()
            }
            prootManager.deleteDistro(distroId)
            preferencesRepository.clearProtectedItem(key)
        }
    }

    /**
     * Install a desktop environment on the active distro. Optional addons
     * land in a follow-up `installAddons` call when the primary install
     * succeeds — same shape ConnectionsViewModel.setupDesktop had before
     * the 3c move.
     */
    fun setupDesktop(
        vncPassword: String,
        de: ProotManager.DesktopEnvironment = ProotManager.DesktopEnvironment.XFCE4,
        addons: Set<ProotManager.DesktopAddon> = emptySet(),
        vncPort: Int? = null,
    ) {
        prootManager.launchInstall {
            // Capture the port preference BEFORE the install kicks off
            // so the eventual startDesktop reads it on its first launch.
            // Port 0 from the dialog (e.g. user cleared the field) means
            // "keep auto"; we only persist non-zero overrides.
            if (vncPort != null && vncPort in 5901..5999) {
                desktopManager.setPortPreference(
                    distroId = prootManager.activeDistroId,
                    deId = de.spec.id,
                    port = vncPort,
                )
            }
            prootManager.setupDesktop(vncPassword, de)
            if (addons.isNotEmpty() &&
                prootManager.desktopState.value is ProotManager.DesktopSetupState.Complete
            ) {
                prootManager.installAddons(addons)
            }
        }
    }

    /**
     * Suggested default VNC port for a fresh install on the active
     * distro. Picks the lowest 5900+N not already pinned by another
     * installed DE or in use by a running session. UI reads this once
     * when the install dialog opens and stuffs it into the editable
     * field; subsequent typed edits replace it.
     */
    fun suggestVncPortFor(de: ProotManager.DesktopEnvironment): Int {
        val existing = desktopManager.getPortPreference(prootManager.activeDistroId, de.spec.id)
        if (existing in 5901..5999) return existing
        return desktopManager.suggestNextVncPort(prootManager.activeDistroId)
    }

    /** The stored port preference for [de], or null if auto-assign applies. */
    fun storedVncPortFor(de: ProotManager.DesktopEnvironment): Int? {
        val p = desktopManager.getPortPreference(prootManager.activeDistroId, de.spec.id)
        return if (p in 5901..5999) p else null
    }

    fun uninstallDesktop(de: ProotManager.DesktopEnvironment) {
        viewModelScope.launch {
            desktopManager.stopDesktop(de)
            prootManager.uninstallDesktop(de)
            prootManager.resetDesktopState()
        }
    }

    /** Session command for the Custom (X11) desktop (#361); blank = unset. */
    val customDesktopCommand: StateFlow<String> = preferencesRepository.customDesktopCommand
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /**
     * Persist the custom command; [thenStart] launches the Custom desktop
     * after the write commits (sequenced here — starting from the UI right
     * after an async save would race the launch path's preference read).
     */
    fun setCustomDesktopCommand(command: String, thenStart: Boolean = false) {
        viewModelScope.launch {
            preferencesRepository.setCustomDesktopCommand(command)
            if (thenStart && command.isNotBlank()) {
                startDesktop(ProotManager.DesktopEnvironment.CUSTOM_X11)
            }
        }
    }

    /**
     * Start a DE and add it as a tab in the Desktop session viewer.
     * Replaces the old _navigateToVnc → ConnectionsScreen → DesktopViewModel
     * round-trip with a direct `addVncSession` (or `addWaylandTab`) call.
     */
    fun startDesktop(de: ProotManager.DesktopEnvironment) {
        viewModelScope.launch { preferencesRepository.setLastProotDe(de.id) }
        viewModelScope.launch {
            val shellCmd = preferencesRepository.waylandShellCommand.first()
            Log.d(TAG, "startDesktop: ${LogRedact.of(de.label)} shell=$shellCmd")
            withContext(Dispatchers.IO) {
                desktopManager.startDesktop(de, shellCmd)
            }
            if (de.isNative) {
                kotlinx.coroutines.delay(2000)
                addWaylandTab()
                return@launch
            }
            val port = desktopManager.getVncPort(de) ?: 5901
            // Wait up to 20 s for the Xvnc / wayvnc server to start listening
            // (#718: foreign-arch rootfses under qemu-user emulation take longer
            // than the 8 s host-arch budget), racing the poll against the
            // DesktopManager's own error state — if the launch throws inside
            // DesktopManager (e.g. missing compositor binary on the Arch
            // nested-Wayland path, GlassHaven/Haven#162 bug B), the manager
            // records ERROR + an errorMessage and we exit the wait immediately
            // with the diagnostic instead of running out the full timeout and
            // leaving the user staring at a spinner. See #169.
            val timeoutMs = if (prootManager.foreignRootfsArch(prootManager.activeDistroId) != null) {
                45_000L
            } else {
                20_000L
            }
            val outcome = withContext(Dispatchers.IO) {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val managerInstance = desktopManager.desktops.value[de]
                    if (managerInstance?.state == DesktopManager.DesktopState.ERROR) {
                        return@withContext DesktopStartOutcome.Error(
                            managerInstance.errorMessage ?: "Couldn't start ${de.label}",
                        )
                    }
                    try {
                        java.net.Socket("127.0.0.1", port).close()
                        return@withContext DesktopStartOutcome.Ready
                    } catch (_: Exception) {
                        kotlinx.coroutines.delay(500)
                    }
                }
                DesktopStartOutcome.Timeout
            }
            when (outcome) {
                is DesktopStartOutcome.Ready -> {
                    // Confirm to the manager that the desktop is up so
                    // the row's status dot flips from amber STARTING to
                    // green RUNNING. The manager keeps STARTING until
                    // we signal — see DesktopManager.markRunning.
                    desktopManager.markRunning(de)
                }
                is DesktopStartOutcome.Error -> {
                    Log.e(TAG, "startDesktop: ${LogRedact.of(de.label)} failed — ${outcome.message}")
                    val activeDistro = prootManager.activeDistroId
                    // Surface to the user via a toast + the Manage row's
                    // ERROR chip (DesktopManager already holds the state).
                    // NOT persisted to ConnectionLog: that table has a
                    // foreign key to connection_profiles, and a desktop has
                    // no profile row — inserting a synthetic id crashed the
                    // app with SQLITE_CONSTRAINT_FOREIGNKEY on every failing
                    // nested-Wayland start (Sway/Hyprland/Niri), the
                    // regression the #169/#162-B error-surfacing introduced.
                    _userMessages.emit("Couldn't start ${de.label} on $activeDistro: ${outcome.message}")
                    desktopManager.stopDesktop(de)
                    return@launch
                }
                is DesktopStartOutcome.Timeout -> {
                    val timeoutSec = timeoutMs / 1000
                    Log.e(TAG, "startDesktop: VNC port $port not listening after ${timeoutSec}s")
                    _userMessages.emit("${de.label} didn't come up within ${timeoutSec}s")
                    desktopManager.stopDesktop(de)
                    return@launch
                }
            }
            // Phase-4 nested-Wayland compositors (Sway / Hyprland / niri / cage)
            // always launch wayvnc without authentication; sending a stored X11
            // VNC password or localhost profile password would fail VNC auth (#840).
            val pwd = if (de.spec.launch is sh.haven.core.local.proot.LaunchSpec.NestedWayland) {
                null
            } else {
                prootManager.storedVncPassword
                    ?: connectionRepository.getAll()
                        .firstOrNull { it.isVnc && it.host == "localhost" }
                        ?.vncPassword
            }
            addVncSession(
                host = "localhost",
                port = port,
                password = pwd,
                username = null,
                sshForward = false,
                sshSessionId = null,
                profileId = null,
                colorDepth = "BPP_24_TRUE",
            )
        }
    }

    fun stopDesktop(de: ProotManager.DesktopEnvironment) {
        viewModelScope.launch(Dispatchers.IO) {
            desktopManager.stopDesktop(de)
        }
    }

    // --- UML guest desktops (docs/plans/uml-dm.md stage 2) -------------------
    //
    // The proot desktop section's mirror: recipe lives in the guest, the
    // manager owns install/start/stop, and the VNC tab opens on the RUNNING
    // transition. Availability is the NativeFeatures.uml probe — the same
    // gate as the GUEST transport (TransportAvailability), so the section is
    // hidden rather than broken on builds without the UML payload.

    val umlDesktopState
        : StateFlow<Map<sh.haven.core.local.uml.UmlDesktopManager.Kind,
            sh.haven.core.local.uml.UmlDesktopManager.DesktopState>>
        get() = umlDesktopManager.state

    val umlAvailable: Boolean get() = umlDesktopManager.isAvailable

    fun umlInstall(kind: sh.haven.core.local.uml.UmlDesktopManager.Kind) =
        umlDesktopManager.installDesktop(kind)

    fun umlStart(kind: sh.haven.core.local.uml.UmlDesktopManager.Kind) {
        viewModelScope.launch { preferencesRepository.setLastUmlKind(kind.id) }
        umlDesktopManager.startDesktop(kind)
    }

    fun umlStop(kind: sh.haven.core.local.uml.UmlDesktopManager.Kind) =
        umlDesktopManager.stopDesktop(kind)

    // --- Primary "Start a desktop" backend (Quick = UML, Full = proot) ------
    //
    // The Desktop screen's hero action drives one of the two backends. Which
    // one is last-used, not a fixed default: the moment the user starts a
    // desktop (or taps the switch link) that backend becomes theirs, so an
    // existing proot user's button never silently changes under them. Before
    // any choice is recorded it falls back by capability — Quick when the UML
    // payload is present (it starts in ~4s), otherwise Full.

    /** "quick" or "full", as chosen; empty until the user has picked once. */
    val primaryDesktopBackendPref: StateFlow<String> =
        preferencesRepository.primaryDesktopBackend
            .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** The last-started UML kind id ("x11"/"wayland"); empty if none. */
    val lastUmlKindPref: StateFlow<String> =
        preferencesRepository.lastUmlKind
            .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** The last-started proot DE id; empty if none. */
    val lastProotDePref: StateFlow<String> =
        preferencesRepository.lastProotDe
            .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /**
     * The backend the hero Start actually drives right now: the recorded
     * choice, or the capability fallback when none exists yet. A recorded
     * "quick" is honoured even if UML later becomes unavailable — the row
     * then reports why it can't start rather than quietly switching.
     */
    val primaryBackend: String
        get() = primaryDesktopBackendPref.value.ifEmpty {
            if (umlAvailable) "quick" else "full"
        }

    /** True when the hero Start drives the fast UML path. */
    val primaryIsQuick: Boolean get() = primaryBackend == "quick"

    /** Flip the hero Start's backend and persist it (the switch link). */
    fun setPrimaryBackend(backend: String) {
        viewModelScope.launch { preferencesRepository.setPrimaryDesktopBackend(backend) }
    }

    /**
     * The hero Start action: launch whichever backend [primaryBackend] names,
     * recording the choice first so it becomes last-used. Quick starts the
     * last-used UML kind (defaulting to X11); Full starts the last-used proot
     * DE (defaulting to the first installed one). Surfaces a message when the
     * target isn't ready to start rather than doing nothing.
     */
    fun startPrimaryDesktop() {
        if (primaryIsQuick) {
            val states = umlDesktopManager.state.value
            // Prefer the kind the user last started, but only if it is
            // installed — a last-used Wayland with only X11 installed must
            // start X11, not fail on the missing one. Fall back to any
            // installed kind, then X11 as the nominal default.
            val lastInstalled = sh.haven.core.local.uml.UmlDesktopManager.Kind.values()
                .firstOrNull { it.id == lastUmlKindPref.value && states[it]?.installed == true }
            val kind = lastInstalled
                ?: states.values.firstOrNull { it.installed }?.kind
                ?: sh.haven.core.local.uml.UmlDesktopManager.Kind.X11
            umlStart(kind)
        } else {
            val de = installedDesktops.firstOrNull { it.id == lastProotDePref.value }
                ?: installedDesktops.firstOrNull()
            if (de == null) {
                viewModelScope.launch {
                    _userMessages.emit("No desktop installed yet — pick one under Full Linux below.")
                }
                return
            }
            startDesktop(de)
        }
    }

    /**
     * Open a tab for each RUNNING UML desktop, once per (kind, port) run;
     * stopped runs remove their key so a restart with a different port opens
     * again, and the same port doesn't (addVncSession dedupes too).
     */
    private val openedUmlRuns = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    init {
        viewModelScope.launch {
            umlDesktopManager.state.collect { map ->
                map.forEach { (kind, st) ->
                    val key = "${kind.id}:${st.port}"
                    val running = st.status ==
                        sh.haven.core.local.uml.UmlDesktopManager.DesktopState.Status.RUNNING
                    val port = st.port
                    if (running && port != null && port in 5901..5999) {
                        if (openedUmlRuns.add(key)) {
                            addVncSession(
                                host = "127.0.0.1",
                                port = port,
                                password = null,
                                username = null,
                                sshForward = false,
                                sshSessionId = null,
                                profileId = null,
                                colorDepth = "BPP_24_TRUE",
                            )
                        }
                    } else if (st.status ==
                        sh.haven.core.local.uml.UmlDesktopManager.DesktopState.Status.STOPPED
                    ) {
                        openedUmlRuns.remove(key)
                    }
                }
            }
        }
    }

    // --- Saved app windows (single-app cage kiosks; see AppWindowDefList) ---
    // The user-facing half of the agent's present_app: define + launch app
    // windows, and restart ones the agent launched. Both land in the same
    // present_media overlay, so this mirrors McpTools.presentApp.

    /** Saved app windows, most-recently-used first, for the Desktop settings list. */
    val appWindowDefs: StateFlow<List<AppWindowDef>> =
        preferencesRepository.appWindowDefs
            .map { list -> list.items.sortedByDescending { it.lastUsed } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Def ids currently launching, so the row's Launch button shows a spinner
     *  during the (~10–15s) cage-kiosk bring-up. */
    private val _launchingIds = MutableStateFlow<Set<String>>(emptySet())
    val launchingIds: StateFlow<Set<String>> = _launchingIds.asStateFlow()

    /** Global default cage resolution/scale, applied when a def doesn't set its own. */
    val appWindowDefaultResolution: StateFlow<String> =
        preferencesRepository.appWindowDefaultResolution
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "auto")
    val appWindowDefaultScale: StateFlow<Float> =
        preferencesRepository.appWindowDefaultScale
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 1f)

    fun setAppWindowDefaultResolution(resolution: String) {
        viewModelScope.launch { preferencesRepository.setAppWindowDefaultResolution(resolution) }
    }

    fun setAppWindowDefaultScale(scale: Float) {
        viewModelScope.launch { preferencesRepository.setAppWindowDefaultScale(scale) }
    }

    /**
     * Launch a saved app window into the present_media overlay — the same
     * surface the agent's `present_app` uses. Delegates the cage start +
     * present to [AppWindowLauncher] (shared with the home-screen shortcut
     * path); this wrapper only adds the per-def launching spinner and
     * surfaces any returned message on the screen's snackbar.
     */
    fun launchAppWindow(def: AppWindowDef) {
        viewModelScope.launch(Dispatchers.IO) {
            _launchingIds.update { it + def.id }
            try {
                appWindowLauncher.launch(def)?.let { _userMessages.emit(it) }
            } finally {
                _launchingIds.update { it - def.id }
            }
        }
    }

    /** Pin [def] to the home screen as a launcher icon (the app's Linux desktop icon). */
    fun pinAppWindow(def: AppWindowDef) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!appWindowShortcutManager.pinToHomeScreen(def)) {
                _userMessages.emit("This launcher doesn't support home-screen shortcuts")
            }
        }
    }

    fun addAppWindow(
        label: String,
        command: String,
        fullscreen: Boolean,
        resolution: String?,
        scale: Float?,
        runAsRoot: Boolean = false,
    ) {
        viewModelScope.launch {
            preferencesRepository.upsertAppWindowDef(
                label, command, AppWindowOrigin.USER, fullscreen, resolution, scale, runAsRoot,
            )
        }
    }

    fun deleteAppWindow(id: String) {
        viewModelScope.launch { preferencesRepository.deleteAppWindowDef(id) }
    }

    fun updateAppWindow(
        id: String,
        label: String,
        command: String,
        fullscreen: Boolean,
        resolution: String?,
        scale: Float?,
        runAsRoot: Boolean = false,
    ) {
        viewModelScope.launch {
            preferencesRepository.updateAppWindowDef(id, label, command, fullscreen, resolution, scale, runAsRoot)
        }
    }

    private val _installingPackIds = MutableStateFlow<Set<String>>(emptySet())
    val installingPackIds: StateFlow<Set<String>> = _installingPackIds.asStateFlow()

    /**
     * One-tap installer for curated [sh.haven.core.local.proot.GuestAppCatalog] packs
     * (music players, classic computer emulators, etc.). Mirrors McpTools.installAppPack.
     */
    fun installAppPack(pack: sh.haven.core.local.proot.GuestAppPack) {
        viewModelScope.launch(Dispatchers.IO) {
            val useProot = prootManager.isRootfsInstalled
            if (!useProot && !umlAvailable) {
                _userMessages.emit("Install a Linux distro first to install ${pack.appLabel}")
                return@launch
            }
            val family = if (useProot) {
                prootManager.activeDistro.family
            } else {
                sh.haven.core.local.proot.PackageFamily.APK
            }
            val pkgs = pack.packages[family]
            if (pkgs == null) {
                val targetLabel = if (useProot) prootManager.activeDistro.label else "UML Alpine"
                _userMessages.emit("${pack.appLabel} is not packaged for $targetLabel ($family)")
                return@launch
            }
            if (pack.id in _installingPackIds.value) return@launch
            _installingPackIds.update { it + pack.id }
            try {
                _userMessages.emit("Installing ${pack.appLabel}…")
                val script = sh.haven.core.local.proot.buildPackInstallScript(
                    pack = pack,
                    pkgs = pkgs,
                    family = family,
                    includeAssets = true,
                )
                if (useProot) {
                    val proc = prootManager.startCommandInProot(script)
                    val tail = ArrayDeque<String>(16)
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        if (tail.size >= 16) tail.removeFirst()
                        tail.addLast(line)
                    }
                    val code = proc.waitFor()
                    if (code != 0) {
                        val lastLine = tail.lastOrNull { it.isNotBlank() } ?: "exit $code"
                        _userMessages.emit("Couldn't install ${pack.appLabel}: $lastLine")
                        return@launch
                    }
                    if (!java.io.File(prootManager.activeRootfsDir, pack.verifyBinary).exists()) {
                        _userMessages.emit("Couldn't install ${pack.appLabel}: ${pack.verifyBinary} missing after install")
                        return@launch
                    }
                } else {
                    val res = umlDesktopManager.installPack(script, pack.verifyBinary)
                    if (res.isFailure) {
                        _userMessages.emit(
                            "Couldn't install ${pack.appLabel}: ${res.exceptionOrNull()?.message ?: "failed"}",
                        )
                        return@launch
                    }
                }
                preferencesRepository.upsertAppWindowDef(
                    label = pack.appLabel,
                    command = pack.appCommand,
                    createdBy = AppWindowOrigin.USER,
                    fullscreen = pack.fullscreen,
                    multiWindow = if (pack.multiWindow) true else null,
                    swayRules = pack.swayRules.ifEmpty { null },
                    resolution = pack.resolution,
                    scale = pack.scale,
                )
                if (useProot && pack.needsAudioBridge) localSessionManager.audioBridge.start()
                _userMessages.emit("${pack.appLabel} installed — tap Play to launch")
            } catch (e: Exception) {
                Log.w(TAG, "installAppPack(${pack.id}) failed", e)
                _userMessages.emit("Couldn't install ${pack.appLabel}: ${e.message}")
            } finally {
                _installingPackIds.update { it - pack.id }
            }
        }
    }

    // --- Guest services & one-tap service presets (#734) ---

    val guestServices: StateFlow<List<sh.haven.core.local.GuestServiceManager.GuestServiceInstance>> =
        combine(
            guestServiceManager.services,
            guestServiceManager.registryRevision,
            prootManager.activeDistroIdFlow,
        ) { live, _, _ ->
            guestServiceManager.registered().map { spec ->
                live[spec.id] ?: sh.haven.core.local.GuestServiceManager.GuestServiceInstance(
                    spec = spec,
                    state = sh.haven.core.local.GuestServiceManager.ServiceState.STOPPED,
                )
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _installingServicePresetIds = MutableStateFlow<Set<String>>(emptySet())
    val installingServicePresetIds: StateFlow<Set<String>> = _installingServicePresetIds.asStateFlow()

    fun installServicePreset(preset: sh.haven.core.local.proot.GuestServicePreset) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!prootManager.isRootfsInstalled) {
                _userMessages.emit("Install a Linux distro first to set up ${preset.label}")
                return@launch
            }
            val distro = prootManager.activeDistro
            val pkgs = preset.packages[distro.family]
            if (pkgs == null) {
                _userMessages.emit("${preset.label} is not packaged for ${distro.label} (${distro.family})")
                return@launch
            }
            if (preset.id in _installingServicePresetIds.value) return@launch
            _installingServicePresetIds.update { it + preset.id }
            try {
                _userMessages.emit("Setting up ${preset.label}…")
                val script = sh.haven.core.local.proot.buildServicePresetInstallScript(
                    preset = preset,
                    pkgs = pkgs,
                    family = distro.family,
                )
                val proc = prootManager.startCommandInProot(script)
                val tail = ArrayDeque<String>(16)
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (tail.size >= 16) tail.removeFirst()
                    tail.addLast(line)
                }
                val code = proc.waitFor()
                if (code != 0) {
                    val lastLine = tail.lastOrNull { it.isNotBlank() } ?: "exit $code"
                    _userMessages.emit("Couldn't set up ${preset.label}: $lastLine")
                    return@launch
                }
                if (!preset.isBinaryPresent(prootManager.activeRootfsDir)) {
                    _userMessages.emit("Couldn't set up ${preset.label}: server binary missing after install")
                    return@launch
                }
                guestServiceManager.register(
                    sh.haven.core.local.GuestServiceManager.GuestServiceSpec(
                        id = preset.id,
                        label = preset.label,
                        command = preset.serviceCommand,
                        port = preset.port,
                        autostart = preset.autostart,
                    ),
                )
                guestServiceManager.start(preset.id)
                _userMessages.emit("${preset.label} running on 127.0.0.1:${preset.port}")
            } catch (e: Exception) {
                Log.w(TAG, "installServicePreset(${preset.id}) failed", e)
                _userMessages.emit("Couldn't set up ${preset.label}: ${e.message}")
            } finally {
                _installingServicePresetIds.update { it - preset.id }
            }
        }
    }

    fun startGuestService(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { guestServiceManager.start(id) }
                .onFailure { _userMessages.emit("Couldn't start service: ${it.message}") }
        }
    }

    fun stopGuestService(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { guestServiceManager.stop(id) }
                .onFailure { _userMessages.emit("Couldn't stop service: ${it.message}") }
        }
    }

    fun deleteGuestService(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { guestServiceManager.unregister(id) }
                .onFailure { _userMessages.emit("Couldn't remove service: ${it.message}") }
        }
    }

    // --- Community guest recipe import & script preview (#891) ---

    private val guestRecipeRepository get() = localSessionManager.guestRecipeRepository

    val importedRecipeManifest: StateFlow<sh.haven.core.local.proot.GuestRecipeManifest> =
        guestRecipeRepository.importedManifest

    data class RecipeImportDraft(
        val url: String = "",
        val sha256: String = "",
        val jsonText: String = "",
        val loading: Boolean = false,
        val error: String? = null,
        val previewJsonText: String? = null,
        val previewSummary: String? = null,
        val previewScripts: String? = null,
    )

    private val _recipeImportDraft = MutableStateFlow<RecipeImportDraft?>(null)
    val recipeImportDraft: StateFlow<RecipeImportDraft?> = _recipeImportDraft.asStateFlow()

    fun openRecipeImportDialog() {
        _recipeImportDraft.value = RecipeImportDraft()
    }

    fun dismissRecipeImportDialog() {
        _recipeImportDraft.value = null
    }

    fun updateRecipeImportDraft(
        url: String? = null,
        sha256: String? = null,
        jsonText: String? = null,
    ) {
        _recipeImportDraft.update { cur ->
            val base = cur ?: RecipeImportDraft()
            base.copy(
                url = url ?: base.url,
                sha256 = sha256 ?: base.sha256,
                jsonText = jsonText ?: base.jsonText,
                error = null,
                previewJsonText = null,
                previewSummary = null,
                previewScripts = null,
            )
        }
    }

    fun clearRecipeImportPreview() {
        _recipeImportDraft.update { cur ->
            cur?.copy(
                error = null,
                previewJsonText = null,
                previewSummary = null,
                previewScripts = null,
            )
        }
    }

    fun previewRecipeImport() {
        val snap = _recipeImportDraft.value ?: return
        if (snap.loading) return
        _recipeImportDraft.update { it?.copy(loading = true, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val rawJson = when {
                    snap.jsonText.isNotBlank() -> snap.jsonText
                    snap.url.isNotBlank() -> guestRecipeRepository.fetchManifestJson(
                        httpsUrl = snap.url.trim(),
                        expectedSha256 = snap.sha256.trim().ifEmpty { null },
                    )
                    else -> throw sh.haven.core.local.proot.RecipeValidationException(
                        "Enter an https:// manifest URL or paste recipe JSON.",
                    )
                }
                val manifest = sh.haven.core.local.proot.GuestRecipeManifest.parse(rawJson)
                if (manifest.packs.isEmpty() && manifest.services.isEmpty()) {
                    throw sh.haven.core.local.proot.RecipeValidationException(
                        "Manifest contains no app packs or service presets.",
                    )
                }
                for (p in manifest.packs) {
                    if (sh.haven.core.local.proot.GuestAppCatalog.byId(p.id) != null) {
                        throw sh.haven.core.local.proot.RecipeValidationException(
                            "Pack '${p.id}' conflicts with a built-in GuestAppCatalog entry.",
                        )
                    }
                }
                for (s in manifest.services) {
                    if (sh.haven.core.local.proot.GuestServiceCatalog.byId(s.id) != null) {
                        throw sh.haven.core.local.proot.RecipeValidationException(
                            "Service '${s.id}' conflicts with a built-in GuestServiceCatalog entry.",
                        )
                    }
                }
                val activeFamily = prootManager.activeDistro.family
                val scripts = buildString {
                    manifest.packs.forEachIndexed { i, pack ->
                        if (i > 0) append("\n\n")
                        val fam = if (pack.packages.containsKey(activeFamily)) {
                            activeFamily
                        } else {
                            pack.packages.keys.first()
                        }
                        append(sh.haven.core.local.proot.GuestRecipeManifest.previewPackInstall(pack, fam))
                    }
                    manifest.services.forEachIndexed { i, svc ->
                        if (isNotEmpty() || i > 0) append("\n\n")
                        val fam = if (svc.packages.containsKey(activeFamily)) {
                            activeFamily
                        } else {
                            svc.packages.keys.first()
                        }
                        append(sh.haven.core.local.proot.GuestRecipeManifest.previewServiceInstall(svc, fam))
                    }
                }
                val summary = buildString {
                    val parts = mutableListOf<String>()
                    if (manifest.packs.isNotEmpty()) {
                        parts.add("${manifest.packs.size} app pack(s): ${manifest.packs.joinToString { it.label }}")
                    }
                    if (manifest.services.isNotEmpty()) {
                        parts.add("${manifest.services.size} service(s): ${manifest.services.joinToString { it.label }}")
                    }
                    append(parts.joinToString(" · "))
                }
                _recipeImportDraft.update { cur ->
                    cur?.copy(
                        loading = false,
                        error = null,
                        previewJsonText = rawJson,
                        previewSummary = summary,
                        previewScripts = scripts,
                    )
                }
            } catch (e: Exception) {
                _recipeImportDraft.update { cur ->
                    cur?.copy(loading = false, error = e.message ?: "Invalid recipe manifest")
                }
            }
        }
    }

    fun confirmRecipeImport() {
        val rawJson = _recipeImportDraft.value?.previewJsonText ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = guestRecipeRepository.importJson(rawJson)
                val total = res.packIds.size + res.serviceIds.size
                _recipeImportDraft.value = null
                _userMessages.emit("Added $total guest recipe(s)")
            } catch (e: Exception) {
                _recipeImportDraft.update { cur ->
                    cur?.copy(error = e.message ?: "Failed to import recipe manifest")
                }
            }
        }
    }

    fun removeImportedRecipe(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (guestRecipeRepository.removeImported(id)) {
                _userMessages.emit("Removed imported recipe '$id'")
            }
        }
    }

    // --- Browsable Guest Recipe Catalog (#891) ---

    data class RecipeCatalogState(
        val url: String = sh.haven.core.local.proot.GuestRecipeRepository.DEFAULT_CATALOG_URL,
        val loading: Boolean = false,
        val error: String? = null,
        val manifest: sh.haven.core.local.proot.GuestRecipeManifest? = null,
        val searchQuery: String = "",
        val compatibleOnly: Boolean = true,
        val selectedIds: Set<String> = emptySet(),
        val inspectingId: String? = null,
        val inspectingTitle: String? = null,
        val inspectingScript: String? = null,
    )

    private val _recipeCatalogState = MutableStateFlow<RecipeCatalogState?>(null)
    val recipeCatalogState: StateFlow<RecipeCatalogState?> = _recipeCatalogState.asStateFlow()

    fun openRecipeCatalog(
        fetchFn: ((String) -> sh.haven.core.local.proot.GuestRecipeManifest)? = null,
    ) {
        _recipeCatalogState.value = RecipeCatalogState(url = guestRecipeRepository.catalogUrl.value)
        loadRecipeCatalog(fetchFn)
    }

    fun dismissRecipeCatalog() {
        _recipeCatalogState.value = null
    }

    fun updateRecipeCatalogUrl(url: String) {
        _recipeCatalogState.update { it?.copy(url = url, error = null) }
    }

    fun resetRecipeCatalogUrl(
        fetchFn: ((String) -> sh.haven.core.local.proot.GuestRecipeManifest)? = null,
    ) {
        val defaultUrl = guestRecipeRepository.setCatalogUrl(null)
        _recipeCatalogState.update {
            it?.copy(
                url = defaultUrl,
                error = null,
                selectedIds = emptySet(),
                inspectingId = null,
                inspectingTitle = null,
                inspectingScript = null,
            )
        }
        loadRecipeCatalog(fetchFn)
    }

    fun setRecipeCatalogSearch(query: String) {
        _recipeCatalogState.update { it?.copy(searchQuery = query) }
    }

    fun setRecipeCatalogCompatibleOnly(compatibleOnly: Boolean) {
        _recipeCatalogState.update { it?.copy(compatibleOnly = compatibleOnly) }
    }

    fun toggleRecipeCatalogSelection(id: String) {
        _recipeCatalogState.update { cur ->
            if (cur == null) return@update null
            val next = if (id in cur.selectedIds) cur.selectedIds - id else cur.selectedIds + id
            cur.copy(selectedIds = next, error = null)
        }
    }

    fun inspectRecipeCatalogEntry(id: String) {
        val snap = _recipeCatalogState.value ?: return
        val manifest = snap.manifest ?: return
        val activeFamily = prootManager.activeDistro.family
        val pack = manifest.packs.firstOrNull { it.id == id }
        val svc = manifest.services.firstOrNull { it.id == id }
        val (title, script) = when {
            pack != null -> {
                val fam = if (pack.packages.containsKey(activeFamily)) activeFamily else pack.packages.keys.first()
                pack.label to sh.haven.core.local.proot.GuestRecipeManifest.previewPackInstall(pack, fam)
            }
            svc != null -> {
                val fam = if (svc.packages.containsKey(activeFamily)) activeFamily else svc.packages.keys.first()
                svc.label to sh.haven.core.local.proot.GuestRecipeManifest.previewServiceInstall(svc, fam)
            }
            else -> return
        }
        _recipeCatalogState.update {
            it?.copy(
                inspectingId = id,
                inspectingTitle = title,
                inspectingScript = script,
            )
        }
    }

    fun clearRecipeCatalogInspection() {
        _recipeCatalogState.update {
            it?.copy(
                inspectingId = null,
                inspectingTitle = null,
                inspectingScript = null,
            )
        }
    }

    fun loadRecipeCatalog(
        fetchFn: ((String) -> sh.haven.core.local.proot.GuestRecipeManifest)? = null,
    ) {
        val snap = _recipeCatalogState.value ?: return
        if (snap.loading) return
        val targetUrl = snap.url.trim().ifEmpty {
            sh.haven.core.local.proot.GuestRecipeRepository.DEFAULT_CATALOG_URL
        }
        _recipeCatalogState.update {
            it?.copy(
                url = targetUrl,
                loading = true,
                error = null,
                inspectingId = null,
                inspectingTitle = null,
                inspectingScript = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val savedUrl = guestRecipeRepository.setCatalogUrl(targetUrl)
                val manifest = (fetchFn ?: { u -> guestRecipeRepository.fetchCatalogManifest(u) }).invoke(savedUrl)
                val imported = guestRecipeRepository.importedManifest.value
                val alreadyImported = (imported.packs.map { it.id } + imported.services.map { it.id }).toSet()
                val validSelectable = (manifest.packs.map { it.id } + manifest.services.map { it.id }).toSet() - alreadyImported
                _recipeCatalogState.update { cur ->
                    cur?.copy(
                        url = savedUrl,
                        loading = false,
                        error = null,
                        manifest = manifest,
                        selectedIds = cur.selectedIds.intersect(validSelectable),
                    )
                }
            } catch (e: Exception) {
                _recipeCatalogState.update { cur ->
                    cur?.copy(loading = false, error = e.message ?: "Failed to load recipe catalog")
                }
            }
        }
    }

    fun addSelectedCatalogRecipes() {
        val snap = _recipeCatalogState.value ?: return
        val manifest = snap.manifest ?: return
        if (snap.selectedIds.isEmpty() || snap.loading) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = guestRecipeRepository.importManifest(manifest, snap.selectedIds)
                val total = res.packIds.size + res.serviceIds.size
                _recipeCatalogState.value = null
                _userMessages.emit("Added $total guest recipe(s) from catalog")
            } catch (e: Exception) {
                _recipeCatalogState.update { cur ->
                    cur?.copy(error = e.message ?: "Failed to add selected recipes")
                }
            }
        }
    }

    // --- Installed-app launcher ("Browse installed apps", xfce4-style menu) ---

    private val _installedApps = MutableStateFlow<AppScanResult?>(null)
    /** Discovered guest GUI apps; null until [refreshInstalledApps] completes. */
    val installedApps: StateFlow<AppScanResult?> = _installedApps.asStateFlow()

    private val _scanningApps = MutableStateFlow(false)
    val scanningApps: StateFlow<Boolean> = _scanningApps.asStateFlow()

    /** Scan the active guest's `.desktop` catalog (UML guest + PRoot rootfs). Idempotent; safe to re-call. */
    fun refreshInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            if (!umlAvailable && !prootManager.isRootfsInstalled) {
                _installedApps.value = AppScanResult(emptyList(), 0, 0)
                return@launch
            }
            _scanningApps.value = true
            try {
                _installedApps.value = desktopManager.scanInstalledApps()
            } catch (e: Exception) {
                Log.w(TAG, "installed-app scan failed", e)
                _userMessages.emit("Couldn't scan installed apps: ${e.message}")
                _installedApps.value = AppScanResult(emptyList(), 0, 0)
            } finally {
                _scanningApps.value = false
            }
        }
    }

    /** Launch a discovered app in a cage window, recording it as a saved def. */
    fun launchInstalledApp(app: InstalledApp, fullscreen: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            // A saved def with the same label is the CONFIGURED way to run
            // this app — a pack (or the user) may have set the command
            // (xcb platform), multiWindow, and placement rules there. The
            // guest .desktop scan knows none of that (its exec is the raw
            // desktop-file command, e.g. `qmmp-1`), so launching it
            // generically gives a broken variant of an app the user
            // already configured — the two "Qmmp" rows behaving
            // differently was reported as a bug. Delegate on label match.
            val configured = preferencesRepository.appWindowDefs.first()
                .items.find { it.label.equals(app.name, ignoreCase = true) }
            if (configured != null) {
                _launchingIds.update { it + configured.id }
                try {
                    appWindowLauncher.launch(configured)?.let { _userMessages.emit(it) }
                } finally {
                    _launchingIds.update { it - configured.id }
                }
                return@launch
            }
            if (!desktopManager.isCageRuntimeReady()) {
                _userMessages.emit("Installing the cage runtime (sway/wayvnc) — this can take a minute…")
                if (!desktopManager.ensureCageRuntime()) {
                    _userMessages.emit("Couldn't install the cage runtime for ${app.name}")
                    return@launch
                }
            }
            val session = desktopManager.startAppWindow(
                app.exec, appWindowDefaultResolution.value, appWindowDefaultScale.value,
            )
            if (session.state == DesktopManager.DesktopState.RUNNING) {
                presentationManager.presentAppWindow(
                    host = "127.0.0.1",
                    port = session.vncPort,
                    sessionId = session.sessionId,
                    caption = app.name,
                    fullscreen = fullscreen,
                    scale = appWindowDefaultScale.value,
                    resolution = appWindowDefaultResolution.value,
                )
                preferencesRepository.upsertAppWindowDef(app.name, app.exec, AppWindowOrigin.USER, fullscreen)
            } else {
                _userMessages.emit("Couldn't launch ${app.name}: ${session.errorMessage ?: "failed to start"}")
            }
        }
    }

    /**
     * Open an in-app VNC viewer for any running desktop that doesn't have
     * one yet. A desktop started outside the UI start path — notably via
     * the MCP `start_desktop` tool, which brings up the compositor +
     * wayvnc but can't open a viewer — leaves the Sessions view empty.
     * Called when the Sessions/monitor view is shown so the
     * recently-started session actually connects. addVncSession dedupes
     * by host:port, so this is safe to call repeatedly and won't disturb
     * an already-open viewer. Native (labwc) desktops use the Wayland tab
     * path instead and are skipped here.
     */
    fun connectRunningDesktopViewers() {
        viewModelScope.launch {
            val x11Pwd = prootManager.storedVncPassword
                ?: connectionRepository.getAll()
                    .firstOrNull { it.isVnc && it.host == "localhost" }
                    ?.vncPassword
            desktopManager.desktops.value.forEach { (de, inst) ->
                if (inst.state == DesktopManager.DesktopState.RUNNING && !de.isNative) {
                    // Phase-4 nested-Wayland compositors always launch wayvnc without auth (#840).
                    val pwd = if (de.spec.launch is sh.haven.core.local.proot.LaunchSpec.NestedWayland) {
                        null
                    } else {
                        x11Pwd
                    }
                    addVncSession(
                        host = "localhost",
                        port = inst.vncPort,
                        password = pwd,
                        username = null,
                        sshForward = false,
                        sshSessionId = null,
                        profileId = null,
                        colorDepth = "BPP_24_TRUE",
                    )
                }
            }
        }
    }

    fun resetDesktopSetupState() {
        prootManager.resetDesktopState()
    }

    /**
     * Retry the failed install phase (issue #162 Phase 3d). Dispatches
     * via `ProotManager.retry()` which inspects the current Error
     * state and re-runs just the failing layer (or wipes-and-retries
     * for the destructive Download/Extract phases).
     */
    fun retryRootfsInstall() {
        prootManager.launchInstall { prootManager.retry() }
    }

    init {
        // Workspace launcher posts here when a DESKTOP / WAYLAND item
        // fires. The matching pager switch happens in HavenNavHost.
        // DesktopViewModel is hoisted to nav scope so emissions always
        // land regardless of which tab the user is currently viewing.
        viewModelScope.launch {
            agentUiCommandBus.commands.collect { command ->
                when (command) {
                    is sh.haven.core.data.agent.AgentUiCommand.OpenRemoteDesktop ->
                        openRemoteDesktopForProfile(command.profileId)
                    is sh.haven.core.data.agent.AgentUiCommand.OpenWaylandDesktop ->
                        addWaylandTab()
                    is sh.haven.core.data.agent.AgentUiCommand.OpenUsbDrive ->
                        openUsbDrive(command.deviceName)
                    else -> { /* handled by other collectors */ }
                }
            }
        }
    }

    /**
     * Resolve [profileId] to a VNC or RDP profile and dispatch to the
     * matching `add*Session`. Used by the workspace launcher; for
     * tunneled profiles, picks the first connected SSH session for the
     * tunnel profile and lets `addVncSession` / `addRdpSession` throw
     * the existing "SSH session not found" error if none is up.
     */
    private fun openRemoteDesktopForProfile(profileId: String) {
        viewModelScope.launch {
            val profile = connectionRepository.getById(profileId)
            if (profile == null) {
                Log.w(TAG, "OpenRemoteDesktop: profile $profileId not found")
                return@launch
            }
            when {
                profile.isVnc -> {
                    val sshSessionId =
                        if (profile.vncSshForward && profile.vncSshProfileId != null) {
                            sshSessionManager.getSessionsForProfile(profile.vncSshProfileId!!)
                                .firstOrNull { it.status.name == "CONNECTED" }
                                ?.sessionId
                        } else null
                    addVncSession(
                        host = profile.host,
                        port = profile.vncPort ?: 5900,
                        password = profile.vncPassword,
                        username = profile.vncUsername,
                        sshForward = profile.vncSshForward,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                        colorDepth = profile.vncColorDepth,
                    )
                }
                profile.isRdp -> {
                    val sshSessionId =
                        if (profile.rdpSshForward && profile.rdpSshProfileId != null) {
                            sshSessionManager.getSessionsForProfile(profile.rdpSshProfileId!!)
                                .firstOrNull { it.status.name == "CONNECTED" }
                                ?.sessionId
                        } else null
                    addRdpSession(
                        host = profile.host,
                        port = profile.rdpPort,
                        username = profile.rdpUsername.orEmpty(),
                        password = profile.rdpPassword.orEmpty(),
                        domain = profile.rdpDomain.orEmpty(),
                        sshForward = profile.rdpSshForward,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                        useNla = profile.rdpUseNla,
                        useKerberos = profile.rdpUseKerberos,
                        kdcUrl = profile.rdpKdcUrl,
                        colorDepth = profile.rdpColorDepth,
                        keyboardLayout = profile.keyboardLayout,
                        enableClipboard = profile.rdpClipboard,
                        audioMode = profile.rdpAudioMode,
                        sharedFolderUri = profile.rdpSharedFolderUri,
                        enableLocation = profile.rdpLocation,
                        enableCamera = profile.rdpCamera,
                        enableMicrophone = profile.rdpMicrophone,
                    )
                }
                profile.isSpice -> {
                    val sshSessionId =
                        if (profile.spiceSshForward && profile.spiceSshProfileId != null) {
                            sshSessionManager.getSessionsForProfile(profile.spiceSshProfileId!!)
                                .firstOrNull { it.status.name == "CONNECTED" }
                                ?.sessionId
                        } else null
                    addSpiceSession(
                        host = profile.host,
                        port = profile.spicePort ?: 5900,
                        password = profile.spicePassword,
                        sshForward = profile.spiceSshForward,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                        keyboardLayout = profile.keyboardLayout,
                        compression = profile.spiceCompression,
                    )
                }
                profile.isGlkvm -> {
                    val sshSessionId =
                        if (profile.glkvmSshForward && profile.glkvmSshProfileId != null) {
                            sshSessionManager.getSessionsForProfile(profile.glkvmSshProfileId!!)
                                .firstOrNull { it.status.name == "CONNECTED" }
                                ?.sessionId
                        } else null
                    addGlkvmSession(
                        host = profile.host,
                        port = profile.glkvmPort ?: 443,
                        user = profile.username,
                        password = profile.glkvmPassword,
                        targetLayout = profile.glkvmTargetLayout,
                        sshForward = profile.glkvmSshForward,
                        sshSessionId = sshSessionId,
                        profileId = profile.id,
                    )
                }
                else -> Log.w(
                    TAG,
                    "OpenRemoteDesktop: ${profile.label} is ${profile.connectionType}, not VNC/RDP/SPICE/GLKVM",
                )
            }
        }
    }

    /**
     * Transient user-facing messages from background tasks (desktop start
     * failures, etc.) that need to surface as a Toast/Snackbar. Collected
     * by DesktopScreen. SharedFlow with replay=0 so a screen rotation
     * doesn't re-fire the same message.
     */
    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    // --- "Open USB drive" in a VM (#287) — keyed by busid, up to
    // QemuManager.MAX_CONCURRENT_DRIVES concurrently OPENING/READY.
    val usbDriveSessions: StateFlow<Map<String, sh.haven.app.usb.UsbDriveVmManager.Status>> = usbDriveVmManager.sessions

    // Whether the persistent USB-helper appliance is provisioned (drives the
    // "Delete USB helper Linux" menu item; the appliance is kept across opens).
    private val _applianceProvisioned = MutableStateFlow(usbDriveVmManager.applianceProvisioned)
    val applianceProvisioned: StateFlow<Boolean> = _applianceProvisioned.asStateFlow()

    init {
        // Announce each drive's slow VM boot outcome on the snackbar (it then
        // auto-opens in Files at its mount) — tracked per busid so opening a
        // second drive doesn't re-fire the first one's message.
        viewModelScope.launch {
            var last = usbDriveVmManager.sessions.value.mapValues { it.value.phase }
            usbDriveVmManager.sessions.collect { byBusid ->
                _applianceProvisioned.value = usbDriveVmManager.applianceProvisioned
                byBusid.forEach { (busid, s) ->
                    if (s.phase != last[busid]) {
                        when (s.phase) {
                            sh.haven.app.usb.UsbDriveVmManager.Phase.READY ->
                                _userMessages.emit("USB drive mounted — opening it in Files.")
                            sh.haven.app.usb.UsbDriveVmManager.Phase.ERROR ->
                                _userMessages.emit("Couldn't open USB drive: ${s.error ?: "VM failed to start"}")
                            else -> {}
                        }
                    }
                }
                last = byBusid.mapValues { it.value.phase }
            }
        }
    }

    /** Delete the persistent USB-helper appliance; the next open re-provisions it. */
    fun deleteUsbAppliance() {
        viewModelScope.launch {
            usbDriveVmManager.deleteAppliance()
            _applianceProvisioned.value = usbDriveVmManager.applianceProvisioned
            _userMessages.emit("USB helper Linux deleted — the next USB-drive open will rebuild it once.")
        }
    }

    /**
     * Non-null while the user must choose between several attached USB
     * drives — the manual menu item has no deviceName, and resolveDrive
     * refuses to guess. The Manage screen renders this as a picker dialog.
     */
    data class UsbDrivePicker(
        val drives: List<sh.haven.core.usb.UsbDeviceInfo>,
        val writable: Boolean,
        /** true → the picker's taps open the live (route:"guest") session instead of the VM. */
        val live: Boolean = false,
    )
    private val _usbDrivePicker = MutableStateFlow<UsbDrivePicker?>(null)
    val usbDrivePicker: StateFlow<UsbDrivePicker?> = _usbDrivePicker.asStateFlow()

    fun dismissUsbDrivePicker() {
        _usbDrivePicker.value = null
    }

    /**
     * Non-null while the user must choose a mount route for a drive Android
     * has mounted itself (#603): browse it directly through the Files tab
     * (no VM), or commit to the Linux-VM boot. Shown every time — correlation
     * is a heuristic, so the choice isn't remembered.
     */
    data class UsbRouteChoice(
        val deviceName: String,
        val productName: String?,
        val match: sh.haven.app.usb.UsbMountMatch,
        val writable: Boolean,
    )
    private val _usbRouteChoice = MutableStateFlow<UsbRouteChoice?>(null)
    val usbRouteChoice: StateFlow<UsbRouteChoice?> = _usbRouteChoice.asStateFlow()

    fun dismissUsbRouteChoice() {
        _usbRouteChoice.value = null
    }

    /** Commit to the Linux-VM boot (the pre-#603 open path, unchanged). */
    fun openUsbDriveVm(deviceName: String?, writable: Boolean = false) {
        viewModelScope.launch {
            try {
                usbDriveVmManager.open(deviceName, writable)
                _userMessages.emit("Opening the USB drive in a Linux VM — this can take a few minutes; progress is shown below.")
            } catch (e: sh.haven.app.usb.UsbDriveVmManager.UsbVmException) {
                _userMessages.emit(e.message ?: "Couldn't open USB drive")
            }
        }
    }

    /** Open the Android-mounted volume directly in the Files tab — no VM boot. */
    fun openUsbDriveDirectly(choice: UsbRouteChoice) {
        _usbRouteChoice.value = null
        agentUiCommandBus.emit(
            sh.haven.core.data.agent.AgentUiCommand.NavigateToSftpPath("local", choice.match.volume.path),
        )
        val where = choice.match.volume.description ?: choice.match.volume.path
        _userMessages.tryEmit("Browsing $where directly — no VM needed.")
    }

    /**
     * Boot a VM that mounts the attached USB drive; its files appear as a
     * connection. When Android has already mounted the drive (#603), a route
     * choice is offered first; without a mount the VM path runs as before,
     * with a one-line why (ext4/GPT/LUKS are only readable through the VM).
     */
    fun openUsbDrive(deviceName: String? = null, writable: Boolean = false) {
        if (deviceName == null) {
            val drives = usbDriveVmManager.massStorageDevices()
            if (drives.size > 1) {
                _usbDrivePicker.value = UsbDrivePicker(drives, writable)
                return
            }
        }
        _usbDrivePicker.value = null
        viewModelScope.launch {
            val match = try {
                usbDriveVmManager.androidMount(deviceName)
            } catch (e: sh.haven.app.usb.UsbDriveVmManager.UsbVmException) {
                _userMessages.emit(e.message ?: "Couldn't open USB drive")
                return@launch
            }
            if (match != null) {
                val info = usbDriveVmManager.massStorageDevices().firstOrNull { it.deviceName == match.deviceName }
                _usbRouteChoice.value = UsbRouteChoice(match.deviceName, info?.productName, match, writable)
            } else {
                _userMessages.emit(
                    "Android hasn't mounted this drive — opening it in the Linux VM (the only way to read ext4/GPT/LUKS filesystems).",
                )
                openUsbDriveVm(deviceName, writable)
            }
        }
    }

    fun closeUsbDrive(busid: String) {
        viewModelScope.launch {
            usbDriveVmManager.close(busid)
            _userMessages.emit("USB drive VM closed.")
        }
    }

    // --- Live USB card via the UML guest (fast route) -----------------------
    // Same drive set as the VM route, but the card is served raw over NBD to a
    // UML guest that boots in seconds — ddrescue work, no filesystem mounting.

    val usbLiveSessions: StateFlow<Map<String, sh.haven.app.usb.UmlRecoveryManager.Status>> = umlRecoveryManager.sessions

    fun openUsbDriveLive(deviceName: String? = null, writable: Boolean = false) {
        if (deviceName == null) {
            val drives = umlRecoveryManager.massStorageDevices()
            if (drives.size > 1) {
                _usbDrivePicker.value = UsbDrivePicker(drives, writable, live = true)
                return
            }
        }
        _usbDrivePicker.value = null
        viewModelScope.launch {
            try {
                umlRecoveryManager.open(deviceName, writable)
                _userMessages.emit("Attaching the card live — open the \"USB: … (live)\" connection for the rescue console.")
            } catch (e: sh.haven.app.usb.UmlRecoveryManager.UmlRecoveryException) {
                _userMessages.emit(e.message ?: "Couldn't open the card live")
            }
        }
    }

    fun closeUsbLive(busid: String) {
        viewModelScope.launch {
            umlRecoveryManager.close(busid)
            _userMessages.emit("Live card session closed.")
        }
    }

    /** Unlock a LUKS-encrypted partition on an open USB-drive VM. */
    fun unlockUsbDrivePartition(busid: String, devicePath: String, passphrase: String) {
        viewModelScope.launch {
            try {
                usbDriveVmManager.unlockPartition(busid, devicePath, passphrase)
                _userMessages.emit("Partition unlocked.")
            } catch (e: sh.haven.app.usb.UsbDriveVmManager.UsbVmException) {
                _userMessages.emit(e.message ?: "Couldn't unlock the partition")
            }
        }
    }

    // --- System VM (#326) — a full QEMU x86_64 VM in the active distro,
    // viewed over VNC on loopback. One at a time (TCG + phone RAM). The
    // manager owns the lifecycle; this exposes its state + image store to
    // the Manage screen and auto-opens a VNC tab once the VM is up.

    val systemVmState: StateFlow<sh.haven.core.local.SystemVmManager.VmState?> get() = systemVmManager.state

    private val _systemVmImages = MutableStateFlow<List<sh.haven.core.local.SystemVmManager.VmImage>>(emptyList())
    val systemVmImages: StateFlow<List<sh.haven.core.local.SystemVmManager.VmImage>> = _systemVmImages.asStateFlow()

    /** True during an import or a boot (both slow, and both hold the manager mutex). */
    private val _systemVmBusy = MutableStateFlow(false)
    val systemVmBusy: StateFlow<Boolean> = _systemVmBusy.asStateFlow()

    /**
     * The import dialog's whole draft — open/closed AND the three fields —
     * lives here rather than in the composable, because a rotation recreates
     * the activity and took the dialog with it. `remember` loses it outright,
     * and `rememberSaveable` doesn't save it either: the composable holding it
     * is no longer in the composition when state is saved. A ViewModel survives
     * config changes by construction, which is the property this needs.
     *
     * The fields have to move together with the flag. Hoisting only the flag
     * was verified on-device to be WORSE than not hoisting at all: the dialog
     * came back looking intact with the arch silently reset to x86_64, which
     * for this field means an arm64 image gets recorded as x86_64 and then
     * never boots — the exact trap the dialog's own hint warns about. A dialog
     * that vanishes is at least an obvious loss.
     */
    private val _showSystemVmImport = MutableStateFlow(false)
    val showSystemVmImport: StateFlow<Boolean> = _showSystemVmImport.asStateFlow()

    private val _systemVmImportLabel = MutableStateFlow("")
    val systemVmImportLabel: StateFlow<String> = _systemVmImportLabel.asStateFlow()

    private val _systemVmImportSource = MutableStateFlow("")
    val systemVmImportSource: StateFlow<String> = _systemVmImportSource.asStateFlow()

    private val _systemVmImportArch = MutableStateFlow(sh.haven.core.local.VmArch.X86_64)
    val systemVmImportArch: StateFlow<sh.haven.core.local.VmArch> = _systemVmImportArch.asStateFlow()

    private val _systemVmImportGpuMode = MutableStateFlow(sh.haven.core.local.VmGpuMode.STD)
    val systemVmImportGpuMode: StateFlow<sh.haven.core.local.VmGpuMode> = _systemVmImportGpuMode.asStateFlow()

    private val _systemVmImportUefi = MutableStateFlow(false)
    val systemVmImportUefi: StateFlow<Boolean> = _systemVmImportUefi.asStateFlow()

    private val _systemVmImportTpm2 = MutableStateFlow(false)
    val systemVmImportTpm2: StateFlow<Boolean> = _systemVmImportTpm2.asStateFlow()

    private val _systemVmImportPortForwards = MutableStateFlow("")
    val systemVmImportPortForwards: StateFlow<String> = _systemVmImportPortForwards.asStateFlow()

    /** Hoisted draft for editing loopback TCP port forwards on an existing stored system-VM image (#934). */
    data class SystemVmPortsDraft(
        val imageId: String,
        val label: String,
        val spec: String,
    )

    private val _systemVmPortsDraft = MutableStateFlow<SystemVmPortsDraft?>(null)
    val systemVmPortsDraft: StateFlow<SystemVmPortsDraft?> = _systemVmPortsDraft.asStateFlow()

    // --- Desktop-manager dialog drafts -------------------------------------
    //
    // Same reason as the system-VM import draft below, and the same rule: flag
    // AND fields together, never the flag alone. These screens sit in a
    // HorizontalPager under a nav host that can leave the composition, so a
    // rotation takes any open dialog with it.
    //
    // AppWindowDialog and DesktopSetupDialog are deliberately NOT here yet:
    // their state is derived (from `initial`) or key-reset (the setup dialog's
    // port field re-initialises when the selected DE changes), and moving that
    // faithfully needs watching on a device rather than reasoning about it.

    /**
     * The app-window add/edit dialog's draft; null when closed. [editingId] is
     * the AppWindowDef being edited, or null for a new one — the add/edit
     * distinction has to travel with the draft, since it decides both the title
     * and whether Save updates or inserts.
     *
     * The caller builds the draft (the resolution presets that decide
     * [customMode] live with the UI), so this only stores and clears it.
     */
    data class AppWindowDraft(
        val editingId: String? = null,
        val label: String = "",
        val command: String = "",
        val fullscreen: Boolean = false,
        val runAsRoot: Boolean = false,
        val resToken: String? = null,
        val customMode: Boolean = false,
        val customRes: String = "",
        val scale: Float? = null,
    )

    private val _appWindowDraft = MutableStateFlow<AppWindowDraft?>(null)
    val appWindowDraft: StateFlow<AppWindowDraft?> = _appWindowDraft.asStateFlow()

    fun openAppWindowDialog(draft: AppWindowDraft) { _appWindowDraft.value = draft }

    fun setAppWindowDraft(draft: AppWindowDraft) { _appWindowDraft.value = draft }

    fun dismissAppWindowDialog() { _appWindowDraft.value = null }

    /**
     * The desktop-setup dialog: which DE it was opened for (null = closed) plus
     * its draft. The port seeds from the suggestion at open time, which is what
     * the old `rememberSaveable(selectedDe, suggestedVncPort)` amounted to — the
     * dialog is opened *for* a DE and neither key can change while it is up.
     */
    data class DesktopSetupDraft(
        val password: String = "haven",
        val shellCmd: String = "/bin/sh",
        val portText: String = "",
        val addons: Set<ProotManager.DesktopAddon> = emptySet(),
    )

    private val _setupDesktopDe = MutableStateFlow<ProotManager.DesktopEnvironment?>(null)
    val setupDesktopDe: StateFlow<ProotManager.DesktopEnvironment?> = _setupDesktopDe.asStateFlow()

    private val _desktopSetupDraft = MutableStateFlow(DesktopSetupDraft())
    val desktopSetupDraft: StateFlow<DesktopSetupDraft> = _desktopSetupDraft.asStateFlow()

    fun openDesktopSetup(de: ProotManager.DesktopEnvironment, suggestedVncPort: Int) {
        _desktopSetupDraft.value = DesktopSetupDraft(portText = suggestedVncPort.toString())
        _setupDesktopDe.value = de
    }

    fun setDesktopSetupDraft(draft: DesktopSetupDraft) { _desktopSetupDraft.value = draft }

    fun dismissDesktopSetup() {
        _setupDesktopDe.value = null
        _desktopSetupDraft.value = DesktopSetupDraft()
    }

    private val _showInstalledApps = MutableStateFlow(false)
    val showInstalledApps: StateFlow<Boolean> = _showInstalledApps.asStateFlow()

    fun setShowInstalledApps(open: Boolean) { _showInstalledApps.value = open }

    /** Non-null while the Custom (X11) command dialog is open; the value is "also start the desktop after saving" (#361). */
    private val _customCmdStartAfter = MutableStateFlow<Boolean?>(null)
    val customCmdStartAfter: StateFlow<Boolean?> = _customCmdStartAfter.asStateFlow()

    private val _customCmdDraft = MutableStateFlow("")
    val customCmdDraft: StateFlow<String> = _customCmdDraft.asStateFlow()

    fun openCustomCmdDialog(initial: String, startAfterSave: Boolean) {
        _customCmdDraft.value = initial
        _customCmdStartAfter.value = startAfterSave
    }

    fun setCustomCmdDraft(value: String) { _customCmdDraft.value = value }

    fun dismissCustomCmdDialog() {
        _customCmdStartAfter.value = null
        _customCmdDraft.value = ""
    }

    /** The bring-your-own-rootfs import dialog's draft (#284). */
    data class ImportRootfsDraft(
        val id: String = "",
        val label: String = "",
        val source: String = "",
        val family: sh.haven.core.local.proot.PackageFamily = sh.haven.core.local.proot.PackageFamily.APT,
    )

    private val _showImportRootfs = MutableStateFlow(false)
    val showImportRootfs: StateFlow<Boolean> = _showImportRootfs.asStateFlow()

    private val _importRootfsDraft = MutableStateFlow(ImportRootfsDraft())
    val importRootfsDraft: StateFlow<ImportRootfsDraft> = _importRootfsDraft.asStateFlow()

    fun openImportRootfs() {
        _importRootfsDraft.value = ImportRootfsDraft()
        _showImportRootfs.value = true
    }

    fun setImportRootfsDraft(draft: ImportRootfsDraft) { _importRootfsDraft.value = draft }

    fun dismissImportRootfs() {
        _showImportRootfs.value = false
        _importRootfsDraft.value = ImportRootfsDraft()
    }

    /** Draft state for the daemonless OCI / Docker image pull dialog (#863). */
    data class PullOciImageDraft(
        val imageReference: String = "",
        val id: String = "",
        val label: String = "",
        val idManuallyEdited: Boolean = false,
        val labelManuallyEdited: Boolean = false,
        val archOverride: sh.haven.core.local.proot.Arch? = null,
        val familyOverride: sh.haven.core.local.proot.PackageFamily? = null,
        val error: String? = null,
    )

    private val _showPullOciImage = MutableStateFlow(false)
    val showPullOciImage: StateFlow<Boolean> = _showPullOciImage.asStateFlow()

    private val _pullOciImageDraft = MutableStateFlow(PullOciImageDraft())
    val pullOciImageDraft: StateFlow<PullOciImageDraft> = _pullOciImageDraft.asStateFlow()

    fun openPullOciImage() {
        _pullOciImageDraft.value = PullOciImageDraft()
        _showPullOciImage.value = true
    }

    fun setPullOciImageDraft(draft: PullOciImageDraft) {
        _pullOciImageDraft.value = draft.copy(error = null)
    }

    fun updatePullOciReference(rawReference: String) {
        val current = _pullOciImageDraft.value
        val trimmed = rawReference.trim()
        if (trimmed.isEmpty()) {
            _pullOciImageDraft.value = current.copy(
                imageReference = "",
                id = if (current.idManuallyEdited) current.id else "",
                label = if (current.labelManuallyEdited) current.label else "",
                error = null,
            )
            return
        }
        val parsed = runCatching { sh.haven.core.local.proot.OciImageRef.parse(trimmed) }
        val ref = parsed.getOrNull()
        _pullOciImageDraft.value = current.copy(
            imageReference = trimmed,
            id = if (current.idManuallyEdited || ref == null) current.id else ref.suggestedDistroSlug(),
            label = if (current.labelManuallyEdited || ref == null) current.label else ref.suggestedLabel(),
            error = parsed.exceptionOrNull()?.message,
        )
    }

    fun dismissPullOciImage() {
        _showPullOciImage.value = false
        _pullOciImageDraft.value = PullOciImageDraft()
    }

    fun confirmPullOciImage() {
        val draft = _pullOciImageDraft.value
        val ref = try {
            sh.haven.core.local.proot.OciImageRef.parse(draft.imageReference)
        } catch (e: IllegalArgumentException) {
            _pullOciImageDraft.value = draft.copy(error = e.message ?: "Invalid OCI image reference.")
            return
        }
        val slug = draft.id.trim().ifEmpty { ref.suggestedDistroSlug() }
        if (!slug.matches(Regex("[a-z0-9][a-z0-9._-]*"))) {
            _pullOciImageDraft.value = draft.copy(
                error = "Distro id must be lowercase letters, digits, ., _, or -.",
            )
            return
        }
        val label = draft.label.trim().ifEmpty { ref.suggestedLabel() }
        val arch = draft.archOverride
        val family = draft.familyOverride
        dismissPullOciImage()
        prootManager.launchInstall {
            try {
                prootManager.pullOciRootfs(
                    imageReference = ref.rawReference,
                    id = slug,
                    label = label,
                    familyOverride = family,
                    archOverride = arch,
                )
            } catch (e: Exception) {
                Log.e(TAG, "pullOciRootfs: $slug threw", e)
            }
        }
    }

    // --- OCI / Docker container & Compose lifecycle (#863) ---

    data class OciContainerLogDialogState(
        val containerId: String,
        val containerName: String,
        val lines: List<String>,
        val processes: List<sh.haven.core.local.OciContainerProcess> = emptyList(),
    )

    val ociContainersMap: StateFlow<Map<String, sh.haven.core.local.OciContainerStatus>>
        get() = prootManager.ociContainerManager.containers

    private val _ociContainerLogsDialog = MutableStateFlow<OciContainerLogDialogState?>(null)
    val ociContainerLogsDialog: StateFlow<OciContainerLogDialogState?> = _ociContainerLogsDialog.asStateFlow()

    private val _ociRunDialog = MutableStateFlow<sh.haven.core.local.OciContainerRunDraft?>(null)
    val ociRunDialog: StateFlow<sh.haven.core.local.OciContainerRunDraft?> = _ociRunDialog.asStateFlow()

    fun activeDistroOciImageRef(distroId: String): String? =
        runCatching { prootManager.readOciMetadata(distroId)?.imageRef?.takeIf { it.isNotBlank() } }
            .getOrNull()

    fun openRunActiveOciDistroDialog() {
        val distroId = prootManager.activeDistroId
        _ociRunDialog.value = prootManager.ociContainerManager.defaultRunDraftForDistro(distroId)
    }

    fun updateRunOciContainerDraft(
        name: String? = null,
        command: String? = null,
        portsSpec: String? = null,
    ) {
        _ociRunDialog.update { cur ->
            cur?.copy(
                name = name ?: cur.name,
                command = command ?: cur.command,
                portsSpec = portsSpec ?: cur.portsSpec,
            )
        }
    }

    fun dismissRunOciContainerDialog() {
        _ociRunDialog.value = null
    }

    fun confirmRunOciContainer() {
        val draft = _ociRunDialog.value ?: return
        val parsedPorts = try {
            sh.haven.core.local.OciContainerManager.parsePortMappingsSpec(draft.portsSpec)
        } catch (e: Exception) {
            viewModelScope.launch {
                _userMessages.emit("Invalid port relays: ${e.message}")
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                prootManager.ociContainerManager.createContainerFromDistro(
                    distroId = draft.distroId,
                    name = draft.name,
                    commandOverride = draft.command,
                    ports = parsedPorts,
                    autoStart = true,
                )
            }.onSuccess {
                _ociRunDialog.value = null
            }.onFailure {
                _userMessages.emit("Couldn't start container: ${it.message}")
            }
        }
    }

    fun runActiveOciDistroContainer() {
        val distroId = prootManager.activeDistroId
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                prootManager.ociContainerManager.createContainerFromDistro(
                    distroId = distroId,
                    autoStart = true,
                )
            }.onFailure {
                _userMessages.emit("Couldn't start container: ${it.message}")
            }
        }
    }

    fun startOciContainer(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { prootManager.ociContainerManager.startContainer(id) }
                .onFailure { _userMessages.emit("Couldn't start container: ${it.message}") }
        }
    }

    fun stopOciContainer(id: String, forceKill: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { prootManager.ociContainerManager.stopContainer(id, forceKill = forceKill) }
                .onFailure { _userMessages.emit("Couldn't stop container: ${it.message}") }
        }
    }

    fun removeOciContainer(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { prootManager.ociContainerManager.removeContainer(id, force = true) }
                .onSuccess {
                    if (_ociContainerLogsDialog.value?.containerId == id) {
                        _ociContainerLogsDialog.value = null
                    }
                }
                .onFailure { _userMessages.emit("Couldn't remove container: ${it.message}") }
        }
    }

    fun openOciContainerLogs(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val mgr = prootManager.ociContainerManager
            val st = mgr.resolveContainer(id) ?: return@launch
            val lines = runCatching { mgr.readLogs(st.spec.id, tailLines = 200) }.getOrDefault(emptyList())
            val procs = runCatching { mgr.listContainerProcesses(st.spec.id) }.getOrDefault(emptyList())
            _ociContainerLogsDialog.value = OciContainerLogDialogState(
                containerId = st.spec.id,
                containerName = st.spec.name,
                lines = lines,
                processes = procs,
            )
        }
    }

    fun refreshOciContainerLogs() {
        val cur = _ociContainerLogsDialog.value ?: return
        openOciContainerLogs(cur.containerId)
    }

    fun dismissOciContainerLogs() {
        _ociContainerLogsDialog.value = null
    }

    /** The custom-binds editor's rows as (host, guest) pairs — a plain list, replaced wholesale on each edit. */
    private val _showCustomBinds = MutableStateFlow(false)
    val showCustomBinds: StateFlow<Boolean> = _showCustomBinds.asStateFlow()

    private val _customBindsDraft = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val customBindsDraft: StateFlow<List<Pair<String, String>>> = _customBindsDraft.asStateFlow()

    fun openCustomBinds(initial: List<sh.haven.core.local.proot.CustomBind>) {
        _customBindsDraft.value = initial.map { it.host to it.guest }
        _showCustomBinds.value = true
    }

    fun setCustomBindsDraft(rows: List<Pair<String, String>>) { _customBindsDraft.value = rows }

    fun dismissCustomBinds() {
        _showCustomBinds.value = false
        _customBindsDraft.value = emptyList()
    }

    private val _showUsbWritableConfirm = MutableStateFlow(false)
    val showUsbWritableConfirm: StateFlow<Boolean> = _showUsbWritableConfirm.asStateFlow()

    fun setShowUsbWritableConfirm(open: Boolean) { _showUsbWritableConfirm.value = open }

    /** The distro a delete confirmation is currently asking about — the target has to survive with the flag, or the dialog returns pointing at nothing. */
    private val _distroPendingDelete = MutableStateFlow<sh.haven.core.local.proot.Distro?>(null)
    val distroPendingDelete: StateFlow<sh.haven.core.local.proot.Distro?> = _distroPendingDelete.asStateFlow()

    fun setDistroPendingDelete(distro: sh.haven.core.local.proot.Distro?) { _distroPendingDelete.value = distro }

    /**
     * A distro add the confirm dialog is currently asking about (#620). Tapping
     * "+ <name> (~MB)" in the distro dropdown downloads a few hundred MB, so it
     * goes through a confirm first, mirroring [distroPendingDelete]. Holds the
     * target (and the arch for emulated foreign adds) so the dialog can act on it.
     */
    sealed interface PendingAdd {
        data class Native(val distro: Distro) : PendingAdd
        data class Foreign(val distro: Distro, val arch: sh.haven.core.local.proot.Arch) : PendingAdd
    }

    private val _distroPendingAdd = MutableStateFlow<PendingAdd?>(null)
    val distroPendingAdd: StateFlow<PendingAdd?> = _distroPendingAdd.asStateFlow()

    fun requestAddDistro(distro: Distro) { _distroPendingAdd.value = PendingAdd.Native(distro) }

    fun requestAddForeignDistro(distro: Distro, arch: sh.haven.core.local.proot.Arch) {
        _distroPendingAdd.value = PendingAdd.Foreign(distro, arch)
    }

    fun dismissDistroPendingAdd() { _distroPendingAdd.value = null }

    fun confirmDistroPendingAdd() {
        when (val pending = _distroPendingAdd.value) {
            is PendingAdd.Native -> addDistro(pending.distro)
            is PendingAdd.Foreign -> addForeignDistro(pending.distro, pending.arch)
            null -> {}
        }
        _distroPendingAdd.value = null
    }

    fun openSystemVmImport() { _showSystemVmImport.value = true }

    fun setSystemVmImportLabel(value: String) { _systemVmImportLabel.value = value }

    fun setSystemVmImportSource(value: String) { _systemVmImportSource.value = value }

    fun setSystemVmImportArch(value: sh.haven.core.local.VmArch) { _systemVmImportArch.value = value }

    fun setSystemVmImportGpuMode(value: sh.haven.core.local.VmGpuMode) { _systemVmImportGpuMode.value = value }

    fun setSystemVmImportUefi(value: Boolean) { _systemVmImportUefi.value = value }

    fun setSystemVmImportTpm2(value: Boolean) { _systemVmImportTpm2.value = value }

    fun setSystemVmImportPortForwards(value: String) { _systemVmImportPortForwards.value = value }

    /** Closes the dialog and clears the draft, so the next open starts clean rather than resurrecting a cancelled one. */
    fun dismissSystemVmImport() {
        _showSystemVmImport.value = false
        _systemVmImportLabel.value = ""
        _systemVmImportSource.value = ""
        _systemVmImportArch.value = sh.haven.core.local.VmArch.X86_64
        _systemVmImportGpuMode.value = sh.haven.core.local.VmGpuMode.STD
        _systemVmImportUefi.value = false
        _systemVmImportTpm2.value = false
        _systemVmImportPortForwards.value = ""
    }

    /** Validates the current import draft (including port forwards) before dismissing and launching the import. */
    fun confirmSystemVmImport() {
        val forwards = try {
            sh.haven.core.local.VmPortForward.parseList(_systemVmImportPortForwards.value)
        } catch (e: IllegalArgumentException) {
            viewModelScope.launch { _userMessages.emit(e.message ?: "Invalid port-forwarding rule") }
            return
        }
        val label = _systemVmImportLabel.value.trim()
        val source = _systemVmImportSource.value.trim()
        val arch = _systemVmImportArch.value
        val gpuMode = _systemVmImportGpuMode.value
        val uefi = _systemVmImportUefi.value
        val tpm2 = _systemVmImportTpm2.value
        dismissSystemVmImport()
        importSystemVmImage(
            label = label,
            source = source,
            arch = arch,
            gpuMode = gpuMode,
            uefi = uefi,
            tpm2 = tpm2,
            portForwards = forwards,
        )
    }

    fun openSystemVmPortsDialog(image: sh.haven.core.local.SystemVmManager.VmImage) {
        _systemVmPortsDraft.value = SystemVmPortsDraft(
            imageId = image.id,
            label = image.label,
            spec = sh.haven.core.local.VmPortForward.serializeList(image.portForwards),
        )
    }

    fun updateSystemVmPortsDraft(spec: String) {
        _systemVmPortsDraft.value = _systemVmPortsDraft.value?.copy(spec = spec)
    }

    fun dismissSystemVmPortsDialog() {
        _systemVmPortsDraft.value = null
    }

    fun saveSystemVmPortsDraft() {
        val draft = _systemVmPortsDraft.value ?: return
        val forwards = try {
            sh.haven.core.local.VmPortForward.parseList(draft.spec)
        } catch (e: IllegalArgumentException) {
            viewModelScope.launch { _userMessages.emit(e.message ?: "Invalid port-forwarding rule") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                systemVmManager.updateImageOptions(id = draft.imageId, portForwards = forwards)
                refreshSystemVmImages()
                _systemVmPortsDraft.value = null
            } catch (e: Exception) {
                _userMessages.emit(e.message ?: "Couldn't save port forwards")
            }
        }
    }

    init {
        viewModelScope.launch(Dispatchers.IO) { refreshSystemVmImages() }
    }

    private fun refreshSystemVmImages() {
        _systemVmImages.value = runCatching { systemVmManager.listImages() }.getOrDefault(emptyList())
    }

    /**
     * Import a bootable disk image ([source] = http(s) URL or on-device path),
     * normalised to qcow2. [arch] is the guest CPU the image holds — recorded
     * with it, since a qcow2 doesn't say and the boot silently hangs on the
     * wrong target.
     */
    fun importSystemVmImage(
        label: String,
        source: String,
        arch: sh.haven.core.local.VmArch,
        gpuMode: sh.haven.core.local.VmGpuMode = sh.haven.core.local.VmGpuMode.STD,
        uefi: Boolean = false,
        tpm2: Boolean = false,
        portForwards: List<sh.haven.core.local.VmPortForward> = emptyList(),
    ) {
        val id = label.lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-')
        if (id.isEmpty()) {
            viewModelScope.launch { _userMessages.emit("Give the image a name (letters/digits).") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _systemVmBusy.value = true
            try {
                systemVmManager.importImage(
                    id = id,
                    label = label.ifBlank { id },
                    source = source.trim(),
                    arch = arch,
                    gpuMode = gpuMode,
                    uefi = uefi,
                    tpm2 = tpm2,
                    portForwards = portForwards,
                )
                refreshSystemVmImages()
                _userMessages.emit("Imported \"$label\".")
            } catch (e: Exception) {
                _userMessages.emit(e.message ?: "Couldn't import the image")
            } finally {
                _systemVmBusy.value = false
            }
        }
    }

    /** Install QEMU 11.1.3 + virglrenderer (Venus socket bridge) into `/opt/qemu11` in the active distro (#829). */
    fun upgradeSystemVmQemu11() {
        viewModelScope.launch(Dispatchers.IO) {
            _systemVmBusy.value = true
            try {
                val status = systemVmManager.upgradeQemu11()
                val suffix = if (status.installSource?.startsWith("prebuilt") == true) " (prebuilt)" else ""
                _userMessages.emit("Installed ${status.qemuVersion ?: "QEMU 11"} + virgl in /opt/qemu11$suffix.")
            } catch (e: Exception) {
                _userMessages.emit(e.message ?: "Couldn't upgrade QEMU 11 + virgl")
            } finally {
                _systemVmBusy.value = false
            }
        }
    }

    /** Boot a stored image and, once its VNC server is up, open a viewer tab on it. */
    fun startSystemVm(imageId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _systemVmBusy.value = true
            try {
                val st = systemVmManager.startImage(imageId)
                val port = st.vncPort
                if (st.status == sh.haven.core.local.SystemVmManager.Status.RUNNING && port != null) {
                    addVncSession(host = "127.0.0.1", port = port, password = null, colorDepth = "BPP_24_TRUE")
                }
            } catch (e: Exception) {
                _userMessages.emit(e.message ?: "Couldn't start the VM")
            } finally {
                _systemVmBusy.value = false
            }
        }
    }

    fun stopSystemVm() {
        viewModelScope.launch(Dispatchers.IO) { systemVmManager.stop() }
    }

    fun deleteSystemVmImage(
        imageId: String,
        authTitle: String = "Delete locked item",
        authSubtitle: String = imageId,
    ) {
        viewModelScope.launch {
            val key = sh.haven.core.data.preferences.ProtectedItemKey.systemVm(imageId)
            if (preferencesRepository.isItemLocked(key)) {
                val authorized = sh.haven.core.data.preferences.ProtectedItemKey.authorizeProtectedMutation(
                    currentlyLocked = true,
                    biometricGate = biometricGate,
                    promptTitle = authTitle,
                    promptSubtitle = authSubtitle,
                )
                if (!authorized) return@launch
            }
            withContext(Dispatchers.IO) {
                systemVmManager.deleteImage(imageId)
                refreshSystemVmImages()
            }
            preferencesRepository.clearProtectedItem(key)
        }
    }

    private val _tabs = MutableStateFlow<List<DesktopTab>>(emptyList())
    val tabs: StateFlow<List<DesktopTab>> = _tabs.asStateFlow()

    private val _activeTabIndex = MutableStateFlow(0)
    val activeTabIndex: StateFlow<Int> = _activeTabIndex.asStateFlow()

    /** The currently active tab, derived for convenience. */
    val activeTab: StateFlow<DesktopTab?> = combine(_tabs, _activeTabIndex) { tabs, idx ->
        tabs.getOrNull(idx)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Whether the active tab is connected (used to disable pager swipe). */
    val activeTabConnected: StateFlow<Boolean> = combine(_tabs, _activeTabIndex) { tabs, idx ->
        tabs.getOrNull(idx)?.connected?.value == true
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // --- Tab management ---

    /**
     * Test seam: install [tab] as the sole active tab without a live connect,
     * so the input-ordering of the typing verbs can be asserted against a mock
     * client (#700). Production tab creation goes through addVncSession et al.
     */
    @androidx.annotation.VisibleForTesting
    internal fun addTabForTest(tab: DesktopTab) {
        _tabs.value = listOf(tab)
        _activeTabIndex.value = 0
    }

    @androidx.annotation.VisibleForTesting
    internal fun addTabsForTest(vararg tabs: DesktopTab) {
        _tabs.value = tabs.toList()
        _activeTabIndex.value = 0
    }

    fun selectTab(index: Int) {
        val tabs = _tabs.value
        if (index in tabs.indices) {
            pauseAllExcept(index)
            _activeTabIndex.value = index
        }
    }

    fun moveTab(fromIndex: Int, direction: Int) {
        val tabs = _tabs.value.toMutableList()
        val toIndex = fromIndex + direction
        if (fromIndex !in tabs.indices || toIndex !in tabs.indices) return
        val tab = tabs.removeAt(fromIndex)
        tabs.add(toIndex, tab)
        _tabs.value = tabs
        if (_activeTabIndex.value == fromIndex) _activeTabIndex.value = toIndex
        else if (_activeTabIndex.value == toIndex) _activeTabIndex.value = fromIndex
    }

    /**
     * User dismissed the bandwidth-suggestion banner — clear it; the
     * session-side bandwidthSuggestionFired flag stops it re-firing.
     */
    fun dismissBandwidthSuggestion(tabId: String) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } as? DesktopTab.Vnc ?: return
        tab._bandwidthSuggestion.value = null
    }

    /**
     * User accepted the bandwidth-suggestion banner — persist the new
     * colour depth on the profile (if any), close the existing tab, and
     * reconnect with the new depth.
     */
    fun acceptBandwidthSuggestion(tabId: String) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } as? DesktopTab.Vnc ?: return
        val newDepth = tab._bandwidthSuggestion.value ?: return
        val pid = tab.profileId
        viewModelScope.launch(Dispatchers.IO) {
            if (pid != null) {
                connectionRepository.getById(pid)?.let { existing ->
                    if (existing.vncColorDepth != newDepth) {
                        connectionRepository.save(existing.copy(vncColorDepth = newDepth))
                    }
                }
            }
            // Snapshot before close, since closeTab disposes the tab.
            val host = tab.originalHost.ifEmpty { return@launch }
            val port = tab.originalPort
            val username = tab.originalUsername
            val password = tab.originalPassword
            val sshForward = tab.sshForward
            val sshSessionId = tab.sshSessionId
            withContext(Dispatchers.Main) { closeTab(tabId) }
            addVncSession(
                host = host,
                port = port,
                password = password,
                username = username,
                sshForward = sshForward,
                sshSessionId = sshSessionId,
                profileId = pid,
                colorDepth = newDepth,
            )
        }
    }

    /**
     * Reconnect a tab that hit "connection lost" (e.g. no server listening),
     * from the inline Retry button — so a dead desktop isn't a long-press dead
     * end (#121, KoriKraut). Profile-backed tabs re-run the full connect via the
     * AgentUiCommand bus (same path a tap uses), which re-establishes the SSH
     * tunnel with a fresh session instead of reusing the torn-down one. Ad-hoc
     * VNC tabs (no profile) fall back to re-dialling the saved original params,
     * mirroring [acceptBandwidthSuggestion].
     */
    fun retryTab(tabId: String) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } ?: return
        val profileId = when (tab) {
            is DesktopTab.Vnc -> tab.profileId
            is DesktopTab.Rdp -> tab.profileId
            is DesktopTab.Spice -> tab.profileId
            is DesktopTab.Glkvm -> tab.profileId
            else -> null
        }
        if (profileId != null) {
            closeTab(tabId)
            agentUiCommandBus.emit(
                sh.haven.core.data.agent.AgentUiCommand.ConnectProfile(profileId),
            )
            return
        }
        // Ad-hoc VNC tab with no backing profile — re-dial the original params.
        if (tab is DesktopTab.Vnc) {
            val host = tab.originalHost.ifEmpty { return }
            val port = tab.originalPort
            val username = tab.originalUsername
            val password = tab.originalPassword
            val sshForward = tab.sshForward
            val sshSessionId = tab.sshSessionId
            val colorDepth = tab.colorDepth
            closeTab(tabId)
            addVncSession(
                host = host,
                port = port,
                password = password,
                username = username,
                sshForward = sshForward,
                sshSessionId = sshSessionId,
                profileId = null,
                colorDepth = colorDepth,
            )
        }
    }

    fun closeTab(tabId: String) {
        val tabs = _tabs.value.toMutableList()
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index < 0) return
        val tab = tabs.removeAt(index)
        disconnectTab(tab)
        _tabs.value = tabs
        if (_activeTabIndex.value >= tabs.size && tabs.isNotEmpty()) {
            _activeTabIndex.value = tabs.size - 1
        }
        pauseAllExcept(_activeTabIndex.value)
    }

    // --- Tab deduplication ---

    /**
     * Find an existing tab matching a connection. Matches by profileId first,
     * then by host:port for VNC or host:port:username for RDP.
     * Returns the tab index, or -1 if not found.
     */
    private fun findExistingTab(
        profileId: String?,
        host: String,
        port: Int,
        protocol: String,
        username: String? = null,
    ): Int {
        val tabs = _tabs.value
        // Match by profileId if available
        if (profileId != null) {
            val idx = tabs.indexOfFirst { tab ->
                when (tab) {
                    is DesktopTab.Vnc -> tab.profileId == profileId
                    is DesktopTab.Rdp -> tab.profileId == profileId
                    is DesktopTab.Spice -> tab.profileId == profileId
                    is DesktopTab.Glkvm -> tab.profileId == profileId
                    else -> false
                }
            }
            if (idx >= 0) return idx
        }
        // Match by host+port (and username for RDP)
        return tabs.indexOfFirst { tab ->
            when {
                protocol == "VNC" && tab is DesktopTab.Vnc && tab.profileId == null ->
                    tab.label == "$host:$port"
                protocol == "RDP" && tab is DesktopTab.Rdp && tab.profileId == null ->
                    tab.label == "$host:$port"
                protocol == "SPICE" && tab is DesktopTab.Spice && tab.profileId == null ->
                    tab.label == "$host:$port"
                protocol == "GLKVM" && tab is DesktopTab.Glkvm && tab.profileId == null ->
                    tab.label == "$host:$port"
                else -> false
            }
        }
    }

    // --- VNC sessions ---

    fun addVncSession(
        host: String,
        port: Int,
        password: String?,
        username: String? = null,
        sshForward: Boolean = false,
        sshSessionId: String? = null,
        profileId: String? = null,
        colorDepth: String = "BPP_24_TRUE",
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            // Deduplicate: if a tab for the same connection exists, reuse or replace
            val existingIdx = findExistingTab(profileId, host, port, "VNC")
            if (existingIdx >= 0) {
                val existing = _tabs.value[existingIdx]
                if (existing.connected.value) {
                    // Already connected — just switch to it
                    pauseAllExcept(existingIdx)
                    _activeTabIndex.value = existingIdx
                    return@launch
                }
                // Disconnected/errored — close old tab before creating new one
                closeTab(existing.id)
            }

            val label = resolveLabel(profileId) ?: "$host:$port"
            val colorTag = resolveColorTag(profileId)
            val tabId = UUID.randomUUID().toString()

            // Per-tab live state, declared up front so the tab can be shown in
            // a connecting state (connected=false, no frame) before the
            // synchronous handshake runs — mirroring RDP, which previously was
            // the only protocol to show "connecting".
            val connected = MutableStateFlow(false)
            val frame = MutableStateFlow<Bitmap?>(null)
            val error = MutableStateFlow<String?>(null)
            val cursor = MutableStateFlow<CursorOverlay?>(null)
            val pointerPos = MutableStateFlow(0 to 0)
            val bandwidthSuggestion = MutableStateFlow<String?>(null)
            val remoteClipboard = MutableStateFlow<String?>(null)

            // Hoisted out of try so the catch / onError can clean it up
            // when the dial fails (#121). tunnelLease owns the forward +
            // dependent release + the parent-gone teardown callback.
            var tunnelLease: SshSessionManager.TunnelLease? = null
            var tabAdded = false
            try {
                val actualHost: String
                val actualPort: Int
                // WireGuard / Tailscale TunneledConnection — non-null when
                // the profile has tunnelConfigId set and we're not going
                // through SSH RemoteForward instead.
                var tunneledConn: TunneledConnection? = null

                if (sshForward && sshSessionId != null) {
                    val sshClient = findSshClient(sshSessionId)
                        ?: throw IllegalStateException("SSH session not found")
                    // Forward target as seen FROM the SSH server. When the VNC
                    // server is the jump host itself (#104: wayvnc binds
                    // loopback only, and dialing the host's own external
                    // address back through sshd hits ECONNREFUSED), the target
                    // must be 127.0.0.1 — detected by the VNC host matching
                    // the jump profile's host. Any OTHER value is a distinct
                    // machine behind the jump host and must be honoured
                    // verbatim; hardcoding loopback here sent every jump-host
                    // topology to the wrong machine (#538). RDP/SPICE below
                    // already pass the host through.
                    val jumpHost = profileId?.let { pid ->
                        connectionRepository.getById(pid)?.vncSshProfileId
                            ?.let { connectionRepository.getById(it)?.host }
                    }
                    val target = vncForwardTarget(host, jumpHost)
                    val lp = sshClient.setPortForwardingL("127.0.0.1", 0, target, port)
                    actualHost = "127.0.0.1"
                    actualPort = lp
                    Log.d(TAG, "VNC SSH tunnel: localhost:$lp -> ${LogRedact.of(target)}:$port (via ${LogRedact.of(host)})")
                    // Tie this tab to the SSH session: if the SSH is torn down
                    // for any reason (Connections-list disconnect, network
                    // death, jump cascade), the lease fires and closes the tab
                    // instead of leaving it over a dead pipe (#121).
                    if (profileId != null) {
                        tunnelLease = sshSessionManager.acquireTunnelLease(
                            sessionId = sshSessionId,
                            dependentProfileId = profileId,
                            localForwardPort = lp,
                        ) { viewModelScope.launch { closeTab(tabId) } }
                    }
                } else {
                    actualHost = host
                    actualPort = port
                    // Route via the profile's tunnel (any TunnelConfigType),
                    // then its legacy SOCKS5/HTTP proxy columns. Returns null
                    // only when neither is configured; the caller then falls
                    // through to a direct kernel-socket dial in client.start.
                    if (profileId != null) {
                        val profile = connectionRepository.getById(profileId)
                        if (profile != null) {
                            tunneledConn = tunnelResolver.dial(profile, actualHost, actualPort, 30_000)
                            if (tunneledConn != null) {
                                val route = profile.tunnelConfigId?.let { "tunnel $it" } ?: "legacy proxy"
                                Log.d(TAG, "VNC dialed via $route -> $actualHost:$actualPort")
                            }
                        }
                    }
                }

                val isLocalGuest = profileId == null &&
                    !sshForward &&
                    (host == "localhost" || host == "127.0.0.1")

                val config = VncConfig().apply {
                    this.colorDepth = runCatching { ColorDepth.valueOf(colorDepth) }
                        .getOrDefault(ColorDepth.BPP_24_TRUE)
                    shared = true
                    if (!password.isNullOrEmpty()) passwordSupplier = { password }
                    if (!username.isNullOrEmpty()) usernameSupplier = { username }
                    onScreenUpdate = { bitmap -> frame.value = bitmap }
                    onCursorUpdate = { bmp, hx, hy ->
                        cursor.value = if (bmp == null) null else CursorOverlay(bmp, hx, hy)
                    }
                    onBandwidthSuggestion = { suggested ->
                        // Only surface if the global preference is on. If
                        // the user's already dismissed the banner this
                        // session, the StateFlow is set to null and the
                        // session-side flag (bandwidthSuggestionFired)
                        // prevents re-firing.
                        viewModelScope.launch {
                            if (preferencesRepository.bandwidthAutoSuggest.first()) {
                                bandwidthSuggestion.value = suggested.name
                            }
                        }
                    }
                    onError = { e ->
                        Log.e(TAG, "VNC error on tab $tabId", e)
                        error.value = describeVncError(e, host, port)
                        connected.value = false
                        desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR, label = label)
                        // VncClient.start() catches setup failures (e.g. the
                        // handshake EOF when no VNC server is listening behind
                        // the SSH forward) and routes them here instead of
                        // throwing, so the catch block below never runs for
                        // them — and a mid-session drop lands here too. Release
                        // the SSH tunnel (lease) + any WG/Tailscale dependent so
                        // nothing is left orphaned with a green dot (#121).
                        // Idempotent, so the later disconnectTab stays safe.
                        tunnelLease?.close()
                        releaseSshTunnelDependent(profileId)
                    }
                    onRemoteClipboard = { text ->
                        // Length only. A clipboard is where a password manager puts
                        // the password, and this line put 50 characters of it in
                        // logcat for anyone who reads a bug report (#518).
                        Log.d(TAG, "VNC clipboard ($tabId): ${text.length} chars")
                        if (text.isNotEmpty()) {
                            // #718: local PRoot desktops run on the user's own device,
                            // so copying inside the local guest should always populate
                            // the Android clipboard; remote VNC hosts remain gated on
                            // `remoteClipboardToLocalEnabled` (security-review #15).
                            if (isLocalGuest) {
                                remoteClipboard.value = text
                            } else {
                                viewModelScope.launch {
                                    if (preferencesRepository.remoteClipboardToLocalEnabled.first()) {
                                        remoteClipboard.value = text
                                    }
                                }
                            }
                        }
                    }
                }

                val client = VncClient(config)

                // Add the tab now (connected=false) so the Desktop screen
                // shows a connecting state during the (synchronous) handshake,
                // like RDP does via onConnected. The handshake below flips
                // _connected in place. A connected tab keeps its lease so it's
                // torn down with the SSH session; a failed handshake leaves the
                // error visible (onError already released the lease, and that
                // release removed the lease before any SSH teardown could fire
                // its parent-gone callback, so the error tab isn't auto-closed).
                val newTab = DesktopTab.Vnc(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    client = client,
                    _connected = connected,
                    _frame = frame,
                    _error = error,
                    _cursor = cursor,
                    _pointerPos = pointerPos,
                    _bandwidthSuggestion = bandwidthSuggestion,
                    _remoteClipboard = remoteClipboard,
                    tunnelLease = tunnelLease,
                    profileId = profileId,
                    originalHost = host,
                    originalPort = port,
                    originalUsername = username,
                    originalPassword = password,
                    sshForward = sshForward,
                    sshSessionId = sshSessionId,
                    colorDepth = colorDepth,
                )
                _tabs.value = _tabs.value.toMutableList().apply { add(newTab) }
                tabAdded = true
                pauseAllExcept(_tabs.value.size - 1)
                _activeTabIndex.value = _tabs.value.size - 1
                desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTING)
                // Expose the rendered frame + cursor to MCP capture_desktop_tab.
                desktopSessionRegistry.registerFrameHandle(
                    profileId,
                    DesktopFrameHandle(
                        protocol = "VNC",
                        frame = { frame.value },
                        cursor = { cursor.value?.let { CursorSnapshot(it.bitmap, it.hotspotX, it.hotspotY) } },
                        pointer = { pointerPos.value },
                    ),
                )
                // Expose mouse/clipboard input to the MCP remote-desktop tools.
                desktopSessionRegistry.registerInputHandle(
                    profileId,
                    DesktopInputHandle(
                        protocol = "VNC",
                        // #723: the MCP input handle honours the tab's view-only flag.
                        mouseMove = { x, y ->
                            if (!newTab._viewOnly.value) {
                                pointerPos.value = x to y
                                newTab.remoteDesktop.sendMouseMove(x, y)
                            }
                        },
                        mouseClick = { x, y, button ->
                            if (!newTab._viewOnly.value) {
                                pointerPos.value = x to y
                                newTab.remoteDesktop.sendMouseClick(x, y, button)
                            }
                        },
                        mouseWheel = { deltaY -> if (!newTab._viewOnly.value) newTab.remoteDesktop.sendMouseWheel(deltaY) },
                        clipboard = { text -> if (!newTab._viewOnly.value) newTab.remoteDesktop.sendClipboardText(text) },
                        typeText = { text -> if (!newTab._viewOnly.value) client.typeText(text) },
                        mouseButton = { button, pressed ->
                            if (!newTab._viewOnly.value) newTab.remoteDesktop.sendMouseButton(button, pressed)
                        },
                    ),
                )
                // Let MCP disconnect_profile close this tab even when there's
                // no tunnel lease to cascade through (direct connections, #437).
                desktopSessionRegistry.registerCloseHandle(profileId) {
                    viewModelScope.launch { closeTab(tabId) }
                }

                val tc = tunneledConn
                if (tc != null) {
                    client.start(TunneledSocket(tc, actualHost, actualPort), actualHost)
                } else {
                    // Knock only on the direct path. SSH-forward goes via
                    // a localhost tunnel (handled at the SSH connect site)
                    // and a userspace WG/Tailscale tunnel doesn't expose
                    // raw kernel sockets for knockd to see.
                    if (!sshForward && profileId != null) {
                        runVncKnockIfConfigured(profileId, actualHost)
                    }
                    client.start(actualHost, actualPort)
                }
                // start() runs the handshake synchronously and swallows setup
                // failures into onError (above), which has flagged the error +
                // set the registry to ERROR. Only flip to connected on success.
                if (error.value == null) {
                    connected.value = true
                    desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTED, label = label)
                }
            } catch (e: Exception) {
                Log.e(TAG, "VNC connect failed", e)
                // Connect-failure cleanup (#121): release the SSH tunnel lease
                // (removes the forward + releases the dependent, tearing down
                // the SSH iff it was opened solely for this tunnel) and any
                // WG/Tailscale dependent. Idempotent / no-op if the failure
                // happened before the lease was acquired.
                tunnelLease?.close()
                releaseSshTunnelDependent(profileId)
                error.value = describeVncError(e, host, port)
                desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR, label = label)
                // If the failure happened before the tab was added (e.g. tunnel
                // setup threw), surface an error tab so the user sees why.
                if (!tabAdded) {
                    val errorTab = DesktopTab.Vnc(
                        id = tabId,
                        label = label,
                        colorTag = colorTag,
                        client = VncClient(VncConfig()),
                        _connected = connected,
                        _frame = frame,
                        _error = error,
                        _cursor = cursor,
                        _pointerPos = pointerPos,
                        _bandwidthSuggestion = bandwidthSuggestion,
                        profileId = profileId,
                    )
                    val tabs = _tabs.value.toMutableList()
                    tabs.add(errorTab)
                    _tabs.value = tabs
                    _activeTabIndex.value = tabs.size - 1
                }
            }
        }
    }

    // --- RDP sessions ---

    fun addRdpSession(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String = "",
        sshForward: Boolean = false,
        sshSessionId: String? = null,
        profileId: String? = null,
        useNla: Boolean = true,
        useKerberos: Boolean? = null,
        kdcUrl: String? = null,
        colorDepth: Int = 16,
        keyboardLayout: String? = null,
        enableClipboard: Boolean? = null,
        audioMode: String? = null,
        sharedFolderUri: String? = null,
        enableLocation: Boolean? = null,
        enableCamera: Boolean? = null,
        enableMicrophone: Boolean? = null,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            // Deduplicate: if a tab for the same connection exists, reuse or replace
            val existingIdx = findExistingTab(profileId, host, port, "RDP", username)
            if (existingIdx >= 0) {
                val existing = _tabs.value[existingIdx]
                if (existing.connected.value) {
                    pauseAllExcept(existingIdx)
                    _activeTabIndex.value = existingIdx
                    return@launch
                }
                closeTab(existing.id)
            }

            val label = resolveLabel(profileId) ?: "$host:$port"
            val colorTag = resolveColorTag(profileId)
            val tabId = UUID.randomUUID().toString()

            // Hoisted out of try so the catch / onError can clean it up
            // when the dial fails (#121). tunnelLease owns the forward +
            // dependent release + the parent-gone teardown callback.
            var tunnelLease: SshSessionManager.TunnelLease? = null
            try {
                val actualHost: String
                val actualPort: Int

                // SOCKS5 endpoint of any WireGuard / Tailscale tunnel the
                // profile selected (#149 step 4 + 9). Only consulted when
                // not going through SSH RemoteForward — that already
                // tunnels the connection via 127.0.0.1:<localPort>.
                var rdpSocksProxy: sh.haven.rdp.SocksProxyConfig? = null

                if (sshForward && sshSessionId != null) {
                    val sshClient = findSshClient(sshSessionId)
                        ?: throw IllegalStateException("SSH session not found")
                    val lp = sshClient.setPortForwardingL("127.0.0.1", 0, host, port)
                    actualHost = "127.0.0.1"
                    actualPort = lp
                    Log.d(TAG, "RDP SSH tunnel: localhost:$lp -> ${LogRedact.host(host, port)}")
                    // Tie this tab to the SSH session so it closes if the SSH
                    // is torn down for any reason (#121).
                    if (profileId != null) {
                        tunnelLease = sshSessionManager.acquireTunnelLease(
                            sessionId = sshSessionId,
                            dependentProfileId = profileId,
                            localForwardPort = lp,
                        ) { viewModelScope.launch { closeTab(tabId) } }
                    }
                } else {
                    actualHost = host
                    actualPort = port
                    if (profileId != null) {
                        val profile = connectionRepository.getById(profileId)
                        if (profile != null) {
                            tunnelResolver.socksEndpoint(profile)?.let { addr ->
                                rdpSocksProxy = sh.haven.rdp.SocksProxyConfig(
                                    host = addr.hostString,
                                    port = addr.port.toUShort(),
                                )
                                Log.d(TAG, "RDP routed via SOCKS5 ${LogRedact.of(addr.hostString)}:${addr.port} -> ${LogRedact.host(host, port)}")
                            }
                        }
                    }
                }

                val connected = MutableStateFlow(false)
                val frame = MutableStateFlow<Bitmap?>(null)
                val error = MutableStateFlow<String?>(null)
                val cursor = MutableStateFlow<CursorOverlay?>(null)
                val pointerPos = MutableStateFlow(0 to 0)
                val remoteClipboard = MutableStateFlow<String?>(null)

                val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
                val verboseBuffer = if (verboseEnabled) ConcurrentLinkedQueue<String>() else null

                // Was hardcoded to the RdpSession defaults (1920x1080) with no
                // way to change it, so a server drawing anything else had its
                // updates discarded (#422 — VirtualBox defaults to 2560x1600
                // and never announces a resize).
                val rdpWidth = preferencesRepository.rdpDesktopWidth.first()
                val rdpHeight = preferencesRepository.rdpDesktopHeight.first()
                val storedProfile = profileId?.let { connectionRepository.getById(it) }
                val effectiveLayout = keyboardLayout ?: storedProfile?.keyboardLayout
                val layoutKlid = sh.haven.core.rdp.keyboardLayoutKlidForTag(effectiveLayout)
                val effectiveClipboard = enableClipboard
                    ?: storedProfile?.rdpClipboard
                    ?: preferencesRepository.remoteClipboardToLocalEnabled.first()
                val effectiveAudioMode = when (
                    ConnectionProfile.RdpAudioMode.fromRaw(audioMode ?: storedProfile?.rdpAudioMode)
                ) {
                    ConnectionProfile.RdpAudioMode.PLAY_ON_DEVICE ->
                        sh.haven.core.rdp.RdpSoundMode.PLAY_ON_DEVICE
                    ConnectionProfile.RdpAudioMode.PLAY_ON_SERVER ->
                        sh.haven.core.rdp.RdpSoundMode.PLAY_ON_SERVER
                    ConnectionProfile.RdpAudioMode.DISABLED ->
                        sh.haven.core.rdp.RdpSoundMode.DISABLED
                }
                val effectiveSharedFolderUri = (sharedFolderUri ?: storedProfile?.rdpSharedFolderUri)
                    ?.takeIf { it.isNotBlank() }
                val sharedDriveBackend = effectiveSharedFolderUri?.let { rawUri ->
                    runCatching {
                        sh.haven.core.rdp.RdpSafDriveBackend.fromTreeUri(
                            appContext,
                            android.net.Uri.parse(rawUri),
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Could not open RDP shared folder for tab $tabId: ${err.message}")
                    }.getOrNull()
                }

                val effectiveLocation = enableLocation
                    ?: storedProfile?.rdpLocation
                    ?: false
                val effectiveCamera = enableCamera
                    ?: storedProfile?.rdpCamera
                    ?: false
                val effectiveMicrophone = enableMicrophone
                    ?: storedProfile?.rdpMicrophone
                    ?: false
                val effectiveKerberos = useKerberos
                    ?: storedProfile?.rdpUseKerberos
                    ?: false
                val effectiveKdcUrl = (kdcUrl ?: storedProfile?.rdpKdcUrl)
                    ?.takeIf { it.isNotBlank() }

                val session = RdpSession(
                    sessionId = "rdp-$tabId",
                    host = actualHost,
                    port = actualPort,
                    width = rdpWidth,
                    height = rdpHeight,
                    username = username,
                    password = password,
                    domain = domain,
                    useNla = useNla,
                    colorDepth = colorDepth,
                    verboseBuffer = verboseBuffer,
                    socksProxy = rdpSocksProxy,
                    certHost = host,
                    certPort = port,
                    keyboardLayout = effectiveLayout,
                    enableClipboard = effectiveClipboard,
                    audioMode = effectiveAudioMode,
                    sharedDriveBackend = sharedDriveBackend,
                    enableLocation = effectiveLocation,
                    locationForwarderFactory = if (effectiveLocation) {
                        { s ->
                            sh.haven.core.rdp.RdpLocationForwarder.create(
                                context = appContext,
                                sink = { lat, lon, alt -> s.sendLocation(lat, lon, alt) },
                            )
                        }
                    } else {
                        null
                    },
                    enableCamera = effectiveCamera,
                    cameraBackendFactory = if (effectiveCamera) {
                        { s ->
                            sh.haven.core.rdp.RdpCameraBackend.create(
                                context = appContext,
                                hasPendingRequest = { camId -> s.hasPendingCameraRequest(camId) },
                                pushSample = { camId, bytes -> s.pushCameraSample(camId, bytes) },
                            )
                        }
                    } else {
                        null
                    },
                    enableMicrophone = effectiveMicrophone,
                    microphoneBackendFactory = if (effectiveMicrophone) {
                        { s ->
                            sh.haven.core.rdp.RdpMicrophoneBackend.create(
                                context = appContext,
                                sessionId = s.sessionId,
                                pushPcm = { bytes -> s.pushMicrophonePcm(bytes) },
                            )
                        }
                    } else {
                        null
                    },
                    useKerberos = effectiveKerberos,
                    kdcUrl = effectiveKdcUrl,
                    kdcResolver = { explicit, user, dom, viaSocks ->
                        sh.haven.core.rdp.AndroidKdcResolver.resolve(
                            context = appContext,
                            explicitKdcUrl = explicit,
                            username = user,
                            domain = dom,
                            useSocksProxy = viaSocks,
                        )
                    },
                )
                session.onFrameUpdate = { bitmap -> frame.value = bitmap }
                session.onCursorUpdate = { bmp, hx, hy ->
                    cursor.value = if (bmp == null) null else CursorOverlay(bmp, hx, hy)
                }
                session.onCursorPosition = { x, y -> pointerPos.value = x to y }
                session.onRemoteClipboard = { text ->
                    // Length only — never log clipboard contents (#518).
                    Log.d(TAG, "RDP clipboard ($tabId): ${text.length} chars")
                    if (effectiveClipboard && text.isNotEmpty()) {
                        remoteClipboard.value = text
                    }
                }
                session.onError = { e ->
                    Log.e(TAG, "RDP error on tab $tabId", e)
                    error.value = describeRdpError(e, host, port)
                    connected.value = false
                    desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR)
                    if (profileId != null) {
                        viewModelScope.launch(Dispatchers.IO) {
                            connectionLogRepository.logEvent(profileId, ConnectionLog.Status.FAILED, details = e.message)
                        }
                    }
                    // RdpSession.start() reports connect failures via this
                    // callback rather than throwing, so the catch block never
                    // runs for them — release the SSH tunnel lease + any WG
                    // dependent so nothing lingers with a green dot (#121,
                    // same shape as the VNC path). Idempotent with disconnectTab.
                    tunnelLease?.close()
                    releaseSshTunnelDependent(profileId)
                }
                session.onConnected = { _, _ ->
                    // Real handshake complete — only now flip the tab to
                    // "connected". Before this the UI stays on a Connecting
                    // state rather than a misleading empty framebuffer.
                    connected.value = true
                    desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTED)
                    if (profileId != null) {
                        viewModelScope.launch(Dispatchers.IO) {
                            val startLog = session.drainVerboseLog()
                            connectionLogRepository.logEvent(profileId, ConnectionLog.Status.CONNECTED, verboseLog = startLog)
                        }
                    }
                }
                session.onDisconnected = {
                    // Session ended without a surfaced error (server logoff /
                    // transport death). Skip if the tab was already closed by
                    // the user — disconnectTab has cleared the registry and a
                    // late status write would resurrect a ghost entry (#437).
                    if (_tabs.value.any { it.id == tabId }) {
                        connected.value = false
                        desktopSessionRegistry.setStatus(profileId, DesktopStatus.DISCONNECTED)
                        if (profileId != null) {
                            viewModelScope.launch(Dispatchers.IO) {
                                connectionLogRepository.logEvent(
                                    profileId,
                                    ConnectionLog.Status.DISCONNECTED,
                                    details = "Session ended by server",
                                    verboseLog = session.drainVerboseLog(),
                                )
                            }
                        }
                    }
                }

                // Knock only on the direct path. SSH-forward goes via a
                // localhost tunnel (knock happened at the SSH connect)
                // and the SOCKS path runs through a userspace tunnel
                // that knockd can't observe.
                if (!sshForward && rdpSocksProxy == null && profileId != null) {
                    runVncKnockIfConfigured(profileId, actualHost)
                }

                desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTING)
                session.start()
                // NB: intentionally no `connected.value = true` here — that
                // happens in session.onConnected once the Rust worker
                // thread completes the handshake.

                val tab = DesktopTab.Rdp(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    session = session,
                    _connected = connected,
                    _frame = frame,
                    _error = error,
                    _cursor = cursor,
                    _pointerPos = pointerPos,
                    _remoteClipboard = remoteClipboard,
                    tunnelLease = tunnelLease,
                    profileId = profileId,
                    keyboardLayoutKlid = layoutKlid,
                    clipboardEnabled = effectiveClipboard,
                    locationEnabled = effectiveLocation,
                    cameraEnabled = effectiveCamera,
                    microphoneEnabled = effectiveMicrophone,
                )

                val tabs = _tabs.value.toMutableList()
                tabs.add(tab)
                _tabs.value = tabs
                _activeTabIndex.value = tabs.size - 1
                // Expose the rendered frame + cursor to MCP capture_desktop_tab.
                desktopSessionRegistry.registerFrameHandle(
                    profileId,
                    DesktopFrameHandle(
                        protocol = "RDP",
                        frame = { frame.value },
                        cursor = { cursor.value?.let { CursorSnapshot(it.bitmap, it.hotspotX, it.hotspotY) } },
                        pointer = { pointerPos.value },
                    ),
                )
                // Expose mouse/clipboard input to the MCP remote-desktop tools.
                desktopSessionRegistry.registerInputHandle(
                    profileId,
                    DesktopInputHandle(
                        protocol = "RDP",
                        mouseMove = { x, y ->
                            pointerPos.value = x to y
                            tab.remoteDesktop.sendMouseMove(x, y)
                        },
                        mouseClick = { x, y, button ->
                            pointerPos.value = x to y
                            tab.remoteDesktop.sendMouseClick(x, y, button)
                        },
                        mouseWheel = { deltaY -> tab.remoteDesktop.sendMouseWheel(deltaY) },
                        clipboard = { text -> tab.remoteDesktop.sendClipboardText(text) },
                        typeText = { text ->
                            for (ch in text) {
                                sh.haven.feature.rdp.typeRdpChar(
                                    ch = ch,
                                    sendKey = { sc, pressed -> session.sendKey(sc, pressed) },
                                    sendUnicode = { codepoint ->
                                        session.sendUnicodeKey(codepoint, true)
                                        session.sendUnicodeKey(codepoint, false)
                                    },
                                    layoutKlid = layoutKlid,
                                )
                            }
                        },
                        mouseButton = { button, pressed -> tab.remoteDesktop.sendMouseButton(button, pressed) },
                    ),
                )
                // Let MCP disconnect_profile close this tab even when there's
                // no tunnel lease to cascade through (direct connections, #437).
                desktopSessionRegistry.registerCloseHandle(profileId) {
                    viewModelScope.launch { closeTab(tabId) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "RDP connect failed", e)
                if (profileId != null) {
                    connectionLogRepository.logEvent(profileId, ConnectionLog.Status.FAILED, details = e.message)
                }
                // Connect-failure cleanup — same reasoning as the VNC
                // path above (#121): release the lease + WG dependent.
                tunnelLease?.close()
                releaseSshTunnelDependent(profileId)
                desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR)
                // Show error in a temporary tab (no session to close)
                val errorTab = DesktopTab.Rdp(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    session = RdpSession("err", host, port, username, password, domain),
                    _error = MutableStateFlow(describeRdpError(e, host, port)),
                    profileId = profileId,
                )
                val tabs = _tabs.value.toMutableList()
                tabs.add(errorTab)
                _tabs.value = tabs
                _activeTabIndex.value = tabs.size - 1
            }
        }
    }

    // --- SPICE sessions ---

    fun addSpiceSession(
        host: String,
        port: Int,
        password: String?,
        sshForward: Boolean = false,
        sshSessionId: String? = null,
        profileId: String? = null,
        keyboardLayout: String? = null,
        compression: String? = null,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val existingIdx = findExistingTab(profileId, host, port, "SPICE")
            if (existingIdx >= 0) {
                val existing = _tabs.value[existingIdx]
                if (existing.connected.value) {
                    pauseAllExcept(existingIdx)
                    _activeTabIndex.value = existingIdx
                    return@launch
                }
                closeTab(existing.id)
            }

            val label = resolveLabel(profileId) ?: "$host:$port"
            val colorTag = resolveColorTag(profileId)
            val tabId = UUID.randomUUID().toString()
            val connected = MutableStateFlow(false)
            val frame = MutableStateFlow<Bitmap?>(null)
            val error = MutableStateFlow<String?>(null)
            val cursor = MutableStateFlow<CursorOverlay?>(null)
            val pointerPos = MutableStateFlow(0 to 0)

            var tunnelLease: SshSessionManager.TunnelLease? = null
            var tunnelRelay: LoopbackTcpRelay? = null
            try {
                val actualHost: String
                val actualPort: Int
                // SPICE's Rust client does its own TCP dial across multiple
                // channels (main, display, inputs, cursor) — SSH-forward goes
                // via a local -L forward, and WireGuard/Tailscale/SOCKS/HTTP
                // proxy profiles go via a loopback TCP relay backed by
                // tunnelResolver.socketFactory(profile) (fail-closed: a tunnel
                // bring-up failure aborts before any TCP socket is opened).
                if (sshForward && sshSessionId != null) {
                    val sshClient = findSshClient(sshSessionId)
                        ?: throw IllegalStateException("SSH session not found")
                    val lp = sshClient.setPortForwardingL("127.0.0.1", 0, host, port)
                    actualHost = "127.0.0.1"
                    actualPort = lp
                    Log.d(TAG, "SPICE SSH tunnel: localhost:$lp -> ${LogRedact.host(host, port)}")
                    if (profileId != null) {
                        tunnelLease = sshSessionManager.acquireTunnelLease(
                            sessionId = sshSessionId,
                            dependentProfileId = profileId,
                            localForwardPort = lp,
                        ) { cleanupScope.launch { closeTab(tabId) } }
                    }
                } else {
                    val profile = profileId?.let { connectionRepository.getById(it) }
                    val routeFactory = if (profile != null) tunnelResolver.socketFactory(profile) else null
                    if (routeFactory != null) {
                        val relay = startLoopbackTcpRelay(routeFactory, host, port)
                        tunnelRelay = relay
                        actualHost = "127.0.0.1"
                        actualPort = relay.port
                        Log.d(TAG, "SPICE tunnel relay: localhost:${relay.port} -> ${LogRedact.host(host, port)}")
                    } else {
                        actualHost = host
                        actualPort = port
                    }
                }

                val verboseEnabled = preferencesRepository.verboseLoggingEnabled.first()
                val verboseBuffer = if (verboseEnabled) ConcurrentLinkedQueue<String>() else null
                val storedProfile = profileId?.let { connectionRepository.getById(it) }
                val effectiveLayout = keyboardLayout ?: storedProfile?.keyboardLayout
                val layoutKlid = sh.haven.core.rdp.keyboardLayoutKlidForTag(effectiveLayout)
                val effectiveCompression = SpiceSession.parseCompression(
                    compression ?: storedProfile?.spiceCompression,
                )

                val session = SpiceSession(
                    sessionId = "spice-$tabId",
                    host = actualHost,
                    port = actualPort,
                    password = password,
                    preferredCompression = effectiveCompression,
                    verboseBuffer = verboseBuffer,
                )
                session.onFrameUpdate = { bitmap -> frame.value = bitmap }
                session.onCursorUpdate = { bmp, hx, hy ->
                    cursor.value = if (bmp == null) null else CursorOverlay(bmp, hx, hy)
                }
                session.onCursorPosition = { x, y -> pointerPos.value = x to y }
                session.onError = { e ->
                    Log.e(TAG, "SPICE error on tab $tabId", e)
                    val relayErr = tunnelRelay?.lastDialError?.get()
                    val detail = relayErr?.message ?: e.message
                    error.value = detail ?: "SPICE connection to $host:$port failed"
                    connected.value = false
                    desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR, label = label)
                    if (profileId != null) {
                        viewModelScope.launch(Dispatchers.IO) {
                            connectionLogRepository.logEvent(profileId, ConnectionLog.Status.FAILED, details = detail)
                        }
                    }
                    runCatching { tunnelRelay?.close() }
                    tunnelLease?.close()
                    releaseSshTunnelDependent(profileId)
                }
                session.onConnected = { _, _ ->
                    connected.value = true
                    desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTED, label = label)
                    if (profileId != null) {
                        viewModelScope.launch(Dispatchers.IO) {
                            val startLog = session.drainVerboseLog()
                            connectionLogRepository.logEvent(profileId, ConnectionLog.Status.CONNECTED, verboseLog = startLog)
                        }
                    }
                }
                session.onDisconnected = {
                    // Session ended without a surfaced error — mirror the RDP
                    // path so the tab never claims "connected" past death (#437).
                    if (_tabs.value.any { it.id == tabId }) {
                        connected.value = false
                        desktopSessionRegistry.setStatus(profileId, DesktopStatus.DISCONNECTED, label = label)
                        if (profileId != null) {
                            viewModelScope.launch(Dispatchers.IO) {
                                connectionLogRepository.logEvent(
                                    profileId,
                                    ConnectionLog.Status.DISCONNECTED,
                                    details = "Session ended by server",
                                    verboseLog = session.drainVerboseLog(),
                                )
                            }
                        }
                    }
                }

                // Create + show the tab before start() — SPICE's connect()
                // blocks until established, so the UI sits on "Connecting"
                // until onConnected flips it (or onError sets the error).
                val tab = DesktopTab.Spice(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    session = session,
                    _connected = connected,
                    _frame = frame,
                    _error = error,
                    _cursor = cursor,
                    _pointerPos = pointerPos,
                    tunnelLease = tunnelLease,
                    tunnelRelay = tunnelRelay,
                    profileId = profileId,
                    keyboardLayoutKlid = layoutKlid,
                )
                val tabs = _tabs.value.toMutableList()
                tabs.add(tab)
                _tabs.value = tabs
                _activeTabIndex.value = tabs.size - 1
                desktopSessionRegistry.registerFrameHandle(
                    profileId,
                    DesktopFrameHandle(
                        protocol = "SPICE",
                        frame = { frame.value },
                        cursor = { cursor.value?.let { CursorSnapshot(it.bitmap, it.hotspotX, it.hotspotY) } },
                        pointer = { pointerPos.value },
                    ),
                )
                desktopSessionRegistry.registerInputHandle(
                    profileId,
                    DesktopInputHandle(
                        protocol = "SPICE",
                        mouseMove = { x, y ->
                            pointerPos.value = x to y
                            tab.remoteDesktop.sendMouseMove(x, y)
                        },
                        mouseClick = { x, y, button ->
                            pointerPos.value = x to y
                            tab.remoteDesktop.sendMouseClick(x, y, button)
                        },
                        mouseWheel = { deltaY -> tab.remoteDesktop.sendMouseWheel(deltaY) },
                        clipboard = null,
                        typeText = { text ->
                            for (ch in text) {
                                sh.haven.feature.rdp.typeRdpChar(
                                    ch = ch,
                                    sendKey = { sc, pressed -> session.sendKey(sc, pressed) },
                                    sendUnicode = { /* SPICE has no unicode-key verb */ },
                                    layoutKlid = layoutKlid,
                                )
                            }
                        },
                        mouseButton = { button, pressed -> tab.remoteDesktop.sendMouseButton(button, pressed) },
                    ),
                )
                // Let MCP disconnect_profile close this tab even when there's
                // no tunnel lease to cascade through (direct connections, #437).
                desktopSessionRegistry.registerCloseHandle(profileId) {
                    cleanupScope.launch { closeTab(tabId) }
                }

                // Knock only on the direct path (SSH-forward knocked at SSH connect;
                // userspace tunnel relays don't expose host kernel packets).
                if (!sshForward && tunnelRelay == null && profileId != null) {
                    runVncKnockIfConfigured(profileId, actualHost)
                }

                desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTING, label = label)
                session.start() // blocks until established; fires onConnected/onError
            } catch (e: Exception) {
                Log.e(TAG, "SPICE connect failed", e)
                val relayErr = tunnelRelay?.lastDialError?.get()
                val detail = relayErr?.message ?: e.message
                if (error.value == null) {
                    error.value = detail ?: "SPICE connection to $host:$port failed"
                }
                if (profileId != null) {
                    connectionLogRepository.logEvent(profileId, ConnectionLog.Status.FAILED, details = detail)
                }
                runCatching { tunnelRelay?.close() }
                tunnelLease?.close()
                releaseSshTunnelDependent(profileId)
                val errorTab = DesktopTab.Spice(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    session = SpiceSession("spice-err-$tabId", host, port, password),
                    _connected = connected,
                    _frame = frame,
                    _error = error,
                    _cursor = cursor,
                    _pointerPos = pointerPos,
                    profileId = profileId,
                )
                _tabs.update { current -> if (current.none { it.id == tabId }) current + errorTab else current }
                _activeTabIndex.value = (_tabs.value.size - 1).coerceAtLeast(0)
                desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR, label = label)
            }
        }
    }

    /**
     * #607: change the active SPICE session's preferred still-image compression
     * mode live via `SPICE_MSGC_DISPLAY_PREFERRED_COMPRESSION`, and persist the
     * choice on the backing [ConnectionProfile] when one exists.
     */
    fun setSpiceCompression(tabId: String, compressionCode: String) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } as? DesktopTab.Spice ?: return
        val parsed = SpiceSession.parseCompression(compressionCode)
        val normalized = parsed.name
        tab.session.setPreferredCompression(parsed)
        val pid = tab.profileId ?: return
        viewModelScope.launch(Dispatchers.IO) {
            connectionRepository.getById(pid)?.let { existing ->
                if (existing.spiceCompression != normalized) {
                    connectionRepository.save(existing.copy(spiceCompression = normalized))
                }
            }
        }
    }

    // --- GLKVM sessions ---

    /**
     * GLKVM (kvmd HTTPS API) viewer: snapshot-poll framebuffer + HID send.
     * Tunnel/topology mirrors [addSpiceSession]; TLS trust is TOFU pinned
     * through [tlsCertVerifier] keyed on the ORIGINAL host:port even when
     * dialling the SSH-forward loopback.
     */
    fun addGlkvmSession(
        host: String,
        port: Int,
        user: String?,
        password: String?,
        targetLayout: String? = null,
        sshForward: Boolean = false,
        sshSessionId: String? = null,
        profileId: String? = null,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val existingIdx = findExistingTab(profileId, host, port, "GLKVM")
            if (existingIdx >= 0) {
                val existing = _tabs.value[existingIdx]
                if (existing.connected.value) {
                    pauseAllExcept(existingIdx)
                    _activeTabIndex.value = existingIdx
                    return@launch
                }
                closeTab(existing.id)
            }

            val label = resolveLabel(profileId) ?: "$host:$port"
            val colorTag = resolveColorTag(profileId)
            val tabId = UUID.randomUUID().toString()
            // Declared outside try: the catch path builds the error tab from them.
            val connected = MutableStateFlow(false)
            val frame = MutableStateFlow<Bitmap?>(null)
            val error = MutableStateFlow<String?>(null)
            val pointerPos = MutableStateFlow(0 to 0)

            var tunnelLease: SshSessionManager.TunnelLease? = null
            var tunnelRelay: LoopbackTcpRelay? = null
            try {
                val actualHost: String
                val actualPort: Int
                if (sshForward && sshSessionId != null) {
                    val sshClient = findSshClient(sshSessionId)
                        ?: throw IllegalStateException("SSH session not found")
                    val lp = sshClient.setPortForwardingL("127.0.0.1", 0, host, port)
                    actualHost = "127.0.0.1"
                    actualPort = lp
                    Log.d(TAG, "GLKVM SSH tunnel: localhost:$lp -> ${LogRedact.host(host, port)}")
                    if (profileId != null) {
                        tunnelLease = sshSessionManager.acquireTunnelLease(
                            sessionId = sshSessionId,
                            dependentProfileId = profileId,
                            localForwardPort = lp,
                        ) { cleanupScope.launch { closeTab(tabId) } }
                    }
                } else {
                    val profile = profileId?.let { connectionRepository.getById(it) }
                    val routeSocketFactory = if (profile != null) tunnelResolver.socketFactory(profile) else null
                    if (routeSocketFactory != null) {
                        // Route OkHttp/Conscrypt through a kernel loopback socket so
                        // OkHttp's 1 ms SO_TIMEOUT liveness probe and Conscrypt TLS work
                        // cleanly while HTTP/1.1 keep-alive reuses a single tunnel stream.
                        val relay = startLoopbackTcpRelay(routeSocketFactory, host, port)
                        tunnelRelay = relay
                        actualHost = "127.0.0.1"
                        actualPort = relay.port
                        Log.d(TAG, "GLKVM tunnel relay: localhost:${relay.port} -> ${LogRedact.host(host, port)}")
                    } else {
                        actualHost = host
                        actualPort = port
                    }
                }

                // TLS: pinned cert (or first-use pin) for the original host:port.
                // Like the VNC/RDP policy, the newly observed cert is recorded
                // only AFTER the connection actually works — a pin observed
                // during a failing session is never trusted into the store.
                val pinned = if (profileId != null) {
                    runCatching { tlsCertVerifier.pinnedFingerprint(host, port) }.getOrNull()
                } else null
                val pinObserved = java.util.concurrent.atomic.AtomicReference<String?>(null)
                val (sslFactory, tm) = GlkvmTrust.tofu(pinned) { sha -> pinObserved.set(sha) }

                val client = GlkvmClient.Builder().apply {
                    this.host = host
                    this.port = port
                    this.user = user?.ifBlank { "admin" } ?: "admin"
                    this.password = password.orEmpty()
                    sslSocketFactory = sslFactory
                    trustManager = tm
                    baseUrlOverride = "https://$actualHost:$actualPort"
                }.build()

                val mouseMode = profileId?.let { connectionRepository.getById(it) }
                    ?.resolvedGlkvmMouseMode
                    ?: ConnectionProfile.GlkvmMouseMode.AUTO
                val session = GlkvmDesktopSession(
                    client = client,
                    targetLayout = targetLayout,
                    mouseMode = mouseMode,
                    onFrame = { bitmap ->
                        frame.value = bitmap
                        // Keep the tab's mirrored pointer inside bounds on a
                        // resolution switch (mode change rotates the target).
                        val (px, py) = pointerPos.value
                        if (px > bitmap.width || py > bitmap.height) {
                            pointerPos.value = px.coerceAtMost(bitmap.width) to py.coerceAtMost(bitmap.height)
                        }
                    },
                    onConnected = {
                        connected.value = true
                        desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTED)
                        val observed = pinObserved.get()
                        if (profileId != null && observed != null) {
                            viewModelScope.launch(Dispatchers.IO) {
                                connectionLogRepository.logEvent(profileId, ConnectionLog.Status.CONNECTED)
                                runCatching { tlsCertVerifier.accept(host, port, observed) }
                                    .onFailure { t -> Log.w(TAG, "GLKVM cert pin store failed: ${t.message}") }
                            }
                        }
                    },
                    onError = { e ->
                        Log.e(TAG, "GLKVM error on tab $tabId", e)
                        val relayErr = tunnelRelay?.lastDialError?.get()
                        error.value = describeGlkvmError(e, host, port, relayErr)
                        connected.value = false
                        desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR)
                        if (profileId != null) {
                            viewModelScope.launch(Dispatchers.IO) {
                                connectionLogRepository.logEvent(
                                    profileId,
                                    ConnectionLog.Status.FAILED,
                                    details = relayErr?.message ?: e.message,
                                )
                            }
                        }
                        runCatching { tunnelRelay?.close() }
                        tunnelLease?.close()
                        releaseSshTunnelDependent(profileId)
                    },
                    onDisconnected = {
                        if (_tabs.value.any { it.id == tabId }) {
                            connected.value = false
                            desktopSessionRegistry.setStatus(profileId, DesktopStatus.DISCONNECTED)
                            if (profileId != null) {
                                viewModelScope.launch(Dispatchers.IO) {
                                    connectionLogRepository.logEvent(
                                        profileId,
                                        ConnectionLog.Status.DISCONNECTED,
                                        details = "GLKVM snapshot stream ended",
                                    )
                                }
                            }
                        }
                    },
                )

                // Tab exists before the first poll lands, so the Desktop screen
                // shows "Connecting" until the frame callback flips connected.
                val tab = DesktopTab.Glkvm(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    session = session,
                    _connected = connected,
                    _frame = frame,
                    _error = error,
                    _pointerPos = pointerPos,
                    tunnelLease = tunnelLease,
                    tunnelRelay = tunnelRelay,
                    profileId = profileId,
                )
                _tabs.value = _tabs.value.toMutableList().apply { add(tab) }
                _activeTabIndex.value = _tabs.value.size - 1
                pauseAllExcept(_tabs.value.size - 1)
                desktopSessionRegistry.setStatus(profileId, DesktopStatus.CONNECTING)
                desktopSessionRegistry.registerFrameHandle(
                    profileId,
                    DesktopFrameHandle(
                        protocol = "GLKVM",
                        frame = { frame.value },
                        cursor = { null },
                        pointer = { pointerPos.value },
                        refreshFrame = { force ->
                            session.refreshFrameIfNeeded(force = force)
                            frame.value
                        },
                        activeBounds = { session.activeLeftPx to session.activeWidthPx },
                        wobbleExpected = { session.jigglerActive() },
                        hidInactivity = { session.hidInactivitySeconds() },
                        jigglerState = { session.jigglerState() },
                    ),
                )
                desktopSessionRegistry.registerInputHandle(
                    profileId,
                    DesktopInputHandle(
                        protocol = "GLKVM",
                        mouseMove = { x, y ->
                            session.requireAbsoluteMouse()
                            pointerPos.value = x to y
                            tab.remoteDesktop.sendMouseMove(x, y)
                        },
                        mouseClick = { x, y, button ->
                            session.requireAbsoluteMouse()
                            pointerPos.value = x to y
                            tab.remoteDesktop.sendMouseClick(x, y, button)
                        },
                        mouseWheel = { deltaY -> tab.remoteDesktop.sendMouseWheel(deltaY) },
                        clipboard = null,
                        // GLKVM types as real keystrokes (layout table + kvmd
                        // printer for the rest) — the one desktop protocol
                        // with a text verb today; MCP's type_desktop_text
                        // routes through this.
                        typeText = { text -> session.typeText(text) },
                        mouseButton = { button, pressed -> tab.remoteDesktop.sendMouseButton(button, pressed) },
                        sendKey = { code, pressed -> session.sendKey(code, pressed) },
                    ),
                )
                desktopSessionRegistry.registerCloseHandle(profileId) {
                    cleanupScope.launch { closeTab(tabId) }
                }

                // Knock only on the direct path (SSH-forward knocked at SSH connect;
                // userspace tunnel relays don't expose host kernel packets).
                if (!sshForward && tunnelRelay == null && profileId != null) {
                    runVncKnockIfConfigured(profileId, actualHost)
                }

                session.start()
            } catch (e: Exception) {
                Log.e(TAG, "GLKVM connect failed", e)
                val relayErr = tunnelRelay?.lastDialError?.get()
                error.value = describeGlkvmError(e, host, port, relayErr)
                if (profileId != null) {
                    connectionLogRepository.logEvent(
                        profileId,
                        ConnectionLog.Status.FAILED,
                        details = relayErr?.message ?: e.message,
                    )
                }
                runCatching { tunnelRelay?.close() }
                tunnelLease?.close()
                releaseSshTunnelDependent(profileId)
                // Tab with the error visible even when the client build fails.
                val errorTab = DesktopTab.Glkvm(
                    id = tabId,
                    label = label,
                    colorTag = colorTag,
                    session = GlkvmDesktopSession(
                        client = GlkvmClient.Builder().apply {
                            this.host = host; this.port = port
                            this.user = user?.ifBlank { "admin" } ?: "admin"
                            this.password = password.orEmpty()
                            baseUrlOverride = "https://$host:$port"
                        }.build(),
                        onFrame = {}, onConnected = {},
                        onError = { }, onDisconnected = { },
                    ),
                    _connected = MutableStateFlow(false),
                    _frame = frame,
                    _error = error,
                    _pointerPos = MutableStateFlow(0 to 0),
                    tunnelLease = null,
                    profileId = profileId,
                )
                _tabs.update { current -> if (current.none { it.id == tabId }) current + errorTab else current }
                _activeTabIndex.value = (_tabs.value.size - 1).coerceAtLeast(0)
                desktopSessionRegistry.setStatus(profileId, DesktopStatus.ERROR, label = label)
            }
        }
    }

    private fun describeGlkvmError(
        e: Throwable,
        host: String,
        port: Int,
        relayError: Throwable? = null,
    ): String {
        val certMismatch = generateSequence(e) { it.cause }
            .filterIsInstance<sh.haven.core.glkvm.GlkvmCertMismatch>()
            .firstOrNull()
        return when {
            certMismatch != null -> certMismatch.message ?: "TLS certificate changed"
            relayError != null -> "GLKVM connection to $host:$port failed: ${relayError.message ?: e.message}"
            e.message?.contains("ValidatorError") == true && e.message?.contains("passwd") == true ->
                "GLKVM rejected the web UI password (empty or unsupported characters) — edit the connection or re-enter the password. ${e.message}"
            e.message?.contains("login failed") == true -> "GLKVM login failed (check web UI password). ${e.message}"
            else -> "GLKVM connection to $host:$port failed: ${e.message}"
        }
    }

    fun sendGlkvmKey(scancode: Int, pressed: Boolean) {
        val tab = activeTab.value as? DesktopTab.Glkvm ?: return
        val code = GlkvmScancodes.codeFor(scancode)
        if (code != null) {
            if (pressed) {
                desktopSessionRegistry.recordUserInteraction(
                    profileId = tab.profileId,
                    type = "key",
                    detail = code,
                )
            }
            inputLane.submit { tab.session.sendKey(code, pressed) }
        }
    }

    /**
     * Atomically tap a single key (`send_shortcut`) so network/SSH latency
     * cannot leave the key held past the target's auto-repeat delay.
     */
    fun tapGlkvmKey(scancode: Int) = tapGlkvmChord(scancode)

    /**
     * Atomically press and release a key chord (`send_shortcut`) in a single
     * server-side round-trip.
     */
    fun tapGlkvmChord(vararg scancodes: Int) {
        val tab = activeTab.value as? DesktopTab.Glkvm ?: return
        val codes = scancodes.asList().mapNotNull { GlkvmScancodes.codeFor(it) }
        if (codes.size != scancodes.size || codes.isEmpty()) return
        desktopSessionRegistry.recordUserInteraction(
            profileId = tab.profileId,
            type = "key",
            detail = codes.joinToString("+"),
        )
        inputLane.submit { tab.session.sendShortcut(codes) }
    }

    /**
     * Flip a GLKVM unit that offers both mouse outputs between relative and
     * absolute from the session toolbar. Runs on the input lane (it is an HTTP
     * call) and takes effect without reconnecting.
     */
    fun setGlkvmMouseMode(relative: Boolean) {
        val tab = activeTab.value as? DesktopTab.Glkvm ?: return
        inputLane.submit { tab.session.setMouseMode(relative) }
    }

    fun typeGlkvmChar(ch: Char, targetLayout: String?) {
        val tab = activeTab.value as? DesktopTab.Glkvm ?: return
        val session = tab.session
        val seq = sh.haven.core.glkvm.GlkvmLayout.keySequenceFor(ch, targetLayout)
        desktopSessionRegistry.recordUserInteraction(
            profileId = tab.profileId,
            type = "text",
            detail = ch.toString(),
        )
        if (seq == null) {
            inputLane.submit { session.typeText(ch.toString()) }
            return
        }
        // Sequence layout: optional ShiftLeft down, the key tap, optional
        // ShiftLeft up — collapsed into one atomic kvmd send_shortcut call.
        val withShift = seq.size == 3
        val tapCode = seq.first { it.first != "ShiftLeft" }.first
        val keys = if (withShift) listOf("ShiftLeft", tapCode) else listOf(tapCode)
        inputLane.submit { session.sendShortcut(keys) }
    }

    /**
     * Type a string sequentially via the active GLKVM tab. Single-character
     * commits take the fast un-delayed [typeGlkvmChar] path; multi-character
     * commits (paste / word completion) run as one paced [GlkvmDesktopSession.typeText]
     * task on [inputLane] so kvmd is not flooded with un-paced HTTPS POSTs.
     */
    fun typeGlkvmText(text: String, targetLayout: String?) {
        if (text.isEmpty()) return
        if (text.length == 1) {
            typeGlkvmChar(text[0], targetLayout)
            return
        }
        val tab = activeTab.value as? DesktopTab.Glkvm ?: return
        val session = tab.session
        desktopSessionRegistry.recordUserInteraction(
            profileId = tab.profileId,
            type = "text",
            detail = text,
        )
        inputLane.submit {
            session.typeText(text)
        }
    }

    // --- Wayland ---

    fun addWaylandTab() {
        val tabs = _tabs.value
        val existing = tabs.indexOfFirst { it is DesktopTab.Wayland }
        if (existing >= 0) {
            selectTab(existing)
            return
        }
        val newTabs = tabs.toMutableList()
        newTabs.add(DesktopTab.Wayland())
        _tabs.value = newTabs
        _activeTabIndex.value = newTabs.size - 1
    }

    fun removeWaylandTab() {
        val tabs = _tabs.value.toMutableList()
        val index = tabs.indexOfFirst { it is DesktopTab.Wayland }
        if (index >= 0) {
            tabs.removeAt(index)
            _tabs.value = tabs
            if (_activeTabIndex.value >= tabs.size && tabs.isNotEmpty()) {
                _activeTabIndex.value = tabs.size - 1
            }
        }
    }

    // --- Input forwarding (operates on active tab) ---

    /** Every remote-desktop input event goes through this, in order. See [RemoteInputLane]. */
    private val inputLane = RemoteInputLane(viewModelScope)

    /** Submit [event] for the active tab's session, resolved now rather than when it runs. */
    /**
     * #723: true when the active tab is a view-only VNC session. All input
     * dispatch (UI gestures, keyboard, remote-clipboard writes, MCP input
     * handles) is dropped while set; the frame stream keeps running.
     */
    private fun activeTabIsViewOnly(): Boolean =
        (activeTab.value as? DesktopTab.Vnc)?._viewOnly?.value == true

    /** #723: flip view-only on the active VNC tab; no-op for other protocols. */
    fun toggleVncViewOnly() {
        val tab = activeTab.value as? DesktopTab.Vnc ?: return
        tab._viewOnly.value = !tab._viewOnly.value
    }

    private fun sendToActive(event: (RemoteDesktopSession) -> Unit) {
        if (activeTabIsViewOnly()) return
        val session = activeTab.value?.remoteDesktop ?: return
        inputLane.submit { event(session) }
    }

    private fun mirrorPointer(x: Int, y: Int) {
        // Mirror the latest pointer into per-tab state so the UI overlay
        // (cursor / virtual cursor seed) repaints immediately, without
        // waiting for the IO dispatch round-trip.
        when (val tab = activeTab.value) {
            is DesktopTab.Vnc -> tab._pointerPos.value = x to y
            is DesktopTab.Rdp -> tab._pointerPos.value = x to y
            is DesktopTab.Spice -> tab._pointerPos.value = x to y
            is DesktopTab.Glkvm -> tab._pointerPos.value = x to y
            else -> {}
        }
    }

    fun sendPointer(x: Int, y: Int) {
        mirrorPointer(x, y)
        desktopSessionRegistry.recordUserInteraction(
            profileId = activeTab.value?.profileId,
            type = "move",
            x = x,
            y = y,
        )
        sendToActive { it.sendMouseMove(x, y) }
    }

    fun sendPointerDelta(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        desktopSessionRegistry.recordUserInteraction(
            profileId = activeTab.value?.profileId,
            type = "move_delta",
            x = dx,
            y = dy,
        )
        sendToActive { it.sendMouseDelta(dx, dy) }
    }

    fun pressButton(button: Int = 1) {
        sendToActive { it.sendMouseButton(button, pressed = true) }
    }

    fun releaseButton(button: Int = 1) {
        sendToActive { it.sendMouseButton(button, pressed = false) }
    }

    fun sendClick(x: Int, y: Int, button: Int = 1) {
        mirrorPointer(x, y)
        val kind = when (button) {
            2 -> "middle_click"
            3 -> "right_click"
            else -> "click"
        }
        desktopSessionRegistry.recordUserInteraction(
            profileId = activeTab.value?.profileId,
            type = kind,
            x = x,
            y = y,
        )
        sendToActive { it.sendMouseClick(x, y, button) }
    }

    fun scrollUp() {
        val (px, py) = activePointerPos()
        desktopSessionRegistry.recordUserInteraction(
            profileId = activeTab.value?.profileId,
            type = "scroll",
            x = px,
            y = py,
            detail = "up",
        )
        sendToActive { it.sendMouseWheel(deltaY = 1) }
    }

    fun scrollDown() {
        val (px, py) = activePointerPos()
        desktopSessionRegistry.recordUserInteraction(
            profileId = activeTab.value?.profileId,
            type = "scroll",
            x = px,
            y = py,
            detail = "down",
        )
        sendToActive { it.sendMouseWheel(deltaY = -1) }
    }

    private fun activePointerPos(): Pair<Int?, Int?> = when (val tab = activeTab.value) {
        is DesktopTab.Vnc -> tab._pointerPos.value.let { it.first to it.second }
        is DesktopTab.Rdp -> tab._pointerPos.value.let { it.first to it.second }
        is DesktopTab.Spice -> tab._pointerPos.value.let { it.first to it.second }
        is DesktopTab.Glkvm -> tab._pointerPos.value.let { it.first to it.second }
        else -> null to null
    }

    fun sendVncKey(keySym: Int, pressed: Boolean) {
        if (activeTabIsViewOnly()) return
        val client = (activeTab.value as? DesktopTab.Vnc)?.client ?: return
        inputLane.submit { client.updateKey(keySym, pressed) }
    }

    fun typeVncKey(keySym: Int) {
        if (activeTabIsViewOnly()) return
        val client = (activeTab.value as? DesktopTab.Vnc)?.client ?: return
        inputLane.submit { client.type(keySym) }
    }

    /**
     * Type a string sequentially via the active VNC tab — see
     * [VncClient.typeText].
     *
     * Deliberately does NOT push [text] to the remote clipboard (#700).
     * This path carries whatever the IME commits, including partial
     * composition deltas, so copying it stamped intermediate text onto the
     * remote clipboard. The explicit clipboard action
     * ([VncDesktopSession.sendClipboardText]) is the only route that
     * writes the remote clipboard.
     */
    fun typeVncText(text: String) {
        if (activeTabIsViewOnly()) return
        val client = (activeTab.value as? DesktopTab.Vnc)?.client ?: return
        inputLane.submit {
            client.typeText(text)
        }
    }

    /**
     * Push [text] to the active VNC tab's remote clipboard via RFB ClientCutText (#718).
     */
    fun sendVncClipboardText(text: String) {
        if (activeTabIsViewOnly()) return
        val client = (activeTab.value as? DesktopTab.Vnc)?.client ?: return
        inputLane.submit {
            client.copyText(text)
        }
    }

    fun sendRdpKey(scancode: Int, pressed: Boolean) {
        val session = (activeTab.value as? DesktopTab.Rdp)?.session ?: return
        inputLane.submit { session.sendKey(scancode, pressed) }
    }

    fun typeRdpUnicode(codepoint: Int) {
        val session = (activeTab.value as? DesktopTab.Rdp)?.session ?: return
        inputLane.submit {
            session.sendUnicodeKey(codepoint, true)
            session.sendUnicodeKey(codepoint, false)
        }
    }

    fun typeRdpText(text: String) {
        val tab = activeTab.value as? DesktopTab.Rdp ?: return
        val session = tab.session
        val layoutKlid = tab.keyboardLayoutKlid
        inputLane.submit {
            for (ch in text) {
                sh.haven.feature.rdp.typeRdpChar(
                    ch = ch,
                    sendKey = { sc, pressed -> session.sendKey(sc, pressed) },
                    sendUnicode = { codepoint ->
                        session.sendUnicodeKey(codepoint, true)
                        session.sendUnicodeKey(codepoint, false)
                    },
                    layoutKlid = layoutKlid,
                )
            }
        }
    }

    fun sendRdpClipboardText(text: String) {
        val tab = activeTab.value as? DesktopTab.Rdp ?: return
        inputLane.submit { tab.remoteDesktop.sendClipboardText(text) }
    }

    fun sendRdpTouchFrame(contacts: List<sh.haven.core.rdp.RdpTouchContactSample>) {
        val session = (activeTab.value as? DesktopTab.Rdp)?.session ?: return
        inputLane.submit { session.sendTouchFrame(contacts) }
    }

    fun cancelRdpTouches() {
        val session = (activeTab.value as? DesktopTab.Rdp)?.session ?: return
        inputLane.submit { session.cancelTouches() }
    }

    fun sendSpiceKey(scancode: Int, pressed: Boolean) {
        val session = (activeTab.value as? DesktopTab.Spice)?.session ?: return
        inputLane.submit { session.sendKey(scancode, pressed) }
    }

    fun typeSpiceText(text: String) {
        val tab = activeTab.value as? DesktopTab.Spice ?: return
        val session = tab.session
        val layoutKlid = tab.keyboardLayoutKlid
        inputLane.submit {
            for (ch in text) {
                sh.haven.feature.rdp.typeRdpChar(
                    ch = ch,
                    sendKey = { sc, pressed -> session.sendKey(sc, pressed) },
                    sendUnicode = { /* SPICE has no unicode-key verb */ },
                    layoutKlid = layoutKlid,
                )
            }
        }
    }

    /**
     * Per-Desktop-view orientation override. Stored in the ViewModel
     * so it survives any composable subtree recreation that happens
     * when the conditional tab-bar in DesktopScreen comes/goes during
     * an orientation change — that recreation reset a Composable-
     * local `remember` state to its initial value and the
     * LaunchedEffect immediately wrote that back, so the lock never
     * took effect.
     *
     * Default is UNSPECIFIED (auto / follow system) so the Desktop
     * tab behaves like its neighbours when no desktop session is
     * active and the user hasn't explicitly chosen landscape —
     * the previous LANDSCAPE default rotated the activity as soon
     * as the user landed on the empty Desktop tab, breaking the
     * left/right swipe-to-change-tab gesture for anyone using
     * Haven without a desktop connection. Users who want landscape
     * cycle to it via the orientation toolbar button.
     *
     * Values are the raw `ActivityInfo.SCREEN_ORIENTATION_*`
     * constants since the enum is private to feature modules. Cycle
     * order from the toolbar button: Auto -> Landscape -> Portrait
     * -> Auto.
     */
    private val _desktopOrientation = MutableStateFlow(
        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    )
    val desktopOrientation: StateFlow<Int> = _desktopOrientation.asStateFlow()

    fun cycleDesktopOrientation() {
        _desktopOrientation.value = when (_desktopOrientation.value) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            else ->
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    /** Knock against the VNC/RDP host using the profile's saved sequence,
     *  if any. Failures are logged but not thrown; the real socket open
     *  surfaces the actual symptom. */
    private suspend fun runVncKnockIfConfigured(profileId: String, host: String) {
        val profile = connectionRepository.getById(profileId) ?: return
        val seq = KnockSequence.parse(
            profile.portKnockSequence,
            delayMs = profile.portKnockDelayMs,
        ).getOrNull() ?: return
        val result = portKnocker.knock(host, seq)
        Log.d(
            TAG,
            if (result.ok) "[knock] ${seq.format()} -> ok in ${result.totalDurationMs}ms"
            else "[knock] ${seq.format()} -> failed after ${result.totalDurationMs}ms: ${result.error?.message}"
        )
    }

    private fun findSshClient(sessionId: String): SshConnection? {
        sshSessionManager.getSession(sessionId)?.let { return it.client }
        moshSessionManager.sessions.value[sessionId]?.sshClient?.let { return it as? SshClient }
        etSessionManager.sessions.value[sessionId]?.sshClient?.let { return it as? SshClient }
        return null
    }

    // --- Lifecycle ---

    private class LoopbackTcpRelay(
        val port: Int,
        val lastDialError: java.util.concurrent.atomic.AtomicReference<Throwable?> =
            java.util.concurrent.atomic.AtomicReference(null),
        private val onClose: () -> Unit,
    ) : java.io.Closeable {
        override fun close() = onClose()
    }

    /**
     * Binds `127.0.0.1:0` and forwards each accepted local socket through
     * [routeFactory] to `[targetHost]:[targetPort]`, supporting multi-channel
     * protocols like SPICE and Conscrypt/OkHttp keep-alive clients like GLKVM.
     */
    private fun startLoopbackTcpRelay(
        routeFactory: javax.net.SocketFactory,
        targetHost: String,
        targetPort: Int,
    ): LoopbackTcpRelay {
        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val activeSockets = java.util.Collections.synchronizedSet(mutableSetOf<java.net.Socket>())
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val lastDialError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val acceptThread = Thread({
            while (!closed.get()) {
                val local = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets.add(local)
                Thread({
                    var remote: java.net.Socket? = null
                    try {
                        remote = routeFactory.createSocket(targetHost, targetPort)
                        // Relayed input is tiny frames; don't let Nagle batch them.
                        runCatching {
                            local.tcpNoDelay = true
                            remote.tcpNoDelay = true
                        }
                        lastDialError.set(null)
                        activeSockets.add(remote)
                        val r = remote
                        val pumpReverse = Thread({
                            try {
                                r.getInputStream().copyTo(local.getOutputStream())
                            } catch (_: Exception) {
                            } finally {
                                runCatching { local.shutdownOutput() }
                            }
                        }, "tunnel-relay-rx").apply { isDaemon = true; start() }
                        try {
                            local.getInputStream().copyTo(r.getOutputStream())
                        } catch (_: Exception) {
                        } finally {
                            runCatching { r.shutdownOutput() }
                        }
                        pumpReverse.join(2_000)
                    } catch (e: Exception) {
                        if (!closed.get()) {
                            lastDialError.set(e)
                            Log.w(TAG, "Tunnel relay connection failed: ${e.message}")
                        }
                    } finally {
                        activeSockets.remove(local)
                        remote?.let { activeSockets.remove(it) }
                        runCatching { local.close() }
                        runCatching { remote?.close() }
                    }
                }, "tunnel-relay-tx").apply { isDaemon = true; start() }
            }
        }, "tunnel-relay-accept").apply { isDaemon = true; start() }

        return LoopbackTcpRelay(server.localPort, lastDialError) {
            if (closed.compareAndSet(false, true)) {
                runCatching { server.close() }
                synchronized(activeSockets) {
                    activeSockets.toList().forEach { runCatching { it.close() } }
                    activeSockets.clear()
                }
                acceptThread.interrupt()
            }
        }
    }

    private fun disconnectTab(tab: DesktopTab) {
        cleanupScope.launch {
            fun clearProfileStateIfNoReplacement(profileId: String?) {
                if (profileId != null && _tabs.value.any { it.id != tab.id && it.profileId == profileId }) {
                    return
                }
                releaseSshTunnelDependent(profileId)
                desktopSessionRegistry.clear(profileId)
                desktopSessionRegistry.clearFrameHandle(profileId)
                desktopSessionRegistry.clearInputHandle(profileId)
                desktopSessionRegistry.clearCloseHandle(profileId)
            }
            when (tab) {
                is DesktopTab.Vnc -> {
                    tab.client.stop()
                    // SSH side via the lease (removes the forward + releases
                    // the dependent, tearing the SSH down if it was opened
                    // solely for this tunnel). No-op if already closed by a
                    // parent-gone cascade. releaseSshTunnelDependent also
                    // covers the WG/Tailscale dependent (and is idempotent).
                    tab.tunnelLease?.close()
                    clearProfileStateIfNoReplacement(tab.profileId)
                }
                is DesktopTab.Rdp -> {
                    if (tab.profileId != null) {
                        val verboseLog = tab.session.drainVerboseLog()
                        connectionLogRepository.logEvent(tab.profileId, ConnectionLog.Status.DISCONNECTED, verboseLog = verboseLog)
                    }
                    tab.session.close()
                    tab.tunnelLease?.close()
                    clearProfileStateIfNoReplacement(tab.profileId)
                }
                is DesktopTab.Spice -> {
                    if (tab.profileId != null) {
                        val verboseLog = tab.session.drainVerboseLog()
                        connectionLogRepository.logEvent(tab.profileId, ConnectionLog.Status.DISCONNECTED, verboseLog = verboseLog)
                    }
                    tab.session.close()
                    runCatching { tab.tunnelRelay?.close() }
                    tab.tunnelLease?.close()
                    clearProfileStateIfNoReplacement(tab.profileId)
                }
                is DesktopTab.Glkvm -> {
                    tab.session.close()
                    runCatching { tab.tunnelRelay?.close() }
                    tab.tunnelLease?.close()
                    clearProfileStateIfNoReplacement(tab.profileId)
                }
                is DesktopTab.Wayland -> {} // compositor lifecycle managed externally
            }
        }
    }

    /**
     * Decrement refcounts on any auto-opened tunnels this profile holds.
     *
     * SSH-side: the v5.24.85 wiring in [ConnectionsViewModel.disconnect]
     * called this for connections-tab disconnects, but the bottom-of-
     * Desktop-tab "Disconnect" button routes through [closeTab] /
     * [disconnectTab] instead — without this call the auto-opened SSH
     * idled on with a green dot in the connections list (#121,
     * KoriKraut on v5.24.89).
     *
     * WireGuard / Tailscale side: a profile that dialled through
     * [TunnelResolver.dial] holds a slot in [TunnelManager]'s dependent
     * set. Release here so the underlying tunnel tears down when the
     * last dependent disconnects (#149).
     *
     * No-op when [profileId] is null (older tabs / Wayland) or when the
     * profile was never registered as a tunnel dependent on either side.
     */
    private fun releaseSshTunnelDependent(profileId: String?) {
        if (profileId == null) return
        sshSessionManager.releaseTunnelDependent(profileId)
        cleanupScope.launch { tunnelResolver.release(profileId) }
    }


    @Volatile
    private var externallyProjectedTabId: String? = null

    @Volatile
    private var phoneDesktopVisible: Boolean = true

    /**
     * Keeps [tabId] unpaused while it is projecting to an external HDMI /
     * DisplayPort / wireless monitor, even if the user selects a different
     * desktop tab on the phone (#790).
     */
    fun setExternallyProjectedTabId(tabId: String?) {
        if (externallyProjectedTabId == tabId) return
        externallyProjectedTabId = tabId
        pauseAllExcept(_activeTabIndex.value)
    }

    /**
     * Pauses the phone-displayed remote desktop viewer whenever the Desktop
     * page is inactive or the Activity stops, while leaving any externally
     * projected session unpaused.
     */
    fun setPhoneDesktopVisible(visible: Boolean) {
        if (phoneDesktopVisible == visible) return
        phoneDesktopVisible = visible
        pauseAllExcept(_activeTabIndex.value)
    }

    private fun pauseAllExcept(activeIndex: Int) {
        val projectedId = externallyProjectedTabId
        val visible = phoneDesktopVisible
        _tabs.value.forEachIndexed { index, tab ->
            val rd = tab.remoteDesktop ?: return@forEachIndexed
            if ((visible && index == activeIndex) || tab.id == projectedId) rd.resume() else rd.pause()
        }
    }

    private suspend fun resolveLabel(profileId: String?): String? {
        if (profileId == null) return null
        return try {
            connectionRepository.getById(profileId)?.label
        } catch (_: Exception) { null }
    }

    private suspend fun resolveColorTag(profileId: String?): Int {
        if (profileId == null) return 0
        return try {
            connectionRepository.getById(profileId)?.colorTag ?: 0
        } catch (_: Exception) { 0 }
    }

    override fun onCleared() {
        super.onCleared()
        _tabs.value.forEach { disconnectTab(it) }
    }
}

/**
 * The remote target for a VNC-over-SSH local forward, as dialled FROM the
 * SSH server. The configured VNC host is honoured verbatim (#538: a distinct
 * machine behind the jump host) except when it names the jump host itself —
 * then loopback, because the server there typically binds 127.0.0.1 only and
 * sshd dialling its own external address refuses (#104). Blank falls back to
 * loopback too.
 */
internal fun vncForwardTarget(vncHost: String?, jumpHost: String?): String = when {
    vncHost.isNullOrBlank() -> "127.0.0.1"
    !jumpHost.isNullOrBlank() && vncHost.trim() == jumpHost.trim() -> "127.0.0.1"
    else -> vncHost.trim()
}

internal fun sortedOciContainers(
    map: Map<String, sh.haven.core.local.OciContainerStatus>,
): List<sh.haven.core.local.OciContainerStatus> =
    map.values.sortedWith(
        compareBy<sh.haven.core.local.OciContainerStatus> { it.spec.composeProject.orEmpty() }
            .thenBy { it.spec.name },
    )
