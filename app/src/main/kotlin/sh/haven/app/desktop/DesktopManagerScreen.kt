package sh.haven.app.desktop

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddToHomeScreen
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Upload
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.launch
import sh.haven.core.local.DesktopManager
import sh.haven.core.local.ProotDns
import sh.haven.core.local.ProotDnsMode
import sh.haven.core.local.ProotManager
import sh.haven.core.local.ProotRouting
import sh.haven.core.local.ProotRoutingConfig
import sh.haven.core.local.ProotRoutingMode
import sh.haven.core.local.SystemVmManager
import sh.haven.core.local.VmArch
import sh.haven.core.local.VmGpuMode
import sh.haven.core.local.proot.Compatibility
import sh.haven.core.local.proot.Distro
import sh.haven.core.local.proot.DistroCatalog
import sh.haven.core.local.proot.MirrorCatalog
import sh.haven.core.local.proot.MirrorRegion
import sh.haven.core.local.proot.PackageFamily
import sh.haven.core.local.uml.UmlDesktopManager
import sh.haven.core.data.preferences.AppWindowDef
import sh.haven.feature.connections.R
import sh.haven.app.R as AppR

/**
 * Desktop-tab Manage view (issue #162 Phase 3c). Hosts the distro picker
 * + rootfs setup progress + DE install/start/stop rows that used to live
 * in a full-screen dialog behind the Connections topbar. Co-located with
 * the session viewer ([DesktopScreen]) so the install path and the run
 * path share one home — `DesktopScreen` toggles between this view and
 * the session tabs via the TopAppBar Manage action.
 *
 * State and actions are read from [DesktopViewModel]; the three
 * composables below (`DesktopManagerSection`, `DesktopRow`,
 * `DesktopSetupDialog`) are otherwise the same shape they had in
 * `feature/connections/.../ConnectionsScreen.kt` pre-3c — moving here
 * was a relocation, not a rewrite.
 */
@Composable
fun DesktopManagerScreen(viewModel: DesktopViewModel = hiltViewModel()) {
    val catalogRev by viewModel.catalogRev.collectAsState()
    val desktopStates by viewModel.desktopStates.collectAsState()
    val desktopSetupState by viewModel.desktopSetupState.collectAsState()
    val activeDistroId by viewModel.activeDistroId.collectAsState()
    val rootfsSetupState by viewModel.rootfsSetupState.collectAsState()
    val installedDesktops = remember(catalogRev, activeDistroId, rootfsSetupState, desktopSetupState) {
        viewModel.installedDesktops
    }
    val installedDistros = remember(catalogRev, activeDistroId, rootfsSetupState) {
        viewModel.installedDistros
    }
    val availableDistros = remember(catalogRev, activeDistroId, rootfsSetupState) {
        viewModel.availableDistros
    }
    val availableForeignDistros = remember(catalogRev, activeDistroId, rootfsSetupState) {
        viewModel.availableForeignDistros
    }
    val usbDrivePicker by viewModel.usbDrivePicker.collectAsState()
    val usbRouteChoice by viewModel.usbRouteChoice.collectAsState()
    val isRootfsReady = remember(catalogRev, activeDistroId, rootfsSetupState) {
        rootfsSetupState is ProotManager.SetupState.Ready || viewModel.isRootfsReady
    }
    val mirrorRegion by viewModel.mirrorRegion.collectAsState()
    val dnsMode by viewModel.dnsMode.collectAsState()
    val dnsServers by viewModel.dnsServers.collectAsState()
    val guestUsername by viewModel.guestUsername.collectAsState()
    val remapLowPorts by viewModel.remapLowPorts.collectAsState()
    val shareStorageWithGuest by viewModel.shareStorageWithGuest.collectAsState()
    val bindAndroidSystem by viewModel.bindAndroidSystem.collectAsState()
    val customBindsRev by viewModel.customBindsRev.collectAsState()
    val usbDriveSessions by viewModel.usbDriveSessions.collectAsState()
    val usbLiveSessions by viewModel.usbLiveSessions.collectAsState()
    val applianceProvisioned by viewModel.applianceProvisioned.collectAsState()
    val customDesktopCommand by viewModel.customDesktopCommand.collectAsState()

    // Both of these are ViewModel-held for the rotation reason above: the
    // app-window draft is 8 fields deep, and the setup dialog carries a
    // password/port the user has already typed.
    val setupDesktopDe by viewModel.setupDesktopDe.collectAsState()
    val appWindowDraft by viewModel.appWindowDraft.collectAsState()
    val showInstalledApps by viewModel.showInstalledApps.collectAsState()
    val appWindowDefs by viewModel.appWindowDefs.collectAsState()
    val launchingIds by viewModel.launchingIds.collectAsState()
    val installingPackIds by viewModel.installingPackIds.collectAsState()
    val guestServices by viewModel.guestServices.collectAsState()
    val installingServicePresetIds by viewModel.installingServicePresetIds.collectAsState()
    val ociContainersMap by viewModel.ociContainersMap.collectAsState()
    val ociContainerLogsDialog by viewModel.ociContainerLogsDialog.collectAsState()
    val ociRunDialog by viewModel.ociRunDialog.collectAsState()
    val importedRecipes by viewModel.importedRecipeManifest.collectAsState()
    val recipeImportDraft by viewModel.recipeImportDraft.collectAsState()
    val recipeCatalogState by viewModel.recipeCatalogState.collectAsState()
    val installedApps by viewModel.installedApps.collectAsState()
    val scanningApps by viewModel.scanningApps.collectAsState()
    val defaultResolution by viewModel.appWindowDefaultResolution.collectAsState()
    val defaultScale by viewModel.appWindowDefaultScale.collectAsState()
    val systemVmState by viewModel.systemVmState.collectAsState()
    val systemVmImages by viewModel.systemVmImages.collectAsState()
    val systemVmBusy by viewModel.systemVmBusy.collectAsState()
    val pinnedItemKeys by viewModel.pinnedItemKeys.collectAsState()
    val lockedItemKeys by viewModel.lockedItemKeys.collectAsState()
    val umlDesktopState by viewModel.umlDesktopState.collectAsState()
    // The import draft is held by the ViewModel, not this composable: a rotation
    // recreates the activity, and neither `remember` nor `rememberSaveable`
    // survives it here (the composable isn't in the composition when state is
    // saved). Flag AND fields together — see the ViewModel for why hoisting
    // only the flag was measurably worse than hoisting nothing.
    val showImportVmDialog by viewModel.showSystemVmImport.collectAsState()
    val importVmLabel by viewModel.systemVmImportLabel.collectAsState()
    val importVmSource by viewModel.systemVmImportSource.collectAsState()
    val importVmArch by viewModel.systemVmImportArch.collectAsState()
    val importVmGpuMode by viewModel.systemVmImportGpuMode.collectAsState()
    val importVmUefi by viewModel.systemVmImportUefi.collectAsState()
    val importVmTpm2 by viewModel.systemVmImportTpm2.collectAsState()
    val importVmPortForwards by viewModel.systemVmImportPortForwards.collectAsState()
    val systemVmPortsDraft by viewModel.systemVmPortsDraft.collectAsState()

    val backendPref by viewModel.primaryDesktopBackendPref.collectAsState()
    val quick = (backendPref.ifEmpty { if (viewModel.umlAvailable) "quick" else "full" }) == "quick"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        PrimaryDesktopSection(
            viewModel = viewModel,
            umlState = umlDesktopState,
            prootStates = desktopStates,
            installedDesktops = installedDesktops,
        )

        // Show only the selected backend's detailed controls so the Manage view
        // does not duplicate Quick (UML) and Full Linux (proot) cards at once.
        if (quick && viewModel.umlAvailable) {
            UmlGuestSection(
                available = viewModel.umlAvailable,
                state = umlDesktopState,
                onInstall = { viewModel.umlInstall(it) },
                onStart = { viewModel.umlStart(it) },
                onStop = { viewModel.umlStop(it) },
            )
        } else {
            DesktopManagerSection(
                viewModel = viewModel,
                installedDesktops = installedDesktops,
                desktopStates = desktopStates,
                desktopSetupState = desktopSetupState,
                activeDistroId = activeDistroId,
                installedDistros = installedDistros,
                availableDistros = availableDistros,
                availableForeignDistros = availableForeignDistros,
                rootfsSetupState = rootfsSetupState,
                isRootfsReady = isRootfsReady,
                mirrorRegion = mirrorRegion,
                onSetMirrorRegion = { viewModel.setMirrorRegion(it) },
                dnsMode = dnsMode,
                onSetDnsMode = { viewModel.setDnsMode(it) },
                dnsServers = dnsServers,
                onSetDnsServers = { viewModel.setDnsServers(it) },
                guestUsername = guestUsername,
                onSetGuestUsername = { viewModel.setGuestUsername(it) },
                remapLowPorts = remapLowPorts,
                onSetRemapLowPorts = { viewModel.setRemapLowPorts(it) },
                shareStorageWithGuest = shareStorageWithGuest,
                onSetShareStorageWithGuest = { viewModel.setShareStorageWithGuest(it) },
                bindAndroidSystem = bindAndroidSystem,
                onSetBindAndroidSystem = { viewModel.setBindAndroidSystem(it) },
                customBindsRev = customBindsRev,
                customBindsFor = { viewModel.customBinds(it) },
                onSetCustomBinds = { id, binds -> viewModel.setCustomBinds(id, binds) },
                onImportRootfs = { id, label, family, source -> viewModel.importRootfs(id, label, family, source) },
                usbDriveSessions = usbDriveSessions,
                onOpenUsbDrive = { viewModel.openUsbDrive() },
                onOpenUsbDriveWritable = { viewModel.openUsbDrive(writable = true) },
                onCloseUsbDrive = { busid -> viewModel.closeUsbDrive(busid) },
                usbLiveSessions = usbLiveSessions,
                onOpenUsbLive = { viewModel.openUsbDriveLive() },
                onOpenUsbLiveWritable = { viewModel.openUsbDriveLive(writable = true) },
                onCloseUsbLive = { busid -> viewModel.closeUsbLive(busid) },
                onUnlockUsbDrivePartition = { busid, devicePath, passphrase -> viewModel.unlockUsbDrivePartition(busid, devicePath, passphrase) },
                applianceProvisioned = applianceProvisioned,
                onDeleteUsbAppliance = { viewModel.deleteUsbAppliance() },
                storedVncPortFor = { viewModel.storedVncPortFor(it) },
                onSwitchDistro = { viewModel.switchActiveDistro(it) },
                onOpenShellForDistro = { viewModel.openShellForDistro(it) },
                onAddDistro = { viewModel.addDistro(it) },
                onAddForeignDistro = { distro, arch -> viewModel.addForeignDistro(distro, arch) },
                onDeleteDistro = { distro, authTitle, authSubtitle ->
                    viewModel.deleteDistro(distro.id, authTitle, authSubtitle)
                },
                onInstall = { de -> viewModel.openDesktopSetup(de, viewModel.suggestVncPortFor(de)) },
                onStart = { viewModel.startDesktop(it) },
                onStop = { viewModel.stopDesktop(it) },
                onOpenTerminalInDesktop = { viewModel.openTerminalInDesktop(it) },
                onUninstall = { viewModel.uninstallDesktop(it) },
                onRetryRootfs = { viewModel.retryRootfsInstall() },
                customDesktopCommand = customDesktopCommand,
                onSetCustomDesktopCommand = { cmd, thenStart -> viewModel.setCustomDesktopCommand(cmd, thenStart) },
            )
        }

        val activeFamilyForPacks = DistroCatalog.lookup(activeDistroId)?.family
        val deviceArch = remember { sh.haven.core.local.proot.Arch.current() }
        val activeArchForPacks = remember(activeDistroId, deviceArch) {
            when {
                activeDistroId.endsWith("-x86_64") -> sh.haven.core.local.proot.Arch.X86_64
                activeDistroId.endsWith("-aarch64") -> sh.haven.core.local.proot.Arch.AARCH64
                activeDistroId.endsWith("-armv7") -> sh.haven.core.local.proot.Arch.ARM
                else -> deviceArch
            }
        }
        val importedPackIds = remember(importedRecipes) {
            importedRecipes.packs.map { it.id }.toSet()
        }
        val importedPresetIds = remember(importedRecipes) {
            importedRecipes.services.map { it.id }.toSet()
        }
        val availablePacks = remember(activeDistroId, activeFamilyForPacks, activeArchForPacks, appWindowDefs, importedRecipes) {
            (sh.haven.core.local.proot.GuestAppCatalog.PACKS + importedRecipes.packs).filter { pack ->
                (activeFamilyForPacks == null || pack.packages.containsKey(activeFamilyForPacks)) &&
                    (activeArchForPacks == null || activeArchForPacks in pack.supportedArches) &&
                    sh.haven.core.local.proot.matchesGuestDistro(pack.distroRules, activeDistroId) &&
                    appWindowDefs.none { it.command == pack.appCommand }
            }
        }

        AppWindowsSection(
            defs = appWindowDefs,
            launchingIds = launchingIds,
            availablePacks = availablePacks,
            importedPackIds = importedPackIds,
            installingPackIds = installingPackIds,
            defaultResolution = defaultResolution,
            defaultScale = defaultScale,
            onLaunch = { viewModel.launchAppWindow(it) },
            onEdit = { def -> viewModel.openAppWindowDialog(def.toDraft()) },
            onDelete = { viewModel.deleteAppWindow(it.id) },
            onPinToHome = { viewModel.pinAppWindow(it) },
            onInstallPack = { viewModel.installAppPack(it) },
            onRemoveImportedPack = { viewModel.removeImportedRecipe(it) },
            onBrowseCatalog = { viewModel.openRecipeCatalog() },
            onImportRecipe = { viewModel.openRecipeImportDialog() },
            onAdd = { viewModel.openAppWindowDialog(DesktopViewModel.AppWindowDraft()) },
            onBrowse = { viewModel.setShowInstalledApps(true) },
            onSetDefaultResolution = { viewModel.setAppWindowDefaultResolution(it) },
            onSetDefaultScale = { viewModel.setAppWindowDefaultScale(it) },
        )

        if (!quick || !viewModel.umlAvailable) {
            val availableServicePresets = remember(activeDistroId, activeFamilyForPacks, activeArchForPacks, guestServices, importedRecipes) {
                (sh.haven.core.local.proot.GuestServiceCatalog.PRESETS + importedRecipes.services).filter { preset ->
                    (activeFamilyForPacks == null || preset.packages.containsKey(activeFamilyForPacks)) &&
                        (activeArchForPacks == null || activeArchForPacks in preset.supportedArches) &&
                        sh.haven.core.local.proot.matchesGuestDistro(preset.distroRules, activeDistroId) &&
                        guestServices.none { it.spec.id == preset.id }
                }
            }
            GuestServicesSection(
                services = guestServices,
                availablePresets = availableServicePresets,
                importedPresetIds = importedPresetIds,
                installingPresetIds = installingServicePresetIds,
                onInstallPreset = { viewModel.installServicePreset(it) },
                onRemoveImportedPreset = { viewModel.removeImportedRecipe(it) },
                onBrowseCatalog = { viewModel.openRecipeCatalog() },
                onImportRecipe = { viewModel.openRecipeImportDialog() },
                onStart = { viewModel.startGuestService(it) },
                onStop = { viewModel.stopGuestService(it) },
                onDelete = { viewModel.deleteGuestService(it) },
            )

            val sortedContainers = remember(ociContainersMap) {
                sortedOciContainers(ociContainersMap)
            }
            val activeOciImageRef = remember(activeDistroId, catalogRev, isRootfsReady) {
                if (isRootfsReady) viewModel.activeDistroOciImageRef(activeDistroId) else null
            }
            val activeDistroLabelForOci = remember(activeDistroId, installedDistros) {
                installedDistros.firstOrNull { it.id == activeDistroId }?.label ?: activeDistroId
            }
            OciContainersSection(
                containers = sortedContainers,
                activeOciDistroLabel = if (activeOciImageRef != null) activeDistroLabelForOci else null,
                onRunActiveDistro = { viewModel.openRunActiveOciDistroDialog() },
                onPullOciImage = { viewModel.openPullOciImage() },
                onStart = { viewModel.startOciContainer(it) },
                onStop = { viewModel.stopOciContainer(it, forceKill = false) },
                onKill = { viewModel.stopOciContainer(it, forceKill = true) },
                onLogs = { viewModel.openOciContainerLogs(it) },
                onOpenShell = { viewModel.openShellForDistro(it) },
                onDelete = { viewModel.removeOciContainer(it) },
            )
        }

        // The QEMU system VM stays last: it's the slowest, most niche path
        // (TCG boot, one at a time) and promoting it would compete with the
        // two desktop backends for the same attention.
        SystemVmSection(
            state = systemVmState,
            images = systemVmImages,
            busy = systemVmBusy,
            pinnedItemKeys = pinnedItemKeys,
            lockedItemKeys = lockedItemKeys,
            onTogglePin = { img ->
                viewModel.toggleItemPinned(sh.haven.core.data.preferences.ProtectedItemKey.systemVm(img.id))
            },
            onToggleLock = { img, title, subtitle ->
                viewModel.toggleItemLocked(
                    sh.haven.core.data.preferences.ProtectedItemKey.systemVm(img.id),
                    title,
                    subtitle,
                )
            },
            onImport = { viewModel.openSystemVmImport() },
            onUpgradeQemu11 = { viewModel.upgradeSystemVmQemu11() },
            onStart = { viewModel.startSystemVm(it.id) },
            onEditPorts = { viewModel.openSystemVmPortsDialog(it) },
            onStop = { viewModel.stopSystemVm() },
            onDelete = { img, authTitle, authSubtitle ->
                viewModel.deleteSystemVmImage(img.id, authTitle, authSubtitle)
            },
        )
    }

    recipeImportDraft?.let { draft ->
        RecipeImportDialog(
            draft = draft,
            onUpdateDraft = { url, sha256, jsonText ->
                viewModel.updateRecipeImportDraft(url = url, sha256 = sha256, jsonText = jsonText)
            },
            onReview = { viewModel.previewRecipeImport() },
            onClearPreview = { viewModel.clearRecipeImportPreview() },
            onConfirm = { viewModel.confirmRecipeImport() },
            onDismiss = { viewModel.dismissRecipeImportDialog() },
        )
    }

    ociContainerLogsDialog?.let { logsState ->
        OciContainerLogsDialog(
            state = logsState,
            onRefresh = { viewModel.refreshOciContainerLogs() },
            onDismiss = { viewModel.dismissOciContainerLogs() },
        )
    }

    ociRunDialog?.let { runDraft ->
        OciRunContainerDialog(
            draft = runDraft,
            onNameChange = { viewModel.updateRunOciContainerDraft(name = it) },
            onCommandChange = { viewModel.updateRunOciContainerDraft(command = it) },
            onPortsChange = { viewModel.updateRunOciContainerDraft(portsSpec = it) },
            onConfirm = { viewModel.confirmRunOciContainer() },
            onDismiss = { viewModel.dismissRunOciContainerDialog() },
        )
    }

    recipeCatalogState?.let { catalogState ->
        val catalogFamily = DistroCatalog.lookup(activeDistroId)?.family
            ?: installedDistros.firstOrNull { it.id == activeDistroId }?.family
        val catalogArch = remember(activeDistroId) {
            val hostArch = sh.haven.core.local.proot.Arch.current()
            when {
                activeDistroId.endsWith("-x86_64") -> sh.haven.core.local.proot.Arch.X86_64
                activeDistroId.endsWith("-aarch64") -> sh.haven.core.local.proot.Arch.AARCH64
                activeDistroId.endsWith("-armv7") -> sh.haven.core.local.proot.Arch.ARM
                else -> hostArch
            }
        }
        val alreadyAddedIds = remember(importedRecipes) {
            (importedRecipes.packs.map { it.id } + importedRecipes.services.map { it.id }).toSet()
        }
        RecipeCatalogDialog(
            state = catalogState,
            activeDistroId = activeDistroId,
            activeFamily = catalogFamily,
            activeArch = catalogArch,
            alreadyAddedIds = alreadyAddedIds,
            onUpdateUrl = { viewModel.updateRecipeCatalogUrl(it) },
            onReload = { viewModel.loadRecipeCatalog() },
            onResetUrl = { viewModel.resetRecipeCatalogUrl() },
            onUpdateSearch = { viewModel.setRecipeCatalogSearch(it) },
            onSetCompatibleOnly = { viewModel.setRecipeCatalogCompatibleOnly(it) },
            onToggleSelect = { viewModel.toggleRecipeCatalogSelection(it) },
            onInspect = { viewModel.inspectRecipeCatalogEntry(it) },
            onClearInspect = { viewModel.clearRecipeCatalogInspection() },
            onConfirmAdd = { viewModel.addSelectedCatalogRecipes() },
            onDismiss = { viewModel.dismissRecipeCatalog() },
        )
    }

    if (showImportVmDialog) {
        SystemVmImportDialog(
            label = importVmLabel,
            source = importVmSource,
            arch = importVmArch,
            gpuMode = importVmGpuMode,
            uefi = importVmUefi,
            tpm2 = importVmTpm2,
            portForwards = importVmPortForwards,
            onLabelChange = { viewModel.setSystemVmImportLabel(it) },
            onSourceChange = { viewModel.setSystemVmImportSource(it) },
            onArchChange = { viewModel.setSystemVmImportArch(it) },
            onGpuModeChange = { viewModel.setSystemVmImportGpuMode(it) },
            onUefiChange = { viewModel.setSystemVmImportUefi(it) },
            onTpm2Change = { viewModel.setSystemVmImportTpm2(it) },
            onPortForwardsChange = { viewModel.setSystemVmImportPortForwards(it) },
            onImport = { viewModel.confirmSystemVmImport() },
            onDismiss = { viewModel.dismissSystemVmImport() },
        )
    }

    systemVmPortsDraft?.let { draft ->
        SystemVmPortsDialog(
            label = draft.label,
            spec = draft.spec,
            onSpecChange = { viewModel.updateSystemVmPortsDraft(it) },
            onSave = { viewModel.saveSystemVmPortsDraft() },
            onDismiss = { viewModel.dismissSystemVmPortsDialog() },
        )
    }

    // Several USB drives attached and the menu item can't guess — list them
    // (the MCP tool disambiguates by deviceName; this is the UI's equivalent).
    usbDrivePicker?.let { picker ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissUsbDrivePicker() },
            title = { Text(stringResource(AppR.string.app_desktop_usb_drive_picker_title)) },
            text = {
                Column {
                    picker.drives.forEach { drive ->
                        val line = listOfNotNull(
                            drive.productName?.takeIf { it.isNotBlank() },
                            drive.deviceName,
                        ).joinToString("  ·  ")
                        TextButton(
                            onClick = {
                                if (picker.live) {
                                    viewModel.openUsbDriveLive(drive.deviceName, picker.writable)
                                } else {
                                    viewModel.openUsbDrive(drive.deviceName, picker.writable)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(line)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { viewModel.dismissUsbDrivePicker() }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    // #603: Android mounted this drive itself — choose the cheap route (browse
    // the mounted volume in Files) or commit to the Linux-VM boot.
    usbRouteChoice?.let { choice ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissUsbRouteChoice() },
            title = {
                Text(
                    stringResource(
                        AppR.string.app_desktop_usb_route_title,
                        listOfNotNull(
                            choice.productName?.takeIf { it.isNotBlank() },
                            choice.deviceName,
                        ).joinToString("  ·  "),
                    ),
                )
            },
            text = {
                Column {
                    Text(
                        stringResource(
                            AppR.string.app_desktop_usb_route_body,
                            choice.match.volume.description ?: choice.match.volume.path,
                        ),
                    )
                    if (!choice.match.writable) {
                        Text(
                            stringResource(AppR.string.app_desktop_usb_route_readonly_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.openUsbDriveDirectly(choice) }) {
                    Text(stringResource(AppR.string.app_desktop_usb_route_browse))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissUsbRouteChoice(); viewModel.openUsbDriveVm(choice.deviceName, choice.writable) }) {
                    Text(stringResource(AppR.string.app_desktop_usb_route_vm))
                }
            },
        )
    }

    if (showInstalledApps) {
        androidx.compose.runtime.LaunchedEffect(Unit) { viewModel.refreshInstalledApps() }
        Dialog(
            onDismissRequest = { viewModel.setShowInstalledApps(false) },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            InstalledAppsScreen(
                result = installedApps,
                scanning = scanningApps,
                onLaunch = { app, fullscreen -> viewModel.launchInstalledApp(app, fullscreen) },
                onClose = { viewModel.setShowInstalledApps(false) },
            )
        }
    }

    // One call site for add and edit now: the draft carries editingId, so Save
    // knows which it is without two near-identical blocks.
    appWindowDraft?.let { draft ->
        AppWindowDialog(
            draft = draft,
            onDraftChange = { viewModel.setAppWindowDraft(it) },
            onSave = { label, command, fullscreen, resolution, scale, runAsRoot ->
                val id = draft.editingId
                if (id == null) {
                    viewModel.addAppWindow(label, command, fullscreen, resolution, scale, runAsRoot)
                } else {
                    viewModel.updateAppWindow(id, label, command, fullscreen, resolution, scale, runAsRoot)
                }
                viewModel.dismissAppWindowDialog()
            },
            onDismiss = { viewModel.dismissAppWindowDialog() },
        )
    }

    // Clear background desktop setup completion even if the user closed the
    // dialog while `setupDesktop` was still running on ProotManager's scope (#840).
    androidx.compose.runtime.LaunchedEffect(desktopSetupState, setupDesktopDe) {
        if (desktopSetupState is ProotManager.DesktopSetupState.Complete && setupDesktopDe == null) {
            viewModel.resetDesktopSetupState()
        }
    }

    setupDesktopDe?.let { de ->
        androidx.compose.runtime.LaunchedEffect(desktopSetupState) {
            if (desktopSetupState is ProotManager.DesktopSetupState.Complete) {
                viewModel.dismissDesktopSetup()
                viewModel.resetDesktopSetupState()
            }
        }
        val activeFamily = DistroCatalog.lookup(activeDistroId)?.family
        val setupDraft by viewModel.desktopSetupDraft.collectAsState()
        DesktopSetupDialog(
            desktopState = desktopSetupState,
            selectedDe = de,
            activeFamily = activeFamily,
            draft = setupDraft,
            onDraftChange = { viewModel.setDesktopSetupDraft(it) },
            onStart = { password, _, addons, vncPort ->
                viewModel.setupDesktop(password, de, addons, vncPort)
            },
            onDismiss = {
                viewModel.dismissDesktopSetup()
                viewModel.resetDesktopSetupState()
            },
        )
    }
}

/**
 * "App windows" section: the user-facing half of the agent's `present_app`.
 * Lists saved single-app windows (user-defined + ones the assistant
 * launched) with Launch/delete, and an add button. Launching opens the same
 * present_media overlay the assistant uses.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppWindowsSection(
    defs: List<AppWindowDef>,
    launchingIds: Set<String>,
    availablePacks: List<sh.haven.core.local.proot.GuestAppPack>,
    importedPackIds: Set<String>,
    installingPackIds: Set<String>,
    defaultResolution: String,
    defaultScale: Float,
    onLaunch: (AppWindowDef) -> Unit,
    onEdit: (AppWindowDef) -> Unit,
    onDelete: (AppWindowDef) -> Unit,
    onPinToHome: (AppWindowDef) -> Unit,
    onInstallPack: (sh.haven.core.local.proot.GuestAppPack) -> Unit,
    onRemoveImportedPack: (String) -> Unit,
    onBrowseCatalog: () -> Unit,
    onImportRecipe: () -> Unit,
    onAdd: () -> Unit,
    onBrowse: () -> Unit,
    onSetDefaultResolution: (String) -> Unit,
    onSetDefaultScale: (Float) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(stringResource(AppR.string.app_desktop_app_windows_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(AppR.string.app_desktop_app_windows_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            if (defs.isEmpty()) {
                Text(
                    stringResource(AppR.string.app_desktop_app_windows_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                defs.forEach { def ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                def.label,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                            )
                            Text(
                                def.command,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                            )
                        }
                        if (def.id in launchingIds) {
                            Box(
                                modifier = Modifier.size(48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        } else {
                            IconButton(onClick = { onLaunch(def) }) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(AppR.string.app_desktop_app_window_launch_cd, def.label))
                            }
                        }
                        IconButton(onClick = { onPinToHome(def) }) {
                            Icon(Icons.Filled.AddToHomeScreen, contentDescription = stringResource(AppR.string.app_desktop_app_window_pin_home_cd, def.label))
                        }
                        IconButton(onClick = { onEdit(def) }) {
                            Icon(Icons.Filled.Edit, contentDescription = stringResource(AppR.string.app_desktop_app_window_edit_cd, def.label))
                        }
                        IconButton(onClick = { onDelete(def) }) {
                            Icon(Icons.Filled.Delete, contentDescription = stringResource(AppR.string.app_desktop_app_window_delete_cd, def.label))
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (availablePacks.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                availablePacks.forEach { pack ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                pack.label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                            )
                            Text(
                                pack.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (pack.id in installingPackIds) {
                            Box(
                                modifier = Modifier.size(48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        } else {
                            IconButton(onClick = { onInstallPack(pack) }) {
                                Icon(Icons.Filled.Download, contentDescription = pack.label)
                            }
                        }
                        if (pack.id in importedPackIds) {
                            IconButton(onClick = { onRemoveImportedPack(pack.id) }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = stringResource(AppR.string.app_desktop_app_window_delete_cd, pack.label),
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onBrowse) { Text(stringResource(AppR.string.app_desktop_browse_installed_apps)) }
                TextButton(onClick = onAdd) { Text(stringResource(AppR.string.app_desktop_add_app_window)) }
                TextButton(onClick = onBrowseCatalog) { Text(stringResource(AppR.string.app_recipe_catalog_button)) }
                TextButton(onClick = onImportRecipe) { Text(stringResource(AppR.string.app_recipe_import_button)) }
            }
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            AppWindowDefaultsRow(
                resolution = defaultResolution,
                scale = defaultScale,
                onSetResolution = onSetDefaultResolution,
                onSetScale = onSetDefaultScale,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OciContainersSection(
    containers: List<sh.haven.core.local.OciContainerStatus>,
    activeOciDistroLabel: String?,
    onRunActiveDistro: () -> Unit,
    onPullOciImage: () -> Unit,
    onStart: (String) -> Unit,
    onStop: (String) -> Unit,
    onKill: (String) -> Unit,
    onLogs: (String) -> Unit,
    onOpenShell: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(stringResource(AppR.string.app_oci_containers_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(AppR.string.app_oci_containers_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            if (containers.isEmpty()) {
                Text(
                    stringResource(AppR.string.app_oci_containers_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                containers.forEach { st ->
                    val spec = st.spec
                    val portsSummary = remember(spec.ports) {
                        spec.ports.joinToString(", ") { pm ->
                            if (pm.published == pm.target) pm.published.toString()
                            else "${pm.published}->${pm.target}"
                        }
                    }
                    val statusText = when (st.state) {
                        sh.haven.core.local.OciContainerState.RUNNING ->
                            if (portsSummary.isNotEmpty()) {
                                stringResource(AppR.string.app_oci_containers_running_ports, portsSummary)
                            } else {
                                stringResource(AppR.string.app_oci_containers_running)
                            }
                        sh.haven.core.local.OciContainerState.STARTING ->
                            stringResource(AppR.string.app_system_vm_starting)
                        sh.haven.core.local.OciContainerState.STOPPED ->
                            stringResource(AppR.string.app_oci_containers_stopped)
                        sh.haven.core.local.OciContainerState.EXITED ->
                            stringResource(AppR.string.app_oci_containers_exited, st.lastExitCode ?: 0)
                        sh.haven.core.local.OciContainerState.ERROR ->
                            st.errorMessage?.takeIf { it.isNotBlank() }
                                ?: stringResource(AppR.string.app_uml_desktop_failed)
                    }
                    val subtitleLine = remember(spec.imageRef, spec.composeProject, statusText) {
                        val prefix = if (!spec.composeProject.isNullOrBlank()) {
                            "${spec.composeProject} · ${spec.imageRef}"
                        } else {
                            spec.imageRef
                        }
                        "$prefix · $statusText"
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(spec.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                                Text(
                                    subtitleLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (st.state == sh.haven.core.local.OciContainerState.ERROR) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            when (st.state) {
                                sh.haven.core.local.OciContainerState.STARTING -> {
                                    Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                    }
                                }
                                sh.haven.core.local.OciContainerState.RUNNING -> {
                                    TextButton(onClick = { onStop(spec.id) }) {
                                        Text(stringResource(AppR.string.app_system_vm_stop))
                                    }
                                    TextButton(onClick = { onKill(spec.id) }) {
                                        Text(stringResource(AppR.string.app_oci_containers_kill))
                                    }
                                }
                                else -> {
                                    IconButton(onClick = { onStart(spec.id) }) {
                                        Icon(
                                            Icons.Filled.PlayArrow,
                                            contentDescription = stringResource(AppR.string.app_system_vm_start_cd, spec.name),
                                        )
                                    }
                                }
                            }
                            TextButton(onClick = { onLogs(spec.id) }) {
                                Text(stringResource(AppR.string.app_oci_containers_logs))
                            }
                            IconButton(onClick = { onOpenShell(spec.distroId) }) {
                                Icon(
                                    Icons.Filled.Terminal,
                                    contentDescription = stringResource(AppR.string.app_oci_containers_shell_cd, spec.name),
                                )
                            }
                            IconButton(onClick = { onDelete(spec.id) }) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = stringResource(AppR.string.app_system_vm_delete_cd, spec.name),
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }

            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (activeOciDistroLabel != null) {
                    TextButton(onClick = onRunActiveDistro) {
                        Text(stringResource(AppR.string.app_oci_containers_run_active, activeOciDistroLabel))
                    }
                }
                TextButton(onClick = onPullOciImage) {
                    Text(stringResource(AppR.string.app_desktop_pull_oci_image))
                }
            }
        }
    }
}

@Composable
private fun OciContainerLogsDialog(
    state: DesktopViewModel.OciContainerLogDialogState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(AppR.string.app_oci_containers_logs_title, state.containerName),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            val logsBody = if (state.lines.isEmpty()) {
                stringResource(AppR.string.app_oci_containers_logs_empty)
            } else {
                state.lines.joinToString("\n")
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (state.processes.isNotEmpty()) {
                    Text(
                        text = stringResource(AppR.string.app_oci_containers_processes_heading, state.processes.size),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.height(4.dp))
                    val procTable = remember(state.processes) {
                        buildString {
                            append(String.format(java.util.Locale.ROOT, "%-7s %-7s %-5s %s\n", "PID", "PPID", "STAT", "CMD"))
                            state.processes.forEach { p ->
                                append(String.format(java.util.Locale.ROOT, "%-7d %-7d %-5s %s\n", p.pid, p.ppid, p.state, p.command))
                            }
                        }.trimEnd()
                    }
                    Text(
                        text = procTable,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    text = logsBody,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onRefresh) {
                Text(stringResource(AppR.string.app_oci_containers_logs_refresh))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(AppR.string.common_close))
            }
        },
    )
}

@Composable
private fun OciRunContainerDialog(
    draft: sh.haven.core.local.OciContainerRunDraft,
    onNameChange: (String) -> Unit,
    onCommandChange: (String) -> Unit,
    onPortsChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(AppR.string.app_oci_containers_run_active, draft.imageRef),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = onNameChange,
                    label = { Text(stringResource(AppR.string.app_oci_containers_run_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.command,
                    onValueChange = onCommandChange,
                    label = { Text(stringResource(AppR.string.app_oci_containers_run_command_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.portsSpec,
                    onValueChange = onPortsChange,
                    label = { Text(stringResource(AppR.string.app_oci_containers_run_ports_label)) },
                    supportingText = {
                        Text(stringResource(AppR.string.app_oci_containers_run_ports_hint))
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = draft.name.isNotBlank()) {
                Text(stringResource(AppR.string.app_oci_containers_run_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(AppR.string.common_cancel))
            }
        },
    )
}

@Composable
private fun GuestServicesSection(
    services: List<sh.haven.core.local.GuestServiceManager.GuestServiceInstance>,
    availablePresets: List<sh.haven.core.local.proot.GuestServicePreset>,
    importedPresetIds: Set<String>,
    installingPresetIds: Set<String>,
    onInstallPreset: (sh.haven.core.local.proot.GuestServicePreset) -> Unit,
    onRemoveImportedPreset: (String) -> Unit,
    onBrowseCatalog: () -> Unit,
    onImportRecipe: () -> Unit,
    onStart: (String) -> Unit,
    onStop: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(stringResource(AppR.string.app_guest_services_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(AppR.string.app_guest_services_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            services.forEach { inst ->
                val spec = inst.spec
                val statusText = when (inst.state) {
                    sh.haven.core.local.GuestServiceManager.ServiceState.RUNNING ->
                        if (spec.port > 0) stringResource(AppR.string.app_guest_services_running, spec.port)
                        else stringResource(AppR.string.app_uml_desktop_installed)
                    sh.haven.core.local.GuestServiceManager.ServiceState.STARTING ->
                        stringResource(AppR.string.app_system_vm_starting)
                    sh.haven.core.local.GuestServiceManager.ServiceState.ERROR ->
                        inst.errorMessage?.takeIf { it.isNotBlank() } ?: stringResource(AppR.string.app_uml_desktop_failed)
                    sh.haven.core.local.GuestServiceManager.ServiceState.STOPPED ->
                        if (spec.port > 0) stringResource(AppR.string.app_guest_services_stopped, spec.port)
                        else stringResource(AppR.string.app_uml_desktop_installed)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(spec.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        Text(
                            statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (inst.state == sh.haven.core.local.GuestServiceManager.ServiceState.ERROR) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    when (inst.state) {
                        sh.haven.core.local.GuestServiceManager.ServiceState.STARTING -> {
                            Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        }
                        sh.haven.core.local.GuestServiceManager.ServiceState.RUNNING -> {
                            TextButton(onClick = { onStop(spec.id) }) {
                                Text(stringResource(AppR.string.app_system_vm_stop))
                            }
                        }
                        else -> {
                            IconButton(onClick = { onStart(spec.id) }) {
                                Icon(
                                    Icons.Filled.PlayArrow,
                                    contentDescription = stringResource(AppR.string.app_system_vm_start_cd, spec.label),
                                )
                            }
                        }
                    }
                    IconButton(onClick = { onDelete(spec.id) }) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = stringResource(AppR.string.app_system_vm_delete_cd, spec.label),
                        )
                    }
                }
                HorizontalDivider()
            }

            availablePresets.forEach { preset ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(preset.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                        Text(
                            preset.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (preset.id in installingPresetIds) {
                        Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        }
                    } else {
                        IconButton(onClick = { onInstallPreset(preset) }) {
                            Icon(Icons.Filled.Download, contentDescription = preset.label)
                        }
                    }
                    if (preset.id in importedPresetIds) {
                        IconButton(onClick = { onRemoveImportedPreset(preset.id) }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = stringResource(AppR.string.app_system_vm_delete_cd, preset.label),
                            )
                        }
                    }
                }
                HorizontalDivider()
            }

            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onBrowseCatalog) {
                    Text(stringResource(AppR.string.app_recipe_catalog_button))
                }
                TextButton(onClick = onImportRecipe) {
                    Text(stringResource(AppR.string.app_recipe_import_button))
                }
            }
        }
    }
}

@Composable
private fun RecipeCatalogDialog(
    state: DesktopViewModel.RecipeCatalogState,
    activeDistroId: String,
    activeFamily: sh.haven.core.local.proot.PackageFamily?,
    activeArch: sh.haven.core.local.proot.Arch?,
    alreadyAddedIds: Set<String>,
    onUpdateUrl: (String) -> Unit,
    onReload: () -> Unit,
    onResetUrl: () -> Unit,
    onUpdateSearch: (String) -> Unit,
    onSetCompatibleOnly: (Boolean) -> Unit,
    onToggleSelect: (String) -> Unit,
    onInspect: (String) -> Unit,
    onClearInspect: () -> Unit,
    onConfirmAdd: () -> Unit,
    onDismiss: () -> Unit,
) {
    val inspecting = state.inspectingScript != null
    val query = state.searchQuery.trim().lowercase()
    val filteredPacks = remember(state.manifest, query, state.compatibleOnly, activeDistroId, activeFamily, activeArch) {
        state.manifest?.packs.orEmpty().filter { pack ->
            val matchesQuery = query.isEmpty() ||
                pack.id.lowercase().contains(query) ||
                pack.label.lowercase().contains(query) ||
                pack.description.lowercase().contains(query)
            val compatible = !state.compatibleOnly || (
                (activeFamily == null || pack.packages.containsKey(activeFamily)) &&
                    (activeArch == null || activeArch in pack.supportedArches) &&
                    sh.haven.core.local.proot.matchesGuestDistro(pack.distroRules, activeDistroId)
                )
            matchesQuery && compatible
        }
    }
    val filteredServices = remember(state.manifest, query, state.compatibleOnly, activeDistroId, activeFamily, activeArch) {
        state.manifest?.services.orEmpty().filter { svc ->
            val matchesQuery = query.isEmpty() ||
                svc.id.lowercase().contains(query) ||
                svc.label.lowercase().contains(query) ||
                svc.description.lowercase().contains(query)
            val compatible = !state.compatibleOnly || (
                (activeFamily == null || svc.packages.containsKey(activeFamily)) &&
                    (activeArch == null || activeArch in svc.supportedArches) &&
                    sh.haven.core.local.proot.matchesGuestDistro(svc.distroRules, activeDistroId)
                )
            matchesQuery && compatible
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (inspecting) {
                    state.inspectingTitle ?: stringResource(AppR.string.app_recipe_catalog_title)
                } else {
                    stringResource(AppR.string.app_recipe_catalog_title)
                },
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (inspecting) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(260.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                        ) {
                            Text(
                                text = state.inspectingScript.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                } else {
                    Text(
                        stringResource(AppR.string.app_recipe_catalog_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = state.url,
                            onValueChange = onUpdateUrl,
                            label = { Text(stringResource(AppR.string.app_recipe_catalog_url_label)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(6.dp))
                        TextButton(onClick = onReload, enabled = !state.loading) {
                            Text(stringResource(AppR.string.app_recipe_catalog_reload))
                        }
                    }
                    if (state.url.trim() != sh.haven.core.local.proot.GuestRecipeRepository.DEFAULT_CATALOG_URL) {
                        TextButton(onClick = onResetUrl, enabled = !state.loading) {
                            Text(stringResource(AppR.string.app_recipe_catalog_reset_url))
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = state.searchQuery,
                        onValueChange = onUpdateSearch,
                        label = { Text(stringResource(AppR.string.app_recipe_catalog_search_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    FilterChip(
                        selected = state.compatibleOnly,
                        onClick = { onSetCompatibleOnly(!state.compatibleOnly) },
                        label = { Text(stringResource(AppR.string.app_recipe_catalog_compatible_only)) },
                    )
                    if (state.loading) {
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    state.error?.let { err ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (!state.loading && state.manifest != null) {
                        Spacer(Modifier.height(8.dp))
                        if (filteredPacks.isEmpty() && filteredServices.isEmpty()) {
                            Text(
                                stringResource(AppR.string.app_recipe_catalog_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            if (filteredPacks.isNotEmpty()) {
                                Text(
                                    stringResource(AppR.string.app_recipe_catalog_packs_heading, filteredPacks.size),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Spacer(Modifier.height(4.dp))
                                filteredPacks.forEach { pack ->
                                    val added = pack.id in alreadyAddedIds
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !added) { onToggleSelect(pack.id) }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = added || pack.id in state.selectedIds,
                                            onCheckedChange = if (added) null else ({ onToggleSelect(pack.id) }),
                                            enabled = !added,
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(pack.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                            Text(
                                                pack.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (added) {
                                            Text(
                                                stringResource(AppR.string.app_recipe_catalog_already_added),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        TextButton(onClick = { onInspect(pack.id) }) {
                                            Text(stringResource(AppR.string.app_recipe_catalog_inspect_script))
                                        }
                                    }
                                    HorizontalDivider()
                                }
                            }
                            if (filteredServices.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    stringResource(AppR.string.app_recipe_catalog_services_heading, filteredServices.size),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                                Spacer(Modifier.height(4.dp))
                                filteredServices.forEach { svc ->
                                    val added = svc.id in alreadyAddedIds
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !added) { onToggleSelect(svc.id) }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = added || svc.id in state.selectedIds,
                                            onCheckedChange = if (added) null else ({ onToggleSelect(svc.id) }),
                                            enabled = !added,
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(svc.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                            Text(
                                                svc.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (added) {
                                            Text(
                                                stringResource(AppR.string.app_recipe_catalog_already_added),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        TextButton(onClick = { onInspect(svc.id) }) {
                                            Text(stringResource(AppR.string.app_recipe_catalog_inspect_script))
                                        }
                                    }
                                    HorizontalDivider()
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!inspecting) {
                TextButton(
                    onClick = onConfirmAdd,
                    enabled = !state.loading && state.selectedIds.isNotEmpty(),
                ) {
                    Text(stringResource(AppR.string.app_recipe_catalog_add_selected, state.selectedIds.size))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { if (inspecting) onClearInspect() else onDismiss() },
                enabled = !state.loading,
            ) {
                Text(
                    if (inspecting) {
                        stringResource(AppR.string.app_recipe_catalog_back)
                    } else {
                        stringResource(R.string.common_cancel)
                    },
                )
            }
        },
    )
}

@Composable
private fun RecipeImportDialog(
    draft: DesktopViewModel.RecipeImportDraft,
    onUpdateDraft: (url: String?, sha256: String?, jsonText: String?) -> Unit,
    onReview: () -> Unit,
    onClearPreview: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val ioScope = rememberCoroutineScope()
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            ioScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            if (out.size() + n > sh.haven.core.local.proot.GuestRecipeRepository.MAX_MANIFEST_BYTES) {
                                error("File exceeds 1 MiB limit")
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: error("Unable to open selected file")
                    bytes.toString(Charsets.UTF_8)
                }.onSuccess { text ->
                    onUpdateDraft(null, null, text)
                }
            }
        }
    }

    val showingPreview = draft.previewScripts != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_recipe_import_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (!showingPreview) {
                    Text(
                        stringResource(AppR.string.app_recipe_import_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = draft.url,
                        onValueChange = { onUpdateDraft(it, null, null) },
                        label = { Text(stringResource(AppR.string.app_recipe_import_url_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = draft.sha256,
                        onValueChange = { onUpdateDraft(null, it, null) },
                        label = { Text(stringResource(AppR.string.app_recipe_import_sha256_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { filePicker.launch(arrayOf("application/json", "text/*")) }) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(AppR.string.app_recipe_import_load_file))
                    }
                    OutlinedTextField(
                        value = draft.jsonText,
                        onValueChange = { onUpdateDraft(null, null, it) },
                        label = { Text(stringResource(AppR.string.app_recipe_import_json_label)) },
                        minLines = 3,
                        maxLines = 6,
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    draft.previewSummary?.let { summary ->
                        Text(summary, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(8.dp))
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                        ) {
                            Text(
                                text = draft.previewScripts.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
                if (draft.loading) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                draft.error?.let { err ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            if (!showingPreview) {
                TextButton(
                    onClick = onReview,
                    enabled = !draft.loading && (draft.url.isNotBlank() || draft.jsonText.isNotBlank()),
                ) {
                    Text(stringResource(AppR.string.app_recipe_import_review))
                }
            } else {
                TextButton(onClick = onConfirm, enabled = !draft.loading) {
                    Text(stringResource(AppR.string.app_recipe_import_confirm))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = { if (showingPreview) onClearPreview() else onDismiss() },
                enabled = !draft.loading,
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/**
 * "System VM" section (#326): boots a full QEMU x86_64 Linux VM in the active
 * distro and views it over VNC on loopback. Lists imported disk images with
 * Start/Delete, an Import button, and — while one is running — a Stop control.
 * Only one VM runs at a time (TCG + phone RAM), so Start is disabled whenever
 * any VM is up or the manager is busy importing/booting.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SystemVmSection(
    state: SystemVmManager.VmState?,
    images: List<SystemVmManager.VmImage>,
    busy: Boolean,
    pinnedItemKeys: Set<String> = emptySet(),
    lockedItemKeys: Set<String> = emptySet(),
    onTogglePin: (SystemVmManager.VmImage) -> Unit = {},
    onToggleLock: (SystemVmManager.VmImage, title: String, subtitle: String) -> Unit = { _, _, _ -> },
    onImport: () -> Unit,
    onUpgradeQemu11: () -> Unit,
    onStart: (SystemVmManager.VmImage) -> Unit,
    onEditPorts: (SystemVmManager.VmImage) -> Unit,
    onStop: () -> Unit,
    onDelete: (SystemVmManager.VmImage, authTitle: String, authSubtitle: String) -> Unit,
) {
    val running = state?.status == SystemVmManager.Status.RUNNING
    val starting = state?.status == SystemVmManager.Status.STARTING
    // Local copy: vncPort/portForwards are core:local properties, which can't smart-cast across the module boundary.
    val vncPort = state?.vncPort
    val activeForwards = state?.portForwards.orEmpty()
    val collapsible = images.isEmpty() && !running && !starting && !busy
    var vmPendingDelete by remember { mutableStateOf<SystemVmManager.VmImage?>(null) }

    vmPendingDelete?.let { pendingVm ->
        val deleteAuthTitle = stringResource(AppR.string.app_item_auth_delete_title)
        val authSubtitle = stringResource(AppR.string.app_item_auth_subtitle, pendingVm.label)
        AlertDialog(
            onDismissRequest = { vmPendingDelete = null },
            icon = { Icon(Icons.Filled.Delete, contentDescription = null) },
            title = { Text(stringResource(AppR.string.app_system_vm_delete_confirm_title, pendingVm.label)) },
            text = { Text(stringResource(AppR.string.app_system_vm_delete_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(pendingVm, deleteAuthTitle, authSubtitle)
                    vmPendingDelete = null
                }) {
                    Text(
                        stringResource(R.string.common_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { vmPendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    @Composable
    fun Body() {
        Text(
            stringResource(AppR.string.app_system_vm_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))

        if (running || starting) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (running && vncPort != null) {
                        if (activeForwards.isNotEmpty()) {
                            stringResource(
                                AppR.string.app_system_vm_running_with_ports,
                                vncPort,
                                activeForwards.joinToString(", ") { it.formatSpec() },
                            )
                        } else {
                            stringResource(AppR.string.app_system_vm_running, vncPort)
                        }
                    } else {
                        stringResource(AppR.string.app_system_vm_starting)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onStop) {
                    Icon(Icons.Filled.Stop, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(AppR.string.app_system_vm_stop))
                }
            }
            HorizontalDivider()
        }

        if (images.isEmpty()) {
            Text(
                stringResource(AppR.string.app_system_vm_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val orderedImages = remember(images, pinnedItemKeys) {
                sh.haven.core.data.preferences.ProtectedItemKey.sortPinnedFirst(images, pinnedItemKeys) {
                    sh.haven.core.data.preferences.ProtectedItemKey.systemVm(it.id)
                }
            }
            orderedImages.forEach { img ->
                val vmKey = sh.haven.core.data.preferences.ProtectedItemKey.systemVm(img.id)
                val isPinned = vmKey in pinnedItemKeys
                val isLocked = vmKey in lockedItemKeys
                val unlockAuthTitle = stringResource(AppR.string.app_item_auth_unlock_title)
                val authSubtitle = stringResource(AppR.string.app_item_auth_subtitle, img.label)
                var rowMenuOpen by remember(img.id) { mutableStateOf(false) }

                sh.haven.core.ui.SwipeLockBox(
                    isLocked = isLocked,
                    actionContentDescription = stringResource(
                        if (isLocked) AppR.string.app_item_unlock else AppR.string.app_item_lock,
                    ),
                    onToggleLock = { onToggleLock(img, unlockAuthTitle, authSubtitle) },
                    enabled = !busy,
                ) {
                    Box {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .combinedClickable(
                                        onClick = {},
                                        onLongClick = { rowMenuOpen = true },
                                    ),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        img.label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (isPinned) {
                                        Spacer(Modifier.width(4.dp))
                                        Icon(
                                            Icons.Filled.PushPin,
                                            contentDescription = stringResource(AppR.string.app_item_pinned_cd),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                    if (isLocked) {
                                        Spacer(Modifier.width(4.dp))
                                        Icon(
                                            Icons.Filled.Lock,
                                            contentDescription = stringResource(AppR.string.app_item_locked_cd),
                                            tint = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                                val extras = buildList {
                                    add(img.arch.id)
                                    if (img.gpuMode != VmGpuMode.STD) add(img.gpuMode.id)
                                    if (img.uefi) add("UEFI")
                                    if (img.tpm2) add("TPM2")
                                    if (img.portForwards.isNotEmpty()) {
                                        add("TCP " + img.portForwards.joinToString(",") { it.formatSpec() })
                                    }
                                }.joinToString(" · ")
                                Text(
                                    "%,d MB · %s".format(img.sizeBytes / (1024 * 1024), extras),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = { onStart(img) },
                                enabled = !busy && !running && !starting,
                            ) {
                                Icon(
                                    Icons.Filled.PlayArrow,
                                    contentDescription = stringResource(AppR.string.app_system_vm_start_cd, img.label),
                                )
                            }
                            IconButton(onClick = { onEditPorts(img) }, enabled = !busy) {
                                Icon(
                                    Icons.Filled.Edit,
                                    contentDescription = stringResource(AppR.string.app_system_vm_edit_ports_cd, img.label),
                                )
                            }
                            if (isLocked) {
                                IconButton(
                                    onClick = { onToggleLock(img, unlockAuthTitle, authSubtitle) },
                                    enabled = !busy,
                                ) {
                                    Icon(
                                        Icons.Filled.Lock,
                                        contentDescription = stringResource(AppR.string.app_item_unlock),
                                        tint = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            } else {
                                IconButton(onClick = { vmPendingDelete = img }, enabled = !busy) {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = stringResource(AppR.string.app_system_vm_delete_cd, img.label),
                                    )
                                }
                            }
                        }

                        DropdownMenu(
                            expanded = rowMenuOpen,
                            onDismissRequest = { rowMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(
                                            if (isPinned) AppR.string.app_item_unpin else AppR.string.app_item_pin,
                                        ),
                                    )
                                },
                                leadingIcon = { Icon(Icons.Filled.PushPin, null) },
                                onClick = {
                                    rowMenuOpen = false
                                    onTogglePin(img)
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(
                                            if (isLocked) AppR.string.app_item_unlock else AppR.string.app_item_lock,
                                        ),
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        if (isLocked) Icons.Filled.LockOpen else Icons.Filled.Lock,
                                        null,
                                    )
                                },
                                onClick = {
                                    rowMenuOpen = false
                                    onToggleLock(img, unlockAuthTitle, authSubtitle)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(AppR.string.app_system_vm_edit_ports_cd, img.label)) },
                                leadingIcon = { Icon(Icons.Filled.Edit, null) },
                                enabled = !busy,
                                onClick = {
                                    rowMenuOpen = false
                                    onEditPorts(img)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.common_delete)) },
                                leadingIcon = {
                                    Icon(
                                        if (isLocked) Icons.Filled.Lock else Icons.Filled.Delete,
                                        null,
                                    )
                                },
                                enabled = !busy && !isLocked,
                                onClick = {
                                    if (!isLocked) {
                                        rowMenuOpen = false
                                        vmPendingDelete = img
                                    }
                                },
                            )
                        }
                    }
                }
                HorizontalDivider()
            }
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onImport, enabled = !busy) {
                Text(stringResource(AppR.string.app_system_vm_import))
            }
            TextButton(onClick = onUpgradeQemu11, enabled = !busy) {
                Text(stringResource(AppR.string.app_system_vm_upgrade_qemu11))
            }
            if (busy) {
                Spacer(Modifier.width(4.dp))
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(20.dp)
                        .align(Alignment.CenterVertically),
                )
            }
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            if (collapsible) {
                ExpandableSection(title = stringResource(AppR.string.app_system_vm_title)) {
                    Spacer(Modifier.height(4.dp))
                    Body()
                }
            } else {
                Text(stringResource(AppR.string.app_system_vm_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Body()
            }
        }
    }
}

/**
 * The Desktop screen's hero action: one "Start" that launches whichever
 * backend the user last chose — Quick (the UML guest, ~4 s) or Full (proot,
 * any distro / 6 desktops / GPU apps) — with the backend named on the button
 * so there is no surprise about what will come up, and a one-line switch to
 * the other. The choice is last-used (see [DesktopViewModel.primaryBackend]),
 * so an existing proot user's button still says Full; a first-run user gets
 * the fast path when the UML payload is present. Running desktops from either
 * backend are listed here as chips with Stop, which unifies *state* without
 * pretending the two backends share stop semantics.
 *
 * The detailed per-DE / per-kind controls stay in the sections below; this
 * card is the "I want a desktop now" verb, not a replacement for them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrimaryDesktopSection(
    viewModel: DesktopViewModel,
    umlState: Map<UmlDesktopManager.Kind, UmlDesktopManager.DesktopState>,
    prootStates: Map<ProotManager.DesktopEnvironment, DesktopManager.DesktopInstance>,
    installedDesktops: Set<ProotManager.DesktopEnvironment>,
) {
    // Collected, not read through the ViewModel's plain getter: the switch
    // link only writes the preference, and nothing else on this screen
    // changes with it — a getter read would leave the button label stale
    // until some unrelated state recomposed the screen.
    val backendPref by viewModel.primaryDesktopBackendPref.collectAsState()
    val umlAvailable = viewModel.umlAvailable
    val quick = (backendPref.ifEmpty { if (umlAvailable) "quick" else "full" }) == "quick"
    // Quick is ready whenever the UML payload is present (startDesktop auto-installs
    // the requested kind in the same guest boot on first run); Full can start
    // when a proot DE is installed.
    val quickReady = umlAvailable
    val fullReady = installedDesktops.isNotEmpty()
    val busy = umlState.values.any {
        it.status == UmlDesktopManager.DesktopState.Status.STARTING ||
            it.status == UmlDesktopManager.DesktopState.Status.INSTALLING
    } || prootStates.values.any {
        it.state == DesktopManager.DesktopState.STARTING
    }
    val canStart = (quick && quickReady) || (!quick && fullReady)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                stringResource(AppR.string.app_desktop_primary_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(
                    if (quick) AppR.string.app_desktop_primary_subline_quick
                    else AppR.string.app_desktop_primary_subline_full,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { viewModel.startPrimaryDesktop() },
                    enabled = canStart && !busy,
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(
                            if (quick) AppR.string.app_desktop_primary_start_quick
                            else AppR.string.app_desktop_primary_start_full,
                        ),
                    )
                }
                if (busy) {
                    Spacer(Modifier.width(8.dp))
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                }
            }
            // Offer the switch whenever UML is available so the user can toggle
            // between Quick (UML) and Full Linux (proot) controls below.
            if (umlAvailable) {
                TextButton(onClick = { viewModel.setPrimaryBackend(if (quick) "full" else "quick") }) {
                    Text(
                        stringResource(
                            if (quick) AppR.string.app_desktop_primary_switch_to_full
                            else AppR.string.app_desktop_primary_switch_to_quick,
                        ),
                    )
                }
            }

            val running = buildList {
                umlState.forEach { (kind, st) ->
                    if (st.status == UmlDesktopManager.DesktopState.Status.RUNNING) {
                        add(stringResource(AppR.string.app_desktop_primary_chip_quick, kind.title) to
                            { viewModel.umlStop(kind) })
                    }
                }
                prootStates.forEach { (de, inst) ->
                    if (inst.state == DesktopManager.DesktopState.RUNNING) {
                        add(stringResource(AppR.string.app_desktop_primary_chip_full, de.label) to
                            { viewModel.stopDesktop(de) })
                    }
                }
            }
            if (running.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(AppR.string.app_desktop_primary_running),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    running.forEach { (label, stop) ->
                        AssistChip(
                            onClick = stop,
                            label = { Text(label) },
                            leadingIcon = { Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * "UML guest desktop" section (docs/plans/uml-dm.md stage 2): the proot
 * desktop rows' mirror for desktops running inside the UML guest's own
 * kernel. Install = apk add in a headless guest; Start = boots the guest
 * with a passt forward, runs the recipe, and the ViewModel opens the VNC
 * tab when the banner answers; Stop = poweroff. One UML desktop at a time
 * (each is a full kernel with a 2 GiB cap), so Start/Install are disabled
 * while one is up — proot rows have no such constraint.
 */
@Composable
private fun UmlGuestSection(
    available: Boolean,
    state: Map<UmlDesktopManager.Kind, UmlDesktopManager.DesktopState>,
    onInstall: (UmlDesktopManager.Kind) -> Unit,
    onStart: (UmlDesktopManager.Kind) -> Unit,
    onStop: (UmlDesktopManager.Kind) -> Unit,
) {
    if (!available) return
    val busy = state.values.any {
        it.status == UmlDesktopManager.DesktopState.Status.INSTALLING ||
            it.status == UmlDesktopManager.DesktopState.Status.STARTING
    }
    val anyRunning = state.values.any {
        it.status == UmlDesktopManager.DesktopState.Status.RUNNING
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                stringResource(AppR.string.app_uml_desktop_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(AppR.string.app_uml_desktop_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            UmlDesktopManager.Kind.values().forEach { kind ->
                val st = state[kind] ?: UmlDesktopManager.DesktopState(kind)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(kind.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                        Text(
                            umlRowStatus(st),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!st.installed) {
                        TextButton(
                            onClick = { onInstall(kind) },
                            enabled = !busy && st.status == UmlDesktopManager.DesktopState.Status.STOPPED,
                        ) {
                            Text(stringResource(AppR.string.app_uml_desktop_install))
                        }
                    }
                    if (st.status == UmlDesktopManager.DesktopState.Status.RUNNING) {
                        TextButton(
                            onClick = { onStop(kind) },
                            enabled = !busy,
                        ) {
                            Icon(Icons.Filled.Stop, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(AppR.string.app_system_vm_stop))
                        }
                    } else {
                        // Start works from a stop, error, or not-yet-installed state
                        // (startDesktop auto-installs in the same guest boot on first run).
                        IconButton(
                            onClick = { onStart(kind) },
                            enabled = !busy && !anyRunning,
                        ) {
                            Icon(
                                Icons.Filled.PlayArrow,
                                contentDescription = stringResource(AppR.string.app_uml_desktop_start_cd, kind.title),
                            )
                        }
                    }
                }
                if (st.status == UmlDesktopManager.DesktopState.Status.ERROR) {
                    st.error?.let { err ->
                        Text(
                            err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

/** One-line status for a UML desktop row. */
@Composable
private fun umlRowStatus(st: UmlDesktopManager.DesktopState): String = when (st.status) {
    UmlDesktopManager.DesktopState.Status.STOPPED -> stringResource(
        if (st.installed) AppR.string.app_uml_desktop_installed
        else AppR.string.app_uml_desktop_not_installed,
    )
    UmlDesktopManager.DesktopState.Status.INSTALLING ->
        stringResource(AppR.string.app_uml_desktop_installing)
    UmlDesktopManager.DesktopState.Status.STARTING ->
        stringResource(AppR.string.app_uml_desktop_starting, st.port ?: 0)
    UmlDesktopManager.DesktopState.Status.RUNNING ->
        stringResource(AppR.string.app_uml_desktop_running, st.port ?: 0)
    UmlDesktopManager.DesktopState.Status.ERROR ->
        stringResource(AppR.string.app_uml_desktop_failed)
}

/**
 * Import dialog for a system-VM disk image: a name, a URL or on-device path,
 * and which CPU the image is for.
 *
 * The architecture has to be asked here because a qcow2 doesn't record it and
 * nothing downstream can infer it — an arm64 image booted on the x86_64 target
 * doesn't fail, it sits on a machine with no bootable device until the user
 * gives up. Chips rather than a switch: this is an enum row, not an on/off.
 *
 * Stateless by design: the draft lives in the ViewModel so a rotation can't
 * quietly reset it (see DesktopViewModel.showSystemVmImport).
 *
 * Two containers (#558): a dialog on ordinary screens, a bottom sheet when the
 * window is height-compact (landscape phones). The dialog WINDOW caps its own
 * height at ~85% of a short screen no matter what modifier goes on the content
 * — six attempts are catalogued on the issue — so the arch chips clipped in
 * landscape and no in-dialog change could recover the space. The sheet is the
 * app's existing pattern for content that owns the short axis
 * (AttachOptionsSheet, MediaActions) and scrolls instead of clipping. Portrait
 * keeps the dialog, which renders correctly there and matches every other
 * dialog on this screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SystemVmImportDialog(
    label: String,
    source: String,
    arch: VmArch,
    gpuMode: VmGpuMode,
    uefi: Boolean,
    tpm2: Boolean,
    portForwards: String,
    onLabelChange: (String) -> Unit,
    onSourceChange: (String) -> Unit,
    onArchChange: (VmArch) -> Unit,
    onGpuModeChange: (VmGpuMode) -> Unit,
    onUefiChange: (Boolean) -> Unit,
    onTpm2Change: (Boolean) -> Unit,
    onPortForwardsChange: (String) -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val heightCompact = LocalConfiguration.current.screenHeightDp < 480
    if (heightCompact) {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            dragHandle = null,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(AppR.string.app_system_vm_import_title),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
                    TextButton(
                        onClick = onImport,
                        enabled = label.isNotBlank() && source.isNotBlank(),
                    ) {
                        Text(stringResource(AppR.string.app_system_vm_import))
                    }
                }
                Spacer(Modifier.height(4.dp))
                SystemVmImportFields(
                    label = label,
                    source = source,
                    arch = arch,
                    gpuMode = gpuMode,
                    uefi = uefi,
                    tpm2 = tpm2,
                    portForwards = portForwards,
                    onLabelChange = onLabelChange,
                    onSourceChange = onSourceChange,
                    onArchChange = onArchChange,
                    onGpuModeChange = onGpuModeChange,
                    onUefiChange = onUefiChange,
                    onTpm2Change = onTpm2Change,
                    onPortForwardsChange = onPortForwardsChange,
                )
            }
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(AppR.string.app_system_vm_import_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    SystemVmImportFields(
                        label = label,
                        source = source,
                        arch = arch,
                        gpuMode = gpuMode,
                        uefi = uefi,
                        tpm2 = tpm2,
                        portForwards = portForwards,
                        onLabelChange = onLabelChange,
                        onSourceChange = onSourceChange,
                        onArchChange = onArchChange,
                        onGpuModeChange = onGpuModeChange,
                        onUefiChange = onUefiChange,
                        onTpm2Change = onTpm2Change,
                        onPortForwardsChange = onPortForwardsChange,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onImport,
                    enabled = label.isNotBlank() && source.isNotBlank(),
                ) {
                    Text(stringResource(AppR.string.app_system_vm_import))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

/** The import form body, shared by the dialog and bottom-sheet containers. */
@Composable
private fun SystemVmImportFields(
    label: String,
    source: String,
    arch: VmArch,
    gpuMode: VmGpuMode,
    uefi: Boolean,
    tpm2: Boolean,
    portForwards: String,
    onLabelChange: (String) -> Unit,
    onSourceChange: (String) -> Unit,
    onArchChange: (VmArch) -> Unit,
    onGpuModeChange: (VmGpuMode) -> Unit,
    onUefiChange: (Boolean) -> Unit,
    onTpm2Change: (Boolean) -> Unit,
    onPortForwardsChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = label,
        onValueChange = onLabelChange,
        label = { Text(stringResource(AppR.string.app_system_vm_import_label)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = source,
        onValueChange = onSourceChange,
        label = { Text(stringResource(AppR.string.app_system_vm_import_source)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(12.dp))
    Text(
        stringResource(AppR.string.app_system_vm_import_arch),
        style = MaterialTheme.typography.titleSmall,
    )
    Spacer(Modifier.height(4.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        VmArch.entries.forEach { candidate ->
            FilterChip(
                selected = arch == candidate,
                onClick = { onArchChange(candidate) },
                label = { Text(candidate.id) },
            )
        }
    }
    Spacer(Modifier.height(4.dp))
    Text(
        stringResource(AppR.string.app_system_vm_import_arch_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(12.dp))
    Text(
        stringResource(AppR.string.app_system_vm_import_gpu),
        style = MaterialTheme.typography.titleSmall,
    )
    Spacer(Modifier.height(4.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        VmGpuMode.entries.forEach { candidate ->
            FilterChip(
                selected = gpuMode == candidate,
                onClick = { onGpuModeChange(candidate) },
                label = { Text(candidate.id) },
            )
        }
    }
    if (arch == VmArch.X86_64) {
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onUefiChange(!uefi) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(AppR.string.app_system_vm_import_uefi),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(checked = uefi, onCheckedChange = onUefiChange)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onTpm2Change(!tpm2) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(AppR.string.app_system_vm_import_tpm2),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = tpm2, onCheckedChange = onTpm2Change)
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = portForwards,
        onValueChange = onPortForwardsChange,
        label = { Text(stringResource(AppR.string.app_system_vm_import_ports)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(4.dp))
    Text(
        stringResource(AppR.string.app_system_vm_import_ports_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SystemVmPortsDialog(
    label: String,
    spec: String,
    onSpecChange: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_system_vm_edit_ports_title, label)) },
        text = {
            Column {
                OutlinedTextField(
                    value = spec,
                    onValueChange = onSpecChange,
                    label = { Text(stringResource(AppR.string.app_system_vm_import_ports)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(AppR.string.app_system_vm_import_ports_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onSave) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** The global "Default display" defaults (resolution + scale) for all app windows. */
@Composable
private fun AppWindowDefaultsRow(
    resolution: String,
    scale: Float,
    onSetResolution: (String) -> Unit,
    onSetScale: (Float) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(AppR.string.app_desktop_app_window_defaults),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        Icon(
            if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = null,
        )
    }
    if (expanded) {
        val isPreset = resolution in APP_WINDOW_RES_PRESETS
        var customMode by remember(resolution) { mutableStateOf(!isPreset) }
        var customText by remember(resolution) { mutableStateOf(if (!isPreset) resolution else "") }
        Spacer(Modifier.height(4.dp))
        Text(stringResource(AppR.string.app_desktop_app_window_resolution), style = MaterialTheme.typography.labelMedium)
        ResolutionChips(
            includeDefault = false,
            token = if (customMode) null else resolution,
            customMode = customMode,
            customRes = customText,
            onPickPreset = { customMode = false; onSetResolution(it ?: "auto") },
            onPickCustom = { customMode = true },
            onCustomResChange = { customText = it; if (WXH_REGEX.matches(it.trim())) onSetResolution(it.trim().lowercase()) },
        )
        Spacer(Modifier.height(4.dp))
        Text(stringResource(AppR.string.app_desktop_app_window_scale), style = MaterialTheme.typography.labelMedium)
        ScaleChips(includeDefault = false, scale = scale, onPick = { onSetScale(it ?: 1f) })
    }
}

/** Preset resolution tokens the chips offer (everything else is "Custom"). */
private val APP_WINDOW_RES_PRESETS = setOf("auto", "720x1280", "1080x1920", "1280x720")

/**
 * Seed an edit draft from a stored def. Lives here, next to
 * [APP_WINDOW_RES_PRESETS], because deciding custom-vs-preset resolution is UI
 * knowledge the ViewModel has no business holding.
 */
private fun AppWindowDef.toDraft(): DesktopViewModel.AppWindowDraft {
    val isCustom = resolution != null && resolution !in APP_WINDOW_RES_PRESETS
    return DesktopViewModel.AppWindowDraft(
        editingId = id,
        label = label,
        command = command,
        fullscreen = fullscreen,
        runAsRoot = runAsRoot,
        resToken = if (isCustom) null else resolution,
        customMode = isCustom,
        customRes = if (isCustom) resolution!! else "",
        scale = scale,
    )
}
private val WXH_REGEX = Regex("""\d{2,5}x\d{2,5}""", RegexOption.IGNORE_CASE)

/**
 * Add (when [initial] is null) or edit an app-window definition. Prefills from
 * [initial]; [onSave] gets label, command, fullscreen, the resolution token
 * (null = use the global default) and scale (null = use the global default).
 */
@Composable
private fun AppWindowDialog(
    draft: DesktopViewModel.AppWindowDraft,
    onDraftChange: (DesktopViewModel.AppWindowDraft) -> Unit,
    onSave: (label: String, command: String, fullscreen: Boolean, resolution: String?, scale: Float?, runAsRoot: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    // Stateless: the draft lives in DesktopViewModel so a rotation cannot wipe
    // eight fields of half-entered app-window config. See AppWindowDef.toDraft()
    // for the seeding, which is where the resolution presets stay.
    val label = draft.label
    val command = draft.command
    val fullscreen = draft.fullscreen
    val runAsRoot = draft.runAsRoot
    val resToken = draft.resToken
    val customMode = draft.customMode
    val customRes = draft.customRes
    val scale = draft.scale
    val editing = draft.editingId != null
    val customValid = !customMode || WXH_REGEX.matches(customRes.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing) stringResource(AppR.string.app_desktop_edit_app_window_title) else stringResource(AppR.string.app_desktop_add_app_window_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { onDraftChange(draft.copy(label = it)) },
                    label = { Text(stringResource(R.string.common_label)) },
                    placeholder = { Text(stringResource(AppR.string.app_desktop_app_window_label_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = command,
                    onValueChange = { onDraftChange(draft.copy(command = it)) },
                    label = { Text(stringResource(AppR.string.app_desktop_app_window_command_label)) },
                    placeholder = { Text(stringResource(AppR.string.app_desktop_app_window_command_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(AppR.string.app_desktop_app_window_fullscreen), modifier = Modifier.weight(1f))
                    Switch(checked = fullscreen, onCheckedChange = { onDraftChange(draft.copy(fullscreen = it)) })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(AppR.string.app_desktop_app_window_run_as_root))
                        Text(
                            stringResource(AppR.string.app_desktop_app_window_run_as_root_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = runAsRoot, onCheckedChange = { onDraftChange(draft.copy(runAsRoot = it)) })
                }
                Spacer(Modifier.height(8.dp))
                Text(stringResource(AppR.string.app_desktop_app_window_resolution), style = MaterialTheme.typography.labelMedium)
                ResolutionChips(
                    includeDefault = true,
                    token = resToken,
                    customMode = customMode,
                    customRes = customRes,
                    onPickPreset = { onDraftChange(draft.copy(resToken = it, customMode = false)) },
                    onPickCustom = { onDraftChange(draft.copy(customMode = true)) },
                    onCustomResChange = { onDraftChange(draft.copy(customRes = it)) },
                )
                Spacer(Modifier.height(8.dp))
                Text(stringResource(AppR.string.app_desktop_app_window_scale), style = MaterialTheme.typography.labelMedium)
                ScaleChips(includeDefault = true, scale = scale, onPick = { onDraftChange(draft.copy(scale = it)) })
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val resolution = if (customMode) customRes.trim().lowercase().ifBlank { null } else resToken
                    onSave(label.trim(), command.trim(), fullscreen, resolution, scale, runAsRoot)
                },
                enabled = command.isNotBlank() && customValid,
            ) { Text(if (editing) stringResource(R.string.common_save) else stringResource(R.string.common_add)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** Resolution chip row (+ a custom WxH field when Custom is picked). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResolutionChips(
    includeDefault: Boolean,
    token: String?,
    customMode: Boolean,
    customRes: String,
    onPickPreset: (String?) -> Unit,
    onPickCustom: () -> Unit,
    onCustomResChange: (String) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (includeDefault) {
            FilterChip(
                selected = !customMode && token == null,
                onClick = { onPickPreset(null) },
                label = { Text(stringResource(AppR.string.app_desktop_opt_default)) },
            )
        }
        FilterChip(
            selected = !customMode && token == "auto",
            onClick = { onPickPreset("auto") },
            label = { Text(stringResource(AppR.string.app_desktop_res_auto)) },
        )
        FilterChip(selected = !customMode && token == "720x1280", onClick = { onPickPreset("720x1280") }, label = { Text("720p") })
        FilterChip(selected = !customMode && token == "1080x1920", onClick = { onPickPreset("1080x1920") }, label = { Text("1080p") })
        FilterChip(
            selected = !customMode && token == "1280x720",
            onClick = { onPickPreset("1280x720") },
            label = { Text(stringResource(AppR.string.app_desktop_res_landscape)) },
        )
        FilterChip(
            selected = customMode,
            onClick = onPickCustom,
            label = { Text(stringResource(AppR.string.app_desktop_res_custom)) },
        )
    }
    if (customMode) {
        OutlinedTextField(
            value = customRes,
            onValueChange = onCustomResChange,
            singleLine = true,
            placeholder = { Text(stringResource(AppR.string.app_desktop_res_custom_hint)) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Scale chip row (1×/1.5×/2×, plus Default when [includeDefault]). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScaleChips(includeDefault: Boolean, scale: Float?, onPick: (Float?) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (includeDefault) {
            FilterChip(
                selected = scale == null,
                onClick = { onPick(null) },
                label = { Text(stringResource(AppR.string.app_desktop_opt_default)) },
            )
        }
        FilterChip(selected = scale == 1f, onClick = { onPick(1f) }, label = { Text("1×") })
        FilterChip(selected = scale == 1.5f, onClick = { onPick(1.5f) }, label = { Text("1.5×") })
        FilterChip(selected = scale == 2f, onClick = { onPick(2f) }, label = { Text("2×") })
    }
}

@Composable
private fun mirrorRegionLabel(r: MirrorRegion): String = when (r) {
    MirrorRegion.DEFAULT -> stringResource(AppR.string.app_desktop_mirror_default)
    MirrorRegion.EUROPE -> stringResource(AppR.string.app_desktop_mirror_europe)
    MirrorRegion.ASIA -> stringResource(AppR.string.app_desktop_mirror_asia)
    MirrorRegion.AMERICAS -> stringResource(AppR.string.app_desktop_mirror_americas)
}

/**
 * A tappable header that folds [content] away — collapsed by default — so the
 * accumulating Manage-screen options (mirror region, launch toggles, custom
 * mounts) don't push the distro picker + desktop list off the bottom.
 */
@Composable
private fun ExpandableSection(title: String, content: @Composable () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Icon(
            if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = null,
        )
    }
    if (expanded) {
        Column { content() }
    }
}

/** Global package-mirror region picker (#263), styled like the distro chip. */
@Composable
private fun MirrorRegionRow(region: MirrorRegion, onSelect: (MirrorRegion) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Text(
        stringResource(AppR.string.app_desktop_mirror_title),
        style = MaterialTheme.typography.titleSmall,
    )
    Spacer(Modifier.height(2.dp))
    Text(
        stringResource(AppR.string.app_desktop_mirror_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(mirrorRegionLabel(region)) },
            trailingIcon = {
                Icon(
                    Icons.Filled.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MirrorRegion.entries.forEach { r ->
                DropdownMenuItem(
                    text = { Text(mirrorRegionLabel(r)) },
                    leadingIcon = if (r == region) {
                        {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        onSelect(r)
                        open = false
                    },
                )
            }
        }
    }
}

/**
 * Guest DNS selection (#446). Android has no /etc/resolv.conf, so Haven writes the
 * guest's; it used to hardcode public resolvers, which fails *silently* on networks
 * that only route DNS to their own resolver - installs just hang with no clue why.
 */
@Composable
private fun GuestDnsRow(
    mode: ProotDnsMode,
    servers: String,
    onSelectMode: (ProotDnsMode) -> Unit,
    onServersChange: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Text(
        stringResource(AppR.string.app_desktop_dns_title),
        style = MaterialTheme.typography.titleSmall,
    )
    Spacer(Modifier.height(2.dp))
    Text(
        stringResource(AppR.string.app_desktop_dns_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(dnsModeLabel(mode)) },
            trailingIcon = {
                Icon(
                    Icons.Filled.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ProotDnsMode.entries.forEach { candidate ->
                DropdownMenuItem(
                    text = { Text(dnsModeLabel(candidate)) },
                    leadingIcon = if (candidate == mode) {
                        {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        onSelectMode(candidate)
                        open = false
                    },
                )
            }
        }
    }
    if (mode == ProotDnsMode.CUSTOM) {
        val hasInvalidTokens = remember(servers) { ProotDns.invalidTokens(servers).isNotEmpty() }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = servers,
            onValueChange = onServersChange,
            label = { Text(stringResource(AppR.string.app_desktop_dns_custom_label)) },
            placeholder = { Text(stringResource(AppR.string.app_desktop_dns_custom_hint)) },
            isError = hasInvalidTokens,
            supportingText = if (hasInvalidTokens) {
                { Text(stringResource(AppR.string.app_desktop_dns_custom_err_invalid)) }
            } else {
                null
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun dnsModeLabel(mode: ProotDnsMode): String = when (mode) {
    ProotDnsMode.SYSTEM -> stringResource(AppR.string.app_desktop_dns_mode_system)
    ProotDnsMode.PUBLIC -> stringResource(AppR.string.app_desktop_dns_mode_public)
    ProotDnsMode.CUSTOM -> stringResource(AppR.string.app_desktop_dns_mode_custom)
}

/**
 * Container engine selector (#573). Rendered only when `libchrootng.so` is
 * packaged (`arm64-v8a` builds) so `x86_64` / `armeabi-v7a` hosts never show a
 * dead option. Uses `FilterChip`s per Haven's enum-picker convention.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuestEngineRow(
    engine: ProotManager.GuestEngine,
    onSelectEngine: (ProotManager.GuestEngine) -> Unit,
) {
    Text(
        stringResource(AppR.string.app_desktop_engine_title),
        style = MaterialTheme.typography.titleSmall,
    )
    Spacer(Modifier.height(2.dp))
    Text(
        stringResource(AppR.string.app_desktop_engine_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ProotManager.GuestEngine.entries.forEach { candidate ->
            FilterChip(
                selected = candidate == engine,
                onClick = { onSelectEngine(candidate) },
                label = { Text(guestEngineLabel(candidate)) },
            )
        }
    }
}

@Composable
private fun guestEngineLabel(engine: ProotManager.GuestEngine): String = when (engine) {
    ProotManager.GuestEngine.PROOT -> stringResource(AppR.string.app_desktop_engine_proot)
    ProotManager.GuestEngine.CHROOT_NG -> stringResource(AppR.string.app_desktop_engine_chroot_ng)
}

/**
 * Per-distro network proxy routing (#835). Complements [GuestDnsRow] with
 * `ALL_PROXY`/`HTTP_PROXY`/`HTTPS_PROXY`/`NO_PROXY` export, saved Haven tunnel
 * SOCKS5 loopback bring-up, inline validation, reset/clear, and optional
 * `proxychains4` wrapping.
 */
@Composable
private fun GuestRoutingRow(
    distroLabel: String,
    config: ProotRoutingConfig,
    savedTunnels: List<sh.haven.core.data.db.entities.TunnelConfig>,
    onConfigChange: (ProotRoutingConfig) -> Unit,
    onReset: () -> Unit,
) {
    var modeMenuOpen by remember { mutableStateOf(false) }
    var tunnelMenuOpen by remember { mutableStateOf(false) }
    val validationError = remember(config) { ProotRouting.validate(config) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(AppR.string.app_desktop_routing_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        if (!config.isDefault) {
            TextButton(onClick = onReset) {
                Text(stringResource(AppR.string.app_desktop_routing_reset))
            }
        }
    }
    Spacer(Modifier.height(2.dp))
    Text(
        stringResource(AppR.string.app_desktop_routing_description, distroLabel),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(4.dp))
    Box {
        AssistChip(
            onClick = { modeMenuOpen = true },
            label = { Text(routingModeLabel(config.mode)) },
            trailingIcon = {
                Icon(
                    Icons.Filled.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
        )
        DropdownMenu(expanded = modeMenuOpen, onDismissRequest = { modeMenuOpen = false }) {
            ProotRoutingMode.entries.forEach { candidate ->
                DropdownMenuItem(
                    text = { Text(routingModeLabel(candidate)) },
                    leadingIcon = if (candidate == config.mode) {
                        {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        onConfigChange(config.copy(mode = candidate))
                        modeMenuOpen = false
                    },
                )
            }
        }
    }

    when (config.mode) {
        ProotRoutingMode.FOLLOW_TUNNEL, ProotRoutingMode.DIRECT -> Unit
        ProotRoutingMode.HAVEN_TUNNEL -> {
            Spacer(Modifier.height(8.dp))
            if (savedTunnels.isEmpty()) {
                Text(
                    stringResource(AppR.string.app_desktop_routing_no_tunnels),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val selectedTunnel = savedTunnels.firstOrNull { it.id == config.tunnelConfigId }
                val chipText = if (selectedTunnel != null) {
                    "${selectedTunnel.label} (${selectedTunnel.type})"
                } else {
                    stringResource(AppR.string.app_desktop_routing_tunnel_select)
                }
                Box {
                    AssistChip(
                        onClick = { tunnelMenuOpen = true },
                        label = { Text(chipText) },
                        trailingIcon = {
                            Icon(
                                Icons.Filled.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    DropdownMenu(expanded = tunnelMenuOpen, onDismissRequest = { tunnelMenuOpen = false }) {
                        savedTunnels.forEach { tunnel ->
                            DropdownMenuItem(
                                text = { Text("${tunnel.label} (${tunnel.type})") },
                                leadingIcon = if (tunnel.id == config.tunnelConfigId) {
                                    {
                                        Icon(
                                            Icons.Filled.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    onConfigChange(config.copy(tunnelConfigId = tunnel.id))
                                    tunnelMenuOpen = false
                                },
                            )
                        }
                    }
                }
                if (validationError == ProotRouting.ValidationError.MISSING_TUNNEL) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(AppR.string.app_desktop_routing_err_missing_tunnel),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = config.noProxy,
                onValueChange = { onConfigChange(config.copy(noProxy = it)) },
                label = { Text(stringResource(AppR.string.app_desktop_routing_no_proxy_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        ProotRoutingMode.SOCKS5, ProotRoutingMode.HTTP -> {
            Spacer(Modifier.height(8.dp))
            val hintRes = if (config.mode == ProotRoutingMode.SOCKS5) {
                AppR.string.app_desktop_routing_socks5_hint
            } else {
                AppR.string.app_desktop_routing_http_hint
            }
            OutlinedTextField(
                value = config.proxyUrl,
                onValueChange = { onConfigChange(config.copy(proxyUrl = it)) },
                label = { Text(stringResource(AppR.string.app_desktop_routing_proxy_label)) },
                placeholder = { Text(stringResource(hintRes)) },
                isError = validationError != null,
                supportingText = validationError?.let { err ->
                    { Text(routingValidationErrorText(err)) }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = config.noProxy,
                onValueChange = { onConfigChange(config.copy(noProxy = it)) },
                label = { Text(stringResource(AppR.string.app_desktop_routing_no_proxy_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (config.mode != ProotRoutingMode.DIRECT) {
        Spacer(Modifier.height(8.dp))
        BindingToggleRow(
            title = stringResource(AppR.string.app_desktop_routing_block_direct_title),
            description = stringResource(AppR.string.app_desktop_routing_block_direct_description),
            checked = config.blockDirectTraffic,
            onCheckedChange = { onConfigChange(config.copy(blockDirectTraffic = it)) },
        )
        Spacer(Modifier.height(8.dp))
        BindingToggleRow(
            title = stringResource(AppR.string.app_desktop_routing_proxychains_title),
            description = stringResource(AppR.string.app_desktop_routing_proxychains_description),
            checked = config.useProxychains,
            onCheckedChange = { onConfigChange(config.copy(useProxychains = it)) },
        )
    }
}

@Composable
private fun routingModeLabel(mode: ProotRoutingMode): String = when (mode) {
    ProotRoutingMode.FOLLOW_TUNNEL -> stringResource(AppR.string.app_desktop_routing_mode_follow_tunnel)
    ProotRoutingMode.DIRECT -> stringResource(AppR.string.app_desktop_routing_mode_direct)
    ProotRoutingMode.HAVEN_TUNNEL -> stringResource(AppR.string.app_desktop_routing_mode_haven_tunnel)
    ProotRoutingMode.SOCKS5 -> stringResource(AppR.string.app_desktop_routing_mode_socks5)
    ProotRoutingMode.HTTP -> stringResource(AppR.string.app_desktop_routing_mode_http)
}

@Composable
private fun routingValidationErrorText(error: ProotRouting.ValidationError): String = when (error) {
    ProotRouting.ValidationError.MISSING_TUNNEL -> stringResource(AppR.string.app_desktop_routing_err_missing_tunnel)
    ProotRouting.ValidationError.MISSING_PROXY_URL -> stringResource(AppR.string.app_desktop_routing_err_missing_url)
    ProotRouting.ValidationError.SCHEME_MISMATCH_SOCKS5 -> stringResource(AppR.string.app_desktop_routing_err_scheme_socks5)
    ProotRouting.ValidationError.SCHEME_MISMATCH_HTTP -> stringResource(AppR.string.app_desktop_routing_err_scheme_http)
    ProotRouting.ValidationError.INVALID_HOST -> stringResource(AppR.string.app_desktop_routing_err_invalid_host)
    ProotRouting.ValidationError.INVALID_PORT -> stringResource(AppR.string.app_desktop_routing_err_invalid_port)
}

/**
 * Guest non-root user (#718). When non-blank and not "root", Haven provisions
 * `/home/<user>` (uid 1000) with passwordless sudo in `/etc/sudoers.d/99-haven`
 * and runs local shells and X11 desktops via PRoot `-i 1000:1000`.
 */
@Composable
private fun GuestUserRow(
    distroId: String,
    distroLabel: String,
    username: String,
    fallbackUsername: String,
    hasOverride: Boolean,
    onUsernameChange: (String) -> Unit,
    onReset: () -> Unit,
) {
    var draft by remember(distroId) { mutableStateOf(username) }
    val trimmed = draft.trim()
    val isInvalid = trimmed.isNotEmpty() &&
        !trimmed.equals("root", ignoreCase = true) &&
        ProotManager.sanitizeGuestUsername(trimmed).isEmpty()

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "${stringResource(AppR.string.app_desktop_guest_user_title)} ($distroLabel)",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        if (hasOverride) {
            TextButton(
                onClick = {
                    val nextDraft = fallbackUsername
                    onReset()
                    draft = nextDraft
                },
            ) {
                Text(stringResource(AppR.string.app_desktop_routing_reset))
            }
        }
    }
    Spacer(Modifier.height(2.dp))
    Text(
        stringResource(AppR.string.app_desktop_guest_user_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = draft,
        onValueChange = { updated ->
            draft = updated
            if (updated.isBlank() || updated.trim().equals("root", ignoreCase = true)) {
                onUsernameChange("")
            } else {
                val clean = ProotManager.sanitizeGuestUsername(updated)
                if (clean.isNotEmpty()) {
                    onUsernameChange(clean)
                }
            }
        },
        label = { Text(stringResource(AppR.string.app_desktop_guest_user_label)) },
        placeholder = { Text(stringResource(AppR.string.app_desktop_guest_user_hint)) },
        isError = isInvalid,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** A title + description + Switch row, styled like [MirrorRegionRow]. */
@Composable
private fun BindingToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(2.dp))
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DesktopManagerSection(
    installedDesktops: Set<ProotManager.DesktopEnvironment>,
    desktopStates: Map<ProotManager.DesktopEnvironment, DesktopManager.DesktopInstance>,
    desktopSetupState: ProotManager.DesktopSetupState,
    activeDistroId: String,
    installedDistros: List<Distro>,
    availableDistros: List<Distro>,
    availableForeignDistros: List<Pair<Distro, sh.haven.core.local.proot.Arch>>,
    rootfsSetupState: ProotManager.SetupState,
    isRootfsReady: Boolean,
    mirrorRegion: MirrorRegion,
    onSetMirrorRegion: (MirrorRegion) -> Unit,
    dnsMode: ProotDnsMode,
    onSetDnsMode: (ProotDnsMode) -> Unit,
    dnsServers: String,
    onSetDnsServers: (String) -> Unit,
    guestUsername: String,
    onSetGuestUsername: (String) -> Unit,
    remapLowPorts: Boolean,
    onSetRemapLowPorts: (Boolean) -> Unit,
    shareStorageWithGuest: Boolean,
    onSetShareStorageWithGuest: (Boolean) -> Unit,
    bindAndroidSystem: Boolean,
    onSetBindAndroidSystem: (Boolean) -> Unit,
    customBindsRev: Int,
    customBindsFor: (String) -> List<sh.haven.core.local.proot.CustomBind>,
    onSetCustomBinds: (String, List<sh.haven.core.local.proot.CustomBind>) -> Unit,
    onImportRootfs: (String, String, sh.haven.core.local.proot.PackageFamily, String) -> Unit,
    usbDriveSessions: Map<String, sh.haven.app.usb.UsbDriveVmManager.Status>,
    onOpenUsbDrive: () -> Unit,
    onOpenUsbDriveWritable: () -> Unit,
    onCloseUsbDrive: (busid: String) -> Unit,
    usbLiveSessions: Map<String, sh.haven.app.usb.UmlRecoveryManager.Status>,
    onOpenUsbLive: () -> Unit,
    onOpenUsbLiveWritable: () -> Unit,
    onCloseUsbLive: (busid: String) -> Unit,
    onUnlockUsbDrivePartition: (busid: String, devicePath: String, passphrase: String) -> Unit,
    applianceProvisioned: Boolean,
    onDeleteUsbAppliance: () -> Unit,
    storedVncPortFor: (ProotManager.DesktopEnvironment) -> Int?,
    onSwitchDistro: (String) -> Unit,
    onOpenShellForDistro: (String) -> Unit,
    onAddDistro: (Distro) -> Unit,
    onAddForeignDistro: (Distro, sh.haven.core.local.proot.Arch) -> Unit,
    onDeleteDistro: (Distro, authTitle: String, authSubtitle: String) -> Unit,
    onInstall: (ProotManager.DesktopEnvironment) -> Unit,
    onStart: (ProotManager.DesktopEnvironment) -> Unit,
    onStop: (ProotManager.DesktopEnvironment) -> Unit,
    onOpenTerminalInDesktop: (ProotManager.DesktopEnvironment) -> Unit,
    onUninstall: (ProotManager.DesktopEnvironment) -> Unit,
    onRetryRootfs: () -> Unit,
    customDesktopCommand: String,
    onSetCustomDesktopCommand: (command: String, thenStart: Boolean) -> Unit,
    // Dialog drafts live in the ViewModel so a rotation cannot take a
    // half-filled dialog with it; this section owns four of them, and threading
    // a dozen state+callback parameters for that would be worse than the
    // coupling.
    viewModel: DesktopViewModel,
) {
    var distroMenuOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var pendingExportDistroId by rememberSaveable { mutableStateOf<String?>(null) }
    val exportRootfsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/gzip"),
    ) { uri ->
        val distroId = pendingExportDistroId
        pendingExportDistroId = null
        if (uri != null && distroId != null) {
            viewModel.exportRootfsToUri(context, distroId, uri)
        }
    }
    val importRootfsFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.stageImportRootfsUri(context, uri)
        }
    }
    val showImportDialog by viewModel.showImportRootfs.collectAsState()
    val showPullOciDialog by viewModel.showPullOciImage.collectAsState()
    val showCustomBindsDialog by viewModel.showCustomBinds.collectAsState()
    // #361: non-null while the Custom (X11) command dialog is open; true =
    // opened via Start on a blank command, so Save also starts the desktop.
    val customCmdDialogStartAfter by viewModel.customCmdStartAfter.collectAsState()
    val showWritableConfirm by viewModel.showUsbWritableConfirm.collectAsState()
    // #379: which distro's delete is awaiting confirmation (null = none).
    // The delete IconButton sits one tap away from Open-shell, so guard the
    // destructive rootfs wipe behind a confirm dialog.
    val distroPendingDelete by viewModel.distroPendingDelete.collectAsState()
    val pinnedItemKeys by viewModel.pinnedItemKeys.collectAsState()
    val lockedItemKeys by viewModel.lockedItemKeys.collectAsState()
    // #620: which distro add is awaiting confirmation (null = none). The
    // "+ <name>" rows start a few-hundred-MB download on tap, so guard them
    // behind a confirm the same way the delete row is guarded above.
    val distroPendingAdd by viewModel.distroPendingAdd.collectAsState()
    // Which locked partition's unlock dialog is open (null = none) — the
    // owning session's busid + the mount-dir name (e.g. "sdb2").
    var unlockingPartition by remember { mutableStateOf<Pair<String, String>?>(null) }
    val usbDriveActiveCount = usbDriveSessions.values.count {
        it.phase == sh.haven.app.usb.UsbDriveVmManager.Phase.OPENING || it.phase == sh.haven.app.usb.UsbDriveVmManager.Phase.READY
    }
    val usbDriveAtCapacity = usbDriveActiveCount >= sh.haven.core.local.QemuManager.MAX_CONCURRENT_DRIVES

    val baseDistroLabel = installedDistros.firstOrNull { it.id == activeDistroId }?.label
        ?: DistroCatalog.lookup(activeDistroId)?.label
        ?: activeDistroId
    val rootfsSetupInFlight = rootfsSetupState is ProotManager.SetupState.Downloading ||
        rootfsSetupState is ProotManager.SetupState.Extracting ||
        rootfsSetupState is ProotManager.SetupState.Initializing
    val activeDistroLabel = if (installedDistros.isEmpty() && !isRootfsReady && !rootfsSetupInFlight && rootfsSetupState !is ProotManager.SetupState.Error) {
        baseDistroLabel + stringResource(AppR.string.app_desktop_install_distro_first)
    } else {
        baseDistroLabel
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Header so a user arriving on the (now always-visible) Desktop
            // tab understands this is the local-desktop install hub (#215).
            Text(
                stringResource(AppR.string.app_desktop_manager_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                stringResource(AppR.string.app_desktop_manager_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            if (installedDistros.size > 1 || availableDistros.isNotEmpty() || availableForeignDistros.isNotEmpty()) {
                Box {
                    AssistChip(
                        onClick = { distroMenuOpen = true },
                        label = { Text(activeDistroLabel) },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.DesktopWindows,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        trailingIcon = {
                            Icon(
                                Icons.Filled.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )
                    DropdownMenu(
                        expanded = distroMenuOpen,
                        onDismissRequest = { distroMenuOpen = false },
                    ) {
                        // Installed distros are NOT rendered as DropdownMenuItem:
                        // its trailingIcon slot is sized for a single decorative
                        // icon, and nesting interactive IconButtons there made the
                        // shell/delete buttons unhittable on non-first rows
                        // (GlassHaven/Haven#168 — confirmed dead on the 2nd row).
                        // A plain Row with three sibling tap targets (switch /
                        // open-shell / delete), each a full 48dp IconButton or a
                        // weighted clickable label, hit-tests reliably.
                        val orderedInstalledDistros = remember(installedDistros, pinnedItemKeys) {
                            sh.haven.core.data.preferences.ProtectedItemKey.sortPinnedFirst(
                                installedDistros,
                                pinnedItemKeys,
                            ) { sh.haven.core.data.preferences.ProtectedItemKey.distro(it.id) }
                        }
                        orderedInstalledDistros.forEach { distro ->
                            val distroKey = sh.haven.core.data.preferences.ProtectedItemKey.distro(distro.id)
                            val isPinned = distroKey in pinnedItemKeys
                            val isLocked = distroKey in lockedItemKeys
                            val unlockAuthTitle = stringResource(AppR.string.app_item_auth_unlock_title)
                            val authSubtitle = stringResource(AppR.string.app_item_auth_subtitle, distro.label)
                            val ociMeta = remember(distro.id, distro.sizeEstimateMb) {
                                viewModel.ociMetadataFor(distro.id)
                            }
                            sh.haven.core.ui.SwipeLockBox(
                                isLocked = isLocked,
                                actionContentDescription = stringResource(
                                    if (isLocked) AppR.string.app_item_unlock else AppR.string.app_item_lock,
                                ),
                                onToggleLock = {
                                    viewModel.toggleItemLocked(distroKey, unlockAuthTitle, authSubtitle)
                                },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .combinedClickable(
                                                onClick = {
                                                    onSwitchDistro(distro.id)
                                                    distroMenuOpen = false
                                                },
                                                onLongClick = {
                                                    viewModel.toggleItemPinned(distroKey)
                                                },
                                            )
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (distro.id == activeDistroId) {
                                            Icon(
                                                Icons.Filled.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Spacer(Modifier.width(8.dp))
                                        }
                                        Column {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = distro.label,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (isPinned) {
                                                    Spacer(Modifier.width(4.dp))
                                                    Icon(
                                                        Icons.Filled.PushPin,
                                                        contentDescription = stringResource(AppR.string.app_item_pinned_cd),
                                                        tint = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.size(14.dp),
                                                    )
                                                }
                                                if (isLocked) {
                                                    Spacer(Modifier.width(4.dp))
                                                    Icon(
                                                        Icons.Filled.Lock,
                                                        contentDescription = stringResource(AppR.string.app_item_locked_cd),
                                                        tint = MaterialTheme.colorScheme.tertiary,
                                                        modifier = Modifier.size(14.dp),
                                                    )
                                                }
                                            }
                                            if (ociMeta != null) {
                                                Text(
                                                    text = stringResource(
                                                        AppR.string.app_desktop_oci_subtitle,
                                                        ociMeta.imageRef,
                                                        distro.sizeEstimateMb,
                                                    ),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                    IconButton(onClick = {
                                        viewModel.toggleItemPinned(distroKey)
                                    }) {
                                        Icon(
                                            Icons.Filled.PushPin,
                                            contentDescription = stringResource(
                                                if (isPinned) AppR.string.app_item_unpin else AppR.string.app_item_pin,
                                            ),
                                            tint = if (isPinned) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    IconButton(onClick = {
                                        viewModel.toggleItemLocked(distroKey, unlockAuthTitle, authSubtitle)
                                    }) {
                                        Icon(
                                            if (isLocked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                                            contentDescription = stringResource(
                                                if (isLocked) AppR.string.app_item_unlock else AppR.string.app_item_lock,
                                            ),
                                            tint = if (isLocked) {
                                                MaterialTheme.colorScheme.tertiary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    // Open a proot shell in this distro (#168). Switches
                                    // the active distro and opens a local-shell tab.
                                    IconButton(onClick = {
                                        distroMenuOpen = false
                                        onOpenShellForDistro(distro.id)
                                    }) {
                                        Icon(
                                            Icons.Filled.Terminal,
                                            contentDescription = stringResource(AppR.string.app_desktop_open_shell_cd, distro.label),
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    IconButton(onClick = {
                                        distroMenuOpen = false
                                        pendingExportDistroId = distro.id
                                        exportRootfsLauncher.launch("${distro.id}-rootfs.tar.gz")
                                    }) {
                                        Icon(
                                            Icons.Filled.Upload,
                                            contentDescription = stringResource(AppR.string.app_desktop_export_rootfs),
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    if (!isLocked) {
                                        IconButton(onClick = {
                                            distroMenuOpen = false
                                            viewModel.setDistroPendingDelete(distro)
                                        }) {
                                            Icon(
                                                Icons.Filled.Delete,
                                                contentDescription = stringResource(AppR.string.app_desktop_delete_distro_cd, distro.label),
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if ((availableDistros.isNotEmpty() || availableForeignDistros.isNotEmpty()) && installedDistros.isNotEmpty()) {
                            HorizontalDivider()
                        }
                        availableDistros.forEach { distro ->
                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(AppR.string.app_desktop_add_distro, distro.label, distro.sizeEstimateMb))
                                },
                                onClick = {
                                    viewModel.requestAddDistro(distro)
                                    distroMenuOpen = false
                                },
                            )
                        }
                        // Foreign-arch catalog entries — run under qemu-user
                        // emulation (#325); only offered when this build
                        // bundles the matching loader.
                        availableForeignDistros.forEach { (distro, arch) ->
                            DropdownMenuItem(
                                text = {
                                    Text(stringResource(AppR.string.app_desktop_add_foreign_distro, distro.label, arch.slug, distro.sizeEstimateMb))
                                },
                                onClick = {
                                    viewModel.requestAddForeignDistro(distro, arch)
                                    distroMenuOpen = false
                                },
                            )
                        }
                        // Pull an OCI / Docker image directly (#863) or import a custom rootfs (#284).
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(AppR.string.app_desktop_pull_oci_image)) },
                            leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = {
                                distroMenuOpen = false
                                viewModel.openPullOciImage()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(AppR.string.app_desktop_import_rootfs)) },
                            leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = {
                                distroMenuOpen = false
                                viewModel.openImportRootfs()
                            },
                        )
                        if (installedDistros.any { it.id == activeDistroId }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(AppR.string.app_desktop_export_rootfs)) },
                                leadingIcon = { Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = {
                                    distroMenuOpen = false
                                    pendingExportDistroId = activeDistroId
                                    exportRootfsLauncher.launch("$activeDistroId-rootfs.tar.gz")
                                },
                            )
                        }
                        // #287: open a USB mass-storage drive in a VM so its
                        // ext4/GPT/block files are reachable (proot can't). Up
                        // to MAX_CONCURRENT_DRIVES at once — each is its own row
                        // below the picker, with its own Eject.
                        if (!usbDriveAtCapacity) {
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(AppR.string.app_desktop_open_usb_drive)) },
                                leadingIcon = { Icon(Icons.Filled.Usb, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = {
                                    distroMenuOpen = false
                                    onOpenUsbDrive()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(AppR.string.app_desktop_open_usb_drive_writable)) },
                                leadingIcon = { Icon(Icons.Filled.Usb, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = {
                                    distroMenuOpen = false
                                    viewModel.setShowUsbWritableConfirm(true)
                                },
                            )
                            // The fast route: the raw card goes straight to the
                            // UML recovery guest over NBD (ddrescue work) —
                            // seconds, not the VM's minutes. Read-only only in
                            // the UI; MCP's route:"guest" takes writable.
                            DropdownMenuItem(
                                text = { Text(stringResource(AppR.string.app_desktop_open_usb_live)) },
                                leadingIcon = { Icon(Icons.Filled.Usb, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = {
                                    distroMenuOpen = false
                                    onOpenUsbLive()
                                },
                            )
                        }
                        // The helper Linux is provisioned once + kept; offer to
                        // delete it (reclaims ~280 MB, re-provisions next open).
                        if (applianceProvisioned && usbDriveActiveCount == 0) {
                            DropdownMenuItem(
                                text = { Text(stringResource(AppR.string.app_desktop_delete_usb_appliance)) },
                                leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = {
                                    distroMenuOpen = false
                                    onDeleteUsbAppliance()
                                },
                            )
                        }
                    }
                }
                // #287: one row per open (or opening/errored) USB-drive VM —
                // live progress while it boots (slow, so make it clear what's
                // happening rather than just spinning), mounts once ready, an
                // Unlock action per locked (LUKS) partition, and Eject.
                usbDriveSessions.entries.sortedBy { it.key }.forEach { (busid, s) ->
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                s.productName ?: s.deviceName ?: busid,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            when (s.phase) {
                                sh.haven.app.usb.UsbDriveVmManager.Phase.OPENING -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        stringResource(AppR.string.app_desktop_usb_drive_progress, s.stage),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                sh.haven.app.usb.UsbDriveVmManager.Phase.READY -> Text(
                                    s.mounts.joinToString(", ").ifBlank { "—" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                sh.haven.app.usb.UsbDriveVmManager.Phase.ERROR -> Text(
                                    s.error ?: "Failed",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                sh.haven.app.usb.UsbDriveVmManager.Phase.IDLE -> {}
                            }
                        }
                        TextButton(onClick = { onCloseUsbDrive(busid) }) {
                            Text(stringResource(AppR.string.app_desktop_eject_usb_drive))
                        }
                    }
                    // A LUKS-encrypted partition mounts locked — offer to unlock
                    // each one against the still-running VM (no reboot).
                    s.locked.forEach { name ->
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(AppR.string.app_desktop_usb_drive_locked, name),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { unlockingPartition = busid to name }) {
                                Text(stringResource(AppR.string.app_desktop_usb_drive_unlock))
                            }
                        }
                    }
                }
                // Live (fast route) sessions: the raw card exported over NBD to
                // the recovery guest. The rescue console is the transient
                // "USB: … (live)" connection's terminal tab.
                usbLiveSessions.entries.sortedBy { it.key }.forEach { (busid, s) ->
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                (s.productName ?: s.deviceName ?: busid) + " (live)",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            when (s.phase) {
                                sh.haven.app.usb.UmlRecoveryManager.Phase.OPENING -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        stringResource(AppR.string.app_desktop_usb_drive_progress, s.stage),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                sh.haven.app.usb.UmlRecoveryManager.Phase.READY -> Text(
                                    stringResource(
                                        if (s.readOnly) AppR.string.app_desktop_usb_live_readonly_note
                                        else AppR.string.app_desktop_usb_live_writable_note,
                                        s.capacity,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                sh.haven.app.usb.UmlRecoveryManager.Phase.ERROR -> Text(
                                    s.error ?: "Failed",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                sh.haven.app.usb.UmlRecoveryManager.Phase.IDLE -> {}
                            }
                        }
                        TextButton(onClick = { onCloseUsbLive(busid) }) {
                            Text(stringResource(AppR.string.app_desktop_usb_live_close))
                        }
                    }
                }
                when (val s = rootfsSetupState) {
                    is ProotManager.SetupState.Downloading -> {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(AppR.string.app_desktop_rootfs_downloading, s.progress),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { (s.progress / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    ProotManager.SetupState.Extracting -> {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(AppR.string.app_desktop_rootfs_extracting),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    is ProotManager.SetupState.Initializing -> {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(AppR.string.app_desktop_rootfs_initializing, s.step),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f),
                            )
                            s.progress?.let { pct ->
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${(pct * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        val progress = s.progress
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    is ProotManager.SetupState.Error -> {
                        Spacer(Modifier.height(4.dp))
                        val phaseLabel = when (s.phase) {
                            ProotManager.Phase.RootfsDownload -> stringResource(AppR.string.app_desktop_phase_download)
                            ProotManager.Phase.RootfsExtract -> stringResource(AppR.string.app_desktop_phase_extract)
                            ProotManager.Phase.BootstrapHook -> stringResource(AppR.string.app_desktop_phase_bootstrap_hook)
                            ProotManager.Phase.Baseline -> stringResource(AppR.string.app_desktop_phase_baseline)
                        }
                        AssistChip(
                            onClick = {},
                            label = { Text(stringResource(AppR.string.app_desktop_setup_failed_phase, phaseLabel), style = MaterialTheme.typography.labelSmall) },
                            colors = AssistChipDefaults.assistChipColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                labelColor = MaterialTheme.colorScheme.onErrorContainer,
                            ),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            s.message,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (s.logTail.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                s.logTail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 8,
                                fontFamily = FontFamily.Monospace,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                stringResource(AppR.string.app_desktop_proot_log_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        // Retry — re-runs the failing layer. For
                        // Download/Extract the underlying retry wipes
                        // the rootfs and starts over (partial state is
                        // the risk); for Hook/Baseline it re-runs
                        // hooks + baseline against the existing
                        // rootfs. Label reflects which path Retry
                        // will take.
                        val retryLabel = when (s.phase) {
                            ProotManager.Phase.RootfsExtract -> stringResource(AppR.string.app_desktop_retry_wipe)
                            ProotManager.Phase.RootfsDownload,
                            ProotManager.Phase.BootstrapHook,
                            ProotManager.Phase.Baseline -> stringResource(AppR.string.app_desktop_retry_step)
                        }
                        TextButton(onClick = onRetryRootfs) { Text(retryLabel) }
                    }
                    else -> { /* Ready / NotInstalled — silent */ }
                }
                Spacer(Modifier.height(8.dp))
            }

            HorizontalDivider()
            Spacer(Modifier.height(8.dp))

            // Compositor — the local desktop environments (X11 Xfce4/Openbox, nested
            // Wayland/Sway, the native compositor) that run inside the active distro.
            Text(
                stringResource(AppR.string.app_desktop_compositor_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))

            // In-progress desktop-install indicator. The DesktopSetupDialog
            // normally shows this, but its "which DE" state is screen-local
            // `remember` and is lost when the user navigates away (e.g. to
            // the Terminal tab) and back while the install keeps running in
            // the ViewModel scope — leaving the rows dimmed with no
            // explanation, which reads as a silent failure. desktopSetupState
            // lives in ProotManager so it survives navigation; drive a
            // banner off it so the Manage screen always shows an install
            // that's still going.
            val deInstalling = desktopSetupState as? ProotManager.DesktopSetupState.Installing
            if (deInstalling != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            deInstalling.step.ifBlank {
                                stringResource(R.string.connections_desktop_installing)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        deInstalling.progress?.let { pct ->
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "${(pct * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    val progress = deInstalling.progress
                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            val activeDistro = DistroCatalog.lookup(activeDistroId)
            val compatibleDes = ProotManager.DesktopEnvironment.entries
                .filter { !it.hidden }
                .filter { de ->
                    activeDistro == null ||
                        de.spec.packagesPerFamily.containsKey(activeDistro.family)
                }
            compatibleDes.forEach { de ->
                val isInstalled = de in installedDesktops
                val instance = desktopStates[de]
                val isCustom = de == ProotManager.DesktopEnvironment.CUSTOM_X11
                DesktopRow(
                    de = de,
                    isInstalled = isInstalled,
                    instance = instance,
                    // #502: only the desktop the install belongs to. This was
                    // "is anything installing", so starting one replaced every
                    // other row's controls with a spinner and they all read as
                    // having been started.
                    isSetupBusy = isInstallingThisDesktop(desktopSetupState, de),
                    isAnySetupBusy = desktopSetupState is ProotManager.DesktopSetupState.Installing,
                    activeFamily = activeDistro?.family,
                    isRootfsReady = isRootfsReady,
                    storedVncPort = storedVncPortFor(de),
                    customCommand = if (isCustom) customDesktopCommand else null,
                    onEditCommand = if (isCustom) {
                        { viewModel.openCustomCmdDialog(customDesktopCommand, startAfterSave = false) }
                    } else null,
                    onInstall = { onInstall(de) },
                    onStart = {
                        // #361: a blank custom command can't launch anything —
                        // route Start into the command dialog instead.
                        if (isCustom && customDesktopCommand.isBlank()) {
                            viewModel.openCustomCmdDialog(customDesktopCommand, startAfterSave = true)
                        } else onStart(de)
                    },
                    onStop = { onStop(de) },
                    onOpenTerminal = { onOpenTerminalInDesktop(de) },
                    onUninstall = { onUninstall(de) },
                )
            }

            // Local-Linux options collapsed into one expandable section so they
            // don't push the distro picker + desktop list off the bottom of the
            // screen: the package-mirror region (#263) and the proot launch
            // toggles + custom mounts (#300 / #301). Collapsed by default.
            if (installedDistros.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                ExpandableSection(title = stringResource(AppR.string.app_desktop_options_section)) {
                    if (viewModel.chrootNgAvailable) {
                        val guestEngine by viewModel.guestEngine.collectAsState()
                        GuestEngineRow(
                            engine = guestEngine,
                            onSelectEngine = { viewModel.setGuestEngine(it) },
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (installedDistros.any { MirrorCatalog.hasMirrors(it.id) }) {
                        MirrorRegionRow(region = mirrorRegion, onSelect = onSetMirrorRegion)
                        Spacer(Modifier.height(8.dp))
                    }
                    GuestDnsRow(
                        mode = dnsMode,
                        servers = dnsServers,
                        onSelectMode = onSetDnsMode,
                        onServersChange = onSetDnsServers,
                    )
                    Spacer(Modifier.height(8.dp))
                    val routingRev by viewModel.routingRev.collectAsState()
                    val savedTunnels by viewModel.savedTunnels.collectAsState()
                    val activeRoutingConfig = remember(activeDistroId, routingRev) {
                        viewModel.routingConfig(activeDistroId)
                    }
                    val activeDistroLabel = remember(activeDistroId, installedDistros) {
                        installedDistros.firstOrNull { it.id == activeDistroId }?.label
                            ?: DistroCatalog.lookup(activeDistroId)?.label
                            ?: activeDistroId
                    }
                    GuestRoutingRow(
                        distroLabel = activeDistroLabel,
                        config = activeRoutingConfig,
                        savedTunnels = savedTunnels,
                        onConfigChange = { updated -> viewModel.setRoutingConfig(activeDistroId, updated) },
                        onReset = { viewModel.clearRoutingConfig(activeDistroId) },
                    )
                    Spacer(Modifier.height(8.dp))
                    val guestUserRev by viewModel.guestUserRev.collectAsState()
                    val activeGuestUsername = remember(activeDistroId, guestUserRev, guestUsername) {
                        viewModel.guestUsernameFor(activeDistroId)
                    }
                    val hasGuestUserOverride = remember(activeDistroId, guestUserRev) {
                        viewModel.hasGuestUsernameOverride(activeDistroId)
                    }
                    GuestUserRow(
                        distroId = activeDistroId,
                        distroLabel = activeDistroLabel,
                        username = activeGuestUsername,
                        fallbackUsername = if (hasGuestUserOverride) guestUsername else "",
                        hasOverride = hasGuestUserOverride || activeGuestUsername.isNotEmpty(),
                        onUsernameChange = { updated ->
                            viewModel.setGuestUsernameFor(activeDistroId, updated)
                        },
                        onReset = {
                            if (hasGuestUserOverride) {
                                viewModel.clearGuestUsernameFor(activeDistroId)
                            } else {
                                onSetGuestUsername("")
                            }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    BindingToggleRow(
                        title = stringResource(AppR.string.app_desktop_remap_ports_title),
                        description = stringResource(AppR.string.app_desktop_remap_ports_description),
                        checked = remapLowPorts,
                        onCheckedChange = onSetRemapLowPorts,
                    )
                    Spacer(Modifier.height(8.dp))
                    BindingToggleRow(
                        title = stringResource(AppR.string.app_desktop_share_storage_title),
                        description = stringResource(AppR.string.app_desktop_share_storage_description),
                        checked = shareStorageWithGuest,
                        onCheckedChange = onSetShareStorageWithGuest,
                    )
                    Spacer(Modifier.height(8.dp))
                    BindingToggleRow(
                        title = stringResource(AppR.string.app_desktop_bind_android_system_title),
                        description = stringResource(AppR.string.app_desktop_bind_android_system_description),
                        checked = bindAndroidSystem,
                        onCheckedChange = onSetBindAndroidSystem,
                    )
                    Spacer(Modifier.height(8.dp))
                    // Custom bind mounts for the active distro (#301). Count reads
                    // through customBindsRev so it updates after the dialog saves.
                    val customBindCount = remember(activeDistroId, customBindsRev) {
                        customBindsFor(activeDistroId).size
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.openCustomBinds(customBindsFor(activeDistroId)) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                stringResource(AppR.string.app_desktop_custom_binds_title, customBindCount),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                stringResource(AppR.string.app_desktop_custom_binds_description),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(Icons.Filled.ChevronRight, contentDescription = null)
                    }
                }
            }
        }
    }

    customCmdDialogStartAfter?.let { startAfter ->
        val draft by viewModel.customCmdDraft.collectAsState()
        CustomDesktopCommandDialog(
            command = draft,
            onCommandChange = { viewModel.setCustomCmdDraft(it) },
            startAfterSave = startAfter,
            onDismiss = { viewModel.dismissCustomCmdDialog() },
            onSave = { cmd ->
                onSetCustomDesktopCommand(cmd, startAfter)
                viewModel.dismissCustomCmdDialog()
            },
        )
    }
    if (showImportDialog) {
        val draft by viewModel.importRootfsDraft.collectAsState()
        ImportRootfsDialog(
            draft = draft,
            onDraftChange = { viewModel.setImportRootfsDraft(it) },
            onPickLocalFile = { importRootfsFileLauncher.launch(arrayOf("*/*")) },
            onDismiss = { viewModel.dismissImportRootfs() },
            onImport = { id, label, family, source ->
                onImportRootfs(id, label, family, source)
                viewModel.dismissImportRootfs()
            },
        )
    }
    if (showPullOciDialog) {
        val ociDraft by viewModel.pullOciImageDraft.collectAsState()
        PullOciImageDialog(
            draft = ociDraft,
            onReferenceChange = { viewModel.updatePullOciReference(it) },
            onDraftChange = { viewModel.setPullOciImageDraft(it) },
            onDismiss = { viewModel.dismissPullOciImage() },
            onConfirm = { viewModel.confirmPullOciImage() },
        )
    }
    if (showCustomBindsDialog) {
        val rows by viewModel.customBindsDraft.collectAsState()
        CustomBindsDialog(
            distroLabel = activeDistroLabel,
            rows = rows,
            onRowsChange = { viewModel.setCustomBindsDraft(it) },
            onDismiss = { viewModel.dismissCustomBinds() },
            onSave = { binds ->
                onSetCustomBinds(activeDistroId, binds)
                viewModel.dismissCustomBinds()
            },
        )
    }
    if (showWritableConfirm) {
        AlertDialog(
            onDismissRequest = { viewModel.setShowUsbWritableConfirm(false) },
            title = { Text(stringResource(AppR.string.app_desktop_open_usb_drive_writable_confirm_title)) },
            text = { Text(stringResource(AppR.string.app_desktop_open_usb_drive_writable_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setShowUsbWritableConfirm(false)
                    onOpenUsbDriveWritable()
                }) { Text(stringResource(AppR.string.app_desktop_open_usb_drive_writable)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.setShowUsbWritableConfirm(false) }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
    distroPendingDelete?.let { distro ->
        val deleteAuthTitle = stringResource(AppR.string.app_item_auth_delete_title)
        val authSubtitle = stringResource(AppR.string.app_item_auth_subtitle, distro.label)
        AlertDialog(
            onDismissRequest = { viewModel.setDistroPendingDelete(null) },
            icon = { Icon(Icons.Filled.Delete, contentDescription = null) },
            title = { Text(stringResource(AppR.string.app_desktop_delete_distro_confirm_title, distro.label)) },
            text = { Text(stringResource(AppR.string.app_desktop_delete_distro_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteDistro(distro, deleteAuthTitle, authSubtitle)
                    viewModel.setDistroPendingDelete(null)
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.setDistroPendingDelete(null) }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
    distroPendingAdd?.let { pending ->
        val (distro, foreignArch) = when (pending) {
            is DesktopViewModel.PendingAdd.Native -> pending.distro to null
            is DesktopViewModel.PendingAdd.Foreign -> pending.distro to pending.arch
        }
        AlertDialog(
            onDismissRequest = { viewModel.dismissDistroPendingAdd() },
            icon = { Icon(Icons.Filled.Download, contentDescription = null) },
            title = { Text(stringResource(AppR.string.app_desktop_add_distro_confirm_title, distro.label)) },
            text = {
                Text(
                    if (foreignArch != null) {
                        stringResource(AppR.string.app_desktop_add_foreign_distro_confirm_body, foreignArch.slug, distro.sizeEstimateMb)
                    } else {
                        stringResource(AppR.string.app_desktop_add_distro_confirm_body, distro.sizeEstimateMb)
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    when (pending) {
                        is DesktopViewModel.PendingAdd.Native -> onAddDistro(pending.distro)
                        is DesktopViewModel.PendingAdd.Foreign -> onAddForeignDistro(pending.distro, pending.arch)
                    }
                    viewModel.dismissDistroPendingAdd()
                }) { Text(stringResource(R.string.common_download)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissDistroPendingAdd() }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
    unlockingPartition?.let { (busid, name) ->
        UsbLuksUnlockDialog(
            partitionName = name,
            onDismiss = { unlockingPartition = null },
            onUnlock = { passphrase ->
                onUnlockUsbDrivePartition(busid, "/dev/$name", passphrase)
                unlockingPartition = null
            },
        )
    }
}

/**
 * Set the session command for the Custom (X11) desktop (#361). Saved to
 * preferences; applied on the next start (the launch path reads it live).
 * [startAfterSave] relabels the confirm button when the dialog was reached
 * via Start on a blank command — saving then also launches the desktop.
 */
@Composable
private fun CustomDesktopCommandDialog(
    command: String,
    onCommandChange: (String) -> Unit,
    startAfterSave: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    // Stateless: the draft lives in DesktopViewModel, because rememberSaveable
    // here did not survive a rotation (measured — this composable is gone by the
    // time state is saved).
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_desktop_custom_cmd_title)) },
        text = {
            Column {
                Text(
                    stringResource(AppR.string.app_desktop_custom_cmd_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = command,
                    onValueChange = onCommandChange,
                    label = { Text(stringResource(AppR.string.app_desktop_custom_cmd_label)) },
                    textStyle = LocalTextStyle.current.copy(
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(command.trim()) }, enabled = command.isNotBlank()) {
                Text(
                    stringResource(
                        if (startAfterSave) AppR.string.app_desktop_custom_cmd_save_start
                        else R.string.common_save,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@Composable
private fun UsbLuksUnlockDialog(
    partitionName: String,
    onDismiss: () -> Unit,
    onUnlock: (passphrase: String) -> Unit,
) {
    var passphrase by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_desktop_usb_drive_unlock_title, partitionName)) },
        text = {
            sh.haven.core.ui.PasswordField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = stringResource(AppR.string.app_desktop_usb_drive_unlock_passphrase),
                imeAction = ImeAction.Go,
                onImeAction = { if (passphrase.isNotEmpty()) onUnlock(passphrase) },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onUnlock(passphrase) }, enabled = passphrase.isNotEmpty()) {
                Text(stringResource(AppR.string.app_desktop_usb_drive_unlock))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@Composable
private fun ImportRootfsDialog(
    draft: DesktopViewModel.ImportRootfsDraft,
    onDraftChange: (DesktopViewModel.ImportRootfsDraft) -> Unit,
    onPickLocalFile: () -> Unit = {},
    onDismiss: () -> Unit,
    onImport: (String, String, sh.haven.core.local.proot.PackageFamily, String) -> Unit,
) {
    // Stateless: the draft lives in DesktopViewModel so a rotation cannot wipe
    // a half-typed import. familyMenuOpen stays local — it is transient UI, and
    // a menu that closes on rotation is the expected behaviour anyway.
    val id = draft.id
    val label = draft.label
    val source = draft.source
    val family = draft.family
    var familyMenuOpen by remember { mutableStateOf(false) }
    val valid = id.isNotBlank() && source.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_desktop_import_dialog_title)) },
        text = {
            Column {
                Text(
                    stringResource(AppR.string.app_desktop_import_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = id,
                    onValueChange = { onDraftChange(draft.copy(id = it.trim())) },
                    singleLine = true,
                    label = { Text(stringResource(AppR.string.app_desktop_import_id_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = label,
                    onValueChange = { onDraftChange(draft.copy(label = it)) },
                    singleLine = true,
                    label = { Text(stringResource(AppR.string.app_desktop_import_label_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = source,
                    onValueChange = { onDraftChange(draft.copy(source = it.trim())) },
                    singleLine = true,
                    label = { Text(stringResource(AppR.string.app_desktop_import_source_hint)) },
                    trailingIcon = {
                        IconButton(onClick = onPickLocalFile) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Box {
                    AssistChip(
                        onClick = { familyMenuOpen = true },
                        label = { Text("${stringResource(AppR.string.app_desktop_import_family)}: ${family.name}") },
                        trailingIcon = { Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    )
                    DropdownMenu(expanded = familyMenuOpen, onDismissRequest = { familyMenuOpen = false }) {
                        sh.haven.core.local.proot.PackageFamily.entries.forEach { f ->
                            DropdownMenuItem(
                                text = { Text(f.name) },
                                onClick = { onDraftChange(draft.copy(family = f)); familyMenuOpen = false },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onImport(id, label, family, source) }, enabled = valid) {
                Text(stringResource(AppR.string.app_desktop_import_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(AppR.string.app_desktop_cancel)) }
        },
    )
}

private val OCI_PRESET_REFS = listOf(
    "ubuntu:24.04",
    "debian:trixie-slim",
    "alpine:3.21",
    "archlinux:latest",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PullOciImageDialog(
    draft: DesktopViewModel.PullOciImageDraft,
    onReferenceChange: (String) -> Unit,
    onDraftChange: (DesktopViewModel.PullOciImageDraft) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    var archMenuOpen by remember { mutableStateOf(false) }
    var familyMenuOpen by remember { mutableStateOf(false) }
    val autoText = stringResource(AppR.string.app_desktop_oci_auto)
    val canPull = draft.imageReference.isNotBlank() && draft.error == null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_desktop_oci_dialog_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(AppR.string.app_desktop_oci_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OCI_PRESET_REFS.forEach { preset ->
                        AssistChip(
                            onClick = { onReferenceChange(preset) },
                            label = { Text(preset, style = MaterialTheme.typography.labelSmall) },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = draft.imageReference,
                    onValueChange = onReferenceChange,
                    singleLine = true,
                    isError = draft.error != null,
                    supportingText = draft.error?.let { err -> { Text(err) } },
                    label = { Text(stringResource(AppR.string.app_desktop_oci_ref_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = draft.id,
                    onValueChange = { next ->
                        val trimmed = next.trim()
                        onDraftChange(
                            draft.copy(
                                id = trimmed,
                                idManuallyEdited = trimmed.isNotEmpty(),
                            ),
                        )
                    },
                    singleLine = true,
                    label = { Text(stringResource(AppR.string.app_desktop_import_id_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = draft.label,
                    onValueChange = { next ->
                        onDraftChange(
                            draft.copy(
                                label = next,
                                labelManuallyEdited = next.isNotBlank(),
                            ),
                        )
                    },
                    singleLine = true,
                    label = { Text(stringResource(AppR.string.app_desktop_import_label_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box {
                        val archName = draft.archOverride?.slug ?: autoText
                        AssistChip(
                            onClick = { archMenuOpen = true },
                            label = { Text("${stringResource(AppR.string.app_desktop_oci_arch)}: $archName") },
                            trailingIcon = { Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        )
                        DropdownMenu(expanded = archMenuOpen, onDismissRequest = { archMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(autoText) },
                                onClick = {
                                    onDraftChange(draft.copy(archOverride = null))
                                    archMenuOpen = false
                                },
                            )
                            sh.haven.core.local.proot.Arch.entries.forEach { a ->
                                DropdownMenuItem(
                                    text = { Text(a.slug) },
                                    onClick = {
                                        onDraftChange(draft.copy(archOverride = a))
                                        archMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    Box {
                        val familyName = draft.familyOverride?.name ?: autoText
                        AssistChip(
                            onClick = { familyMenuOpen = true },
                            label = { Text("${stringResource(AppR.string.app_desktop_import_family)}: $familyName") },
                            trailingIcon = { Icon(Icons.Filled.ExpandMore, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        )
                        DropdownMenu(expanded = familyMenuOpen, onDismissRequest = { familyMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(autoText) },
                                onClick = {
                                    onDraftChange(draft.copy(familyOverride = null))
                                    familyMenuOpen = false
                                },
                            )
                            sh.haven.core.local.proot.PackageFamily.entries.forEach { f ->
                                DropdownMenuItem(
                                    text = { Text(f.name) },
                                    onClick = {
                                        onDraftChange(draft.copy(familyOverride = f))
                                        familyMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = canPull) {
                Text(stringResource(AppR.string.app_desktop_oci_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(AppR.string.app_desktop_cancel)) }
        },
    )
}

@Composable
private fun CustomBindsDialog(
    distroLabel: String,
    rows: List<Pair<String, String>>,
    onRowsChange: (List<Pair<String, String>>) -> Unit,
    onDismiss: () -> Unit,
    onSave: (List<sh.haven.core.local.proot.CustomBind>) -> Unit,
) {
    // (host, guest) pairs held by DesktopViewModel, replaced wholesale on each
    // edit rather than mutated in place — a rotation used to discard the whole
    // in-place list along with the dialog.
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(AppR.string.app_desktop_custom_binds_dialog_title, distroLabel)) },
        text = {
            Column {
                if (rows.isEmpty()) {
                    Text(
                        stringResource(AppR.string.app_desktop_custom_binds_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // #760: a bind whose Android host path is gone is skipped at
                // launch (proot would only warn every time and no-op) — say so
                // here so a mount that quietly stopped working is discoverable.
                val staleCount = rows.count { (host, _) ->
                    host.isNotBlank() && !sh.haven.core.local.proot.bindHostPresent(host)
                }
                if (staleCount > 0) {
                    Text(
                        stringResource(AppR.string.app_desktop_custom_binds_stale, staleCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                rows.forEachIndexed { i, (host, guest) ->
                    val hostStale = host.isNotBlank() && !sh.haven.core.local.proot.bindHostPresent(host)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            OutlinedTextField(
                                value = host,
                                onValueChange = { v ->
                                    onRowsChange(rows.toMutableList().also { it[i] = v.trim() to it[i].second })
                                },
                                singleLine = true,
                                isError = hostStale,
                                label = { Text(stringResource(AppR.string.app_desktop_custom_binds_host_hint)) },
                                supportingText = if (hostStale) {
                                    { Text(stringResource(AppR.string.app_desktop_custom_binds_stale_row)) }
                                } else {
                                    null
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(4.dp))
                            OutlinedTextField(
                                value = guest,
                                onValueChange = { v ->
                                    onRowsChange(rows.toMutableList().also { it[i] = it[i].first to v.trim() })
                                },
                                singleLine = true,
                                label = { Text(stringResource(AppR.string.app_desktop_custom_binds_guest_hint)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        IconButton(onClick = { onRowsChange(rows.filterIndexed { idx, _ -> idx != i }) }) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = stringResource(AppR.string.app_desktop_custom_binds_remove_cd),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                TextButton(onClick = { onRowsChange(rows + ("" to "")) }) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(AppR.string.app_desktop_custom_binds_add))
                }
                Text(
                    stringResource(AppR.string.app_desktop_custom_binds_takes_effect),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val binds = rows
                    .map { sh.haven.core.local.proot.CustomBind(it.first.trim(), it.second.trim()) }
                    .filter { it.host.isNotEmpty() }
                onSave(binds)
            }) { Text(stringResource(AppR.string.app_desktop_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(AppR.string.app_desktop_cancel)) }
        },
    )
}

/**
 * Whether the desktop-setup work currently running belongs to [de].
 *
 * #502: the Manage screen used to ask only "is anything installing", and every
 * row read the same answer — start one desktop and all of them swapped their
 * controls for a spinner, which looks exactly like all of them having been
 * started. Add-on installs belong to no desktop and answer false for every row.
 */
internal fun isInstallingThisDesktop(
    state: ProotManager.DesktopSetupState?,
    de: ProotManager.DesktopEnvironment,
): Boolean = (state as? ProotManager.DesktopSetupState.Installing)?.de == de

@Composable
private fun DesktopRow(
    de: ProotManager.DesktopEnvironment,
    isInstalled: Boolean,
    instance: DesktopManager.DesktopInstance?,
    /** An install is running *for this desktop* — show its progress here. */
    isSetupBusy: Boolean = false,
    /**
     * An install is running for some desktop, this one or another. Installs
     * share one package database, so a second one started alongside would
     * collide on its lock — every Install button stays disabled while any is
     * running, even though only the row being installed shows a spinner (#502).
     */
    isAnySetupBusy: Boolean = false,
    activeFamily: PackageFamily? = null,
    isRootfsReady: Boolean = true,
    storedVncPort: Int? = null,
    // #361: non-null only for the Custom (X11) DE — the user's session command
    // ("" = unset) and the affordance to edit it.
    customCommand: String? = null,
    onEditCommand: (() -> Unit)? = null,
    onInstall: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenTerminal: () -> Unit,
    onUninstall: () -> Unit,
) {
    val compatibility = activeFamily?.let { de.spec.compatibilityOn(it) }
        ?: Compatibility.Stable
    var showUninstallConfirm by remember { mutableStateOf(false) }

    if (showUninstallConfirm) {
        AlertDialog(
            onDismissRequest = { showUninstallConfirm = false },
            title = { Text(stringResource(R.string.connections_desktop_uninstall_title)) },
            text = { Text(stringResource(R.string.connections_desktop_uninstall_message, de.label)) },
            confirmButton = {
                TextButton(onClick = { showUninstallConfirm = false; onUninstall() }) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUninstallConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Icon(
            Icons.Filled.Circle,
            contentDescription = null,
            tint = when (instance?.state) {
                DesktopManager.DesktopState.RUNNING -> Color(0xFF4CAF50)
                DesktopManager.DesktopState.STARTING -> Color(0xFFFFC107)
                DesktopManager.DesktopState.ERROR -> Color(0xFFF44336)
                else -> MaterialTheme.colorScheme.outline
            },
            modifier = Modifier.size(10.dp),
        )
        Spacer(Modifier.width(8.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(de.label, style = MaterialTheme.typography.bodyMedium)
                if (compatibility == Compatibility.Experimental) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(AppR.string.app_desktop_experimental),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
            when {
                instance?.state == DesktopManager.DesktopState.RUNNING && !de.isNative ->
                    Text(
                        stringResource(AppR.string.app_desktop_vnc_running, instance.displayNumber, instance.vncPort),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                instance?.state == DesktopManager.DesktopState.RUNNING && de.isNative ->
                    Text(
                        stringResource(R.string.connections_desktop_native_running),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                instance?.state == DesktopManager.DesktopState.ERROR ->
                    Text(
                        instance.errorMessage ?: stringResource(AppR.string.app_desktop_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                !isInstalled ->
                    Text(
                        de.sizeEstimate +
                            if (!isRootfsReady) stringResource(AppR.string.app_desktop_install_distro_first) else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                // #361: surface the custom session command (or its absence) on
                // the idle row — the launch refuses to start on a blank one.
                isInstalled && customCommand != null &&
                    instance?.state != DesktopManager.DesktopState.RUNNING &&
                    instance?.state != DesktopManager.DesktopState.STARTING ->
                    Text(
                        customCommand.ifBlank { stringResource(AppR.string.app_desktop_custom_cmd_unset) },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (customCommand.isBlank()) null else androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = if (customCommand.isBlank()) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                isInstalled && instance?.state != DesktopManager.DesktopState.RUNNING &&
                    instance?.state != DesktopManager.DesktopState.STARTING && storedVncPort != null && !de.isNative ->
                    Text(
                        stringResource(AppR.string.app_desktop_vnc_port_stored, storedVncPort),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
            }
        }

        if (!isInstalled) {
            // Disabled until rootfs reaches Ready — the install path
            // calls into ProotManager.setupDesktop which silently
            // installs the rootfs if missing; we'd rather make the
            // dependency obvious. The subtitle above carries the
            // "install distro first" hint.
            TextButton(onClick = onInstall, enabled = !isAnySetupBusy && isRootfsReady) {
                Text(stringResource(R.string.common_install))
            }
        } else if (isSetupBusy) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            when (instance?.state) {
                DesktopManager.DesktopState.RUNNING -> {
                    IconButton(onClick = onOpenTerminal) {
                        Icon(
                            Icons.Filled.Terminal,
                            contentDescription = stringResource(AppR.string.app_desktop_open_terminal_cd, de.label),
                        )
                    }
                    IconButton(onClick = onStop) {
                        Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.connections_desktop_stop))
                    }
                }
                DesktopManager.DesktopState.STARTING ->
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                else -> {
                    if (onEditCommand != null) {
                        IconButton(onClick = onEditCommand) {
                            Icon(
                                Icons.Filled.Edit,
                                contentDescription = stringResource(AppR.string.app_desktop_custom_cmd_edit),
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconButton(onClick = onStart) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.connections_desktop_start))
                    }
                    IconButton(onClick = { showUninstallConfirm = true }) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.common_delete),
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DesktopSetupDialog(
    desktopState: ProotManager.DesktopSetupState,
    selectedDe: ProotManager.DesktopEnvironment,
    activeFamily: PackageFamily? = null,
    draft: DesktopViewModel.DesktopSetupDraft,
    onDraftChange: (DesktopViewModel.DesktopSetupDraft) -> Unit,
    onStart: (
        password: String,
        de: ProotManager.DesktopEnvironment,
        addons: Set<ProotManager.DesktopAddon>,
        vncPort: Int?,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val compatibility = activeFamily?.let { selectedDe.spec.compatibilityOn(it) }
        ?: Compatibility.Stable
    val compatibilityNote = activeFamily?.let { selectedDe.spec.compatibilityNoteOn(it) }
    // Stateless: the draft lives in DesktopViewModel. The port used to seed from
    // rememberSaveable(selectedDe, suggestedVncPort), which only ever
    // re-initialised on open — selectedDe is a parameter and cannot change while
    // the dialog is up — so openDesktopSetup() seeding it is the same behaviour.
    val password = draft.password
    val shellCmd = draft.shellCmd
    val portText = draft.portText
    val selectedAddons = draft.addons
    val portInt = portText.toIntOrNull()
    val portValid = portInt != null && portInt in 5901..5999
    val isInstalling = desktopState is ProotManager.DesktopSetupState.Installing

    AlertDialog(
        onDismissRequest = { if (!isInstalling) onDismiss() },
        title = { Text(stringResource(R.string.connections_desktop_setup_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (desktopState) {
                    is ProotManager.DesktopSetupState.Idle -> {
                        Text(
                            stringResource(AppR.string.app_desktop_de_with_size, selectedDe.label, selectedDe.sizeEstimate),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (compatibility == Compatibility.Experimental && compatibilityNote != null) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(8.dp)) {
                                    Text(
                                        stringResource(AppR.string.app_desktop_experimental_on, activeFamily.name),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        compatibilityNote,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    )
                                }
                            }
                        }
                        Text(
                            when {
                                selectedDe.isWayland -> stringResource(R.string.connections_desktop_wayland_description)
                                selectedDe == ProotManager.DesktopEnvironment.OPENBOX -> stringResource(R.string.connections_desktop_openbox_description)
                                else -> stringResource(R.string.connections_desktop_vnc_description)
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (!selectedDe.isWayland) {
                            sh.haven.core.ui.PasswordField(
                                value = password,
                                onValueChange = { onDraftChange(draft.copy(password = it)) },
                                label = stringResource(R.string.connections_desktop_vnc_password),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            // Per-DE VNC port. Defaults to the next free
                            // 5900+N for the active distro; the user can
                            // override (e.g. to match an SSH tunnel they
                            // already have set up, or to dodge a port
                            // that's in use elsewhere on the network).
                            // Range 5901-5999 is enforced; outside that
                            // we keep the field editable but disable
                            // Install via portValid.
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { v -> onDraftChange(draft.copy(portText = v.filter { it.isDigit() }.take(4))) },
                                label = { Text(stringResource(AppR.string.app_desktop_vnc_port_label)) },
                                supportingText = {
                                    Text(
                                        if (portValid) stringResource(AppR.string.app_desktop_vnc_display, portInt!! - 5900)
                                        else stringResource(AppR.string.app_desktop_vnc_port_range),
                                    )
                                },
                                isError = !portValid,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (selectedDe.isNative) {
                            var shellExpanded by remember { mutableStateOf(false) }
                            val shellOptions = listOf("/bin/sh", "/bin/ash", "/bin/bash", "/bin/zsh", "/bin/fish")
                            ExposedDropdownMenuBox(
                                expanded = shellExpanded,
                                onExpandedChange = { shellExpanded = it },
                            ) {
                                OutlinedTextField(
                                    value = shellCmd,
                                    onValueChange = { onDraftChange(draft.copy(shellCmd = it)) },
                                    label = { Text(stringResource(R.string.connections_desktop_shell)) },
                                    singleLine = true,
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = shellExpanded) },
                                    modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable),
                                )
                                ExposedDropdownMenu(
                                    expanded = shellExpanded,
                                    onDismissRequest = { shellExpanded = false },
                                ) {
                                    shellOptions.forEach { shell ->
                                        DropdownMenuItem(
                                            text = { Text(shell) },
                                            onClick = {
                                                onDraftChange(draft.copy(shellCmd = shell))
                                                shellExpanded = false
                                            },
                                        )
                                    }
                                }
                            }
                            Text(
                                stringResource(R.string.connections_desktop_addons_header),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            ProotManager.DesktopAddon.entries.forEach { addon ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Checkbox(
                                        checked = addon in selectedAddons,
                                        onCheckedChange = { checked ->
                                            onDraftChange(
                                                draft.copy(
                                                    addons = if (checked) selectedAddons + addon
                                                    else selectedAddons - addon,
                                                ),
                                            )
                                        },
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(addon.label, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            stringResource(AppR.string.app_desktop_addon_with_size, addon.description, addon.sizeEstimate),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    is ProotManager.DesktopSetupState.Installing -> {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                Text(
                                    desktopState.step,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                desktopState.progress?.let { pct ->
                                    Text(
                                        "${(pct * 100).toInt()}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            val progress = desktopState.progress
                            if (progress != null) {
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                    is ProotManager.DesktopSetupState.Complete -> {
                        Text(stringResource(R.string.connections_desktop_installed))
                    }
                    is ProotManager.DesktopSetupState.Error -> {
                        val phaseLabel = when (desktopState.phase) {
                            ProotManager.DePhase.Packages -> stringResource(AppR.string.app_desktop_phase_packages)
                            ProotManager.DePhase.VncConfig -> stringResource(AppR.string.app_desktop_phase_vnc_config)
                            ProotManager.DePhase.Marker -> stringResource(AppR.string.app_desktop_phase_marker)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            AssistChip(
                                onClick = {},
                                label = { Text(stringResource(AppR.string.app_desktop_setup_failed_phase, phaseLabel), style = MaterialTheme.typography.labelSmall) },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    labelColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                            )
                            Text(
                                stringResource(R.string.connections_desktop_setup_failed, desktopState.message),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (desktopState.logTail.isNotEmpty()) {
                                Text(
                                    desktopState.logTail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 10,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                            Text(
                                stringResource(AppR.string.app_desktop_proot_log_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (desktopState is ProotManager.DesktopSetupState.Idle) {
                // Wayland DEs don't surface a VNC port (no Xvnc), so
                // the dialog skips the port field and we pass null —
                // setupDesktop handles null as "no preference".
                val portArg = if (selectedDe.isWayland) null else portInt
                TextButton(
                    onClick = { onStart(password, selectedDe, selectedAddons, portArg) },
                    enabled = selectedDe.isWayland || portValid,
                ) { Text(stringResource(R.string.common_install)) }
            }
        },
        dismissButton = {
            if (!isInstalling) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            }
        },
    )
}
