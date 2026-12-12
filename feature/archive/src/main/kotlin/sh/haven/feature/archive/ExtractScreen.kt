package sh.haven.feature.archive

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import sh.haven.core.local.proot.ArchiveRouteBlock
import sh.haven.core.local.proot.ZipNameEncoding
import sh.haven.core.ui.PasswordField

// #959 Part B — native archive extraction UI. The screen is stateless: the
// host ViewModel owns the state below and every side effect (listing,
// routing, extraction) runs there on Dispatchers.IO — the editor/imagetools
// pattern. This file only renders state and forwards callbacks.

/**
 * One row of the entry listing — a display model independent of the archive
 * format, so the screen does not care whether the zip or the 7z reader
 * produced the listing.
 *
 * [encrypted] covers both native AES and legacy ZipCrypto entries: the badge
 * means "this entry is encrypted"; the router decides who can decrypt it.
 */
data class ArchiveEntryUi(
    val name: String,
    val sizeBytes: Long,
    val isDirectory: Boolean,
    val encrypted: Boolean,
)

/**
 * Outcome of the listing pass. Both listing APIs are blocking file I/O —
 * the host runs them on Dispatchers.IO.
 */
sealed interface ArchiveListPhase {
    data object Loading : ArchiveListPhase
    data class Loaded(val entries: List<ArchiveEntryUi>) : ArchiveListPhase
    data class Failed(val reason: String) : ArchiveListPhase

    /**
     * #959 step 8 — the archive has no native listing (RAR, header-encrypted
     * 7z) but the guest tools can extract it: the screen explains and offers
     * Extract without entries.
     */
    data object GuestOnly : ArchiveListPhase
}

/**
 * Everything [ExtractScreen] renders. The host ViewModel owns and mutates
 * it; the screen never holds extraction state itself.
 *
 * [password] is UI state for the text field, not a secret store — the host
 * converts it at the extraction call site. No zeroization promise, matching
 * the repo's precedent for password handling.
 */
data class ArchiveExtractionUiState(
    /** The archive's file name, shown in the top bar. */
    val archiveName: String,
    val listPhase: ArchiveListPhase = ArchiveListPhase.Loading,
    /**
     * Encodings this runtime supports — the host filters with
     * [ZipNameEncoding.isSupportedOnThisRuntime]; Android's charset registry
     * carries none of the CJK charsets and no CP437.
     */
    val availableEncodings: List<ZipNameEncoding> =
        ZipNameEncoding.entries.filter { it.isSupportedOnThisRuntime },
    val selectedEncoding: ZipNameEncoding = ZipNameEncoding.CP437,
    val password: String = "",
    /**
     * True when the listing found encrypted entries or extraction returned
     * NeedsPassword — the screen shows the password field then.
     */
    val showPassword: Boolean = false,
    val isExtracting: Boolean = false,
    /** The sibling `<name>-extracted/` directory extraction writes to (collision-suffixed). */
    val destinationPath: String = "",
    /** Set on success; the Open action lets the host jump to the result. */
    val extractedTo: String? = null,
    /** Set on extraction failure; the screen shows a dialog with the reason. */
    val failureReason: String? = null,
    /**
     * Set when routing rejected the archive (no native path and no guest
     * tools) — the screen explains why instead of offering extraction.
     */
    val routeBlock: ArchiveRouteBlock? = null,
    /**
     * #959 step 8 — guest-tool state for a blocked route.
     * [guestToolsInstallable]: the active distro's family has an install
     * script for the missing tools, so the screen offers Install (the same
     * button doubles as Retry after a failure). [guestToolsUnsupported]: no
     * distro, or a family the catalog cannot serve — the block message stays
     * generic instead of promising an install that cannot happen.
     */
    val guestToolsInstallable: Boolean = false,
    val guestToolsUnsupported: Boolean = false,
    val isInstallingGuestTools: Boolean = false,
    /** Set when the guest-tool install script failed; shown above the Retry button. */
    val guestInstallFailure: String? = null,
)

/**
 * The archive extraction screen: entry listing, password and encoding
 * options, destination, progress, and result. Stateless — see
 * [ArchiveExtractionUiState] for the host-owned state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExtractScreen(
    state: ArchiveExtractionUiState,
    onBack: () -> Unit,
    onPasswordChange: (String) -> Unit,
    onEncodingChange: (ZipNameEncoding) -> Unit,
    onExtract: () -> Unit,
    onInstallGuestTools: () -> Unit,
    onOpenExtracted: () -> Unit,
    onDismissFailure: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        state.archiveName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            val block = state.routeBlock
            if (block != null) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    RouteBlockMessage(block, unsupported = state.guestToolsUnsupported)
                    if (state.guestToolsInstallable) {
                        GuestToolsInstallArea(
                            installing = state.isInstallingGuestTools,
                            failure = state.guestInstallFailure,
                            onInstall = onInstallGuestTools,
                        )
                    }
                }
            } else {
                DestinationRow(state.destinationPath)
                EncodingDropdown(
                    available = state.availableEncodings,
                    selected = state.selectedEncoding,
                    onSelect = onEncodingChange,
                )
                if (state.showPassword) {
                    PasswordField(
                        value = state.password,
                        onValueChange = onPasswordChange,
                        label = stringResource(R.string.archive_password_label),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        enabled = !state.isExtracting,
                    )
                }
                ListingArea(state.listPhase, Modifier.weight(1f))
                ActionBar(
                    state = state,
                    onExtract = onExtract,
                    onOpenExtracted = onOpenExtracted,
                )
            }
        }
    }

    state.failureReason?.let { reason ->
        AlertDialog(
            onDismissRequest = onDismissFailure,
            title = { Text(stringResource(R.string.archive_failed_title)) },
            text = { Text(reason) },
            confirmButton = {
                TextButton(onClick = onDismissFailure) {
                    Text(stringResource(R.string.common_close))
                }
            },
        )
    }
}

/** Why routing refused the archive — the localized explanation, no extract button. */
@Composable
private fun RouteBlockMessage(
    block: ArchiveRouteBlock,
    modifier: Modifier = Modifier,
    /**
     * #959 step 8 — the guest tools cannot be installed here (no distro, or
     * the family has no package list): every per-block message promises an
     * install, so swap in one generic line instead.
     */
    unsupported: Boolean = false,
) {
    val message = if (unsupported) {
        stringResource(R.string.archive_block_tools_unsupported)
    } else {
        when (block) {
            ArchiveRouteBlock.ZIP_CRYPTO -> stringResource(R.string.archive_block_zip_crypto)
            ArchiveRouteBlock.SEVEN_ZIP_HEADER_ENCRYPTED -> stringResource(R.string.archive_block_seven_zip_header)
            ArchiveRouteBlock.RAR -> stringResource(R.string.archive_block_rar)
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            message,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * #959 step 8 — the guest-tool install affordance under a route block:
 * progress while the catalog's install script runs, otherwise the Install
 * button (which doubles as Retry once [failure] is set).
 */
@Composable
private fun GuestToolsInstallArea(
    installing: Boolean,
    failure: String?,
    onInstall: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
    ) {
        if (installing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(0.6f))
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.archive_installing_tools),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            failure?.let {
                Text(
                    stringResource(R.string.archive_install_tools_failed, it),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(8.dp))
            }
            Button(onClick = onInstall) {
                Text(stringResource(R.string.archive_install_tools))
            }
        }
    }
}

/** Read-only destination line: the sibling directory extraction will write to. */
@Composable
private fun DestinationRow(destinationPath: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.archive_extract_to),
            style = MaterialTheme.typography.labelLarge,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            destinationPath,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Name-encoding selector for zips whose entries do not carry the UTF-8
 * language-encoding flag. Hidden when the runtime filter leaves a single
 * option — there is nothing to choose.
 */
@Composable
private fun EncodingDropdown(
    available: List<ZipNameEncoding>,
    selected: ZipNameEncoding,
    onSelect: (ZipNameEncoding) -> Unit,
) {
    if (available.size <= 1) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    ) {
        OutlinedTextField(
            value = selected.charsetName,
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.archive_encoding_label)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            singleLine = true,
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            available.forEach { encoding ->
                DropdownMenuItem(
                    text = { Text(encoding.charsetName) },
                    onClick = {
                        onSelect(encoding)
                        expanded = false
                    },
                )
            }
        }
    }
}

/** The entry listing: loading, failed, guest-only, empty, or rows. */
@Composable
private fun ListingArea(phase: ArchiveListPhase, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        when (phase) {
            is ArchiveListPhase.Loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.archive_loading_entries),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            is ArchiveListPhase.Failed -> Text(
                stringResource(R.string.archive_list_failed, phase.reason),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )

            ArchiveListPhase.GuestOnly -> Text(
                stringResource(R.string.archive_guest_only),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            is ArchiveListPhase.Loaded -> if (phase.entries.isEmpty()) {
                Text(
                    stringResource(R.string.archive_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(phase.entries) { entry ->
                        EntryRow(entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun EntryRow(entry: ArchiveEntryUi) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                entry.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.encrypted) {
                Text(
                    stringResource(R.string.archive_encrypted_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
        if (!entry.isDirectory) {
            Text(
                Formatter.formatFileSize(context, entry.sizeBytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** Progress banner, result banner with Open, and the Extract button. */
@Composable
private fun ActionBar(
    state: ArchiveExtractionUiState,
    onExtract: () -> Unit,
    onOpenExtracted: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
    ) {
        if (state.isExtracting) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.archive_extracting),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(8.dp))
        }
        val extractedTo = state.extractedTo
        if (extractedTo != null) {
            Surface(
                tonalElevation = 3.dp,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.archive_extracted_to, extractedTo),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onOpenExtracted) {
                        Text(stringResource(R.string.archive_open))
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Button(
            onClick = onExtract,
            enabled = !state.isExtracting &&
                (state.listPhase is ArchiveListPhase.Loaded || state.listPhase == ArchiveListPhase.GuestOnly),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.archive_extract))
        }
    }
}