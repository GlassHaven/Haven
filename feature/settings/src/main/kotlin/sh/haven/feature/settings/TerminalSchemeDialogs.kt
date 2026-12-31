package sh.haven.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import sh.haven.core.data.preferences.TerminalScheme
import sh.haven.core.data.preferences.UserPreferencesRepository.TerminalColorScheme
import sh.haven.core.ui.materialYouAnsiPalette

/** Slots in the editor: background, text, then the 16 ANSI colours. */
private const val BACKGROUND = 0
private const val FOREGROUND = 1
private const val FIRST_ANSI = 2

/** The preview is pinned only if this many of its lines and this much of the controls fit together. */
private const val PREVIEW_LINES = 12
private val PIN_CONTROLS_MIN_HEIGHT = 220.dp

private val schemeSaver = Saver<TerminalScheme?, String>(
    save = { scheme -> scheme?.let { TerminalScheme.encodeList(listOf(it)) } },
    restore = { TerminalScheme.decodeList(it).firstOrNull() },
)

/**
 * Picks a terminal colour scheme, and is also where the user makes, edits and
 * deletes their own. A new scheme always starts as a copy of an existing one.
 */
@Composable
internal fun ColorSchemeDialog(
    title: String,
    currentScheme: TerminalScheme,
    customSchemes: List<TerminalScheme>,
    onDismiss: () -> Unit,
    onSelect: (TerminalScheme) -> Unit,
    onSave: (TerminalScheme) -> Unit,
    onDelete: (TerminalScheme) -> Unit,
) {
    var editing by rememberSaveable(stateSaver = schemeSaver) { mutableStateOf(null) }
    editing?.let { scheme ->
        val exists = customSchemes.any { it.key == scheme.key }
        TerminalSchemeEditor(
            initial = scheme,
            isNew = !exists,
            onDismiss = { editing = null },
            onSave = { edited ->
                onSave(edited)
                editing = null
                // Making a scheme is choosing it; editing one need not change the choice.
                if (!exists) onSelect(edited)
            },
            onDelete = {
                onDelete(scheme)
                editing = null
            },
        )
        return
    }

    // MATERIAL_YOU's longs are placeholders: show, and copy, the live theme's colours.
    val surface = MaterialTheme.colorScheme.surface.toArgb().toLong() and 0xFFFFFFFFL
    val onSurface = MaterialTheme.colorScheme.onSurface.toArgb().toLong() and 0xFFFFFFFFL
    val themePalette = materialYouAnsiPalette(MaterialTheme.colorScheme).map { it.toLong() and 0xFFFFFFFFL }
    val schemes = (customSchemes + TerminalColorScheme.entries.map { it.scheme }).map { stored ->
        if (stored.isDynamic) {
            stored.copy(background = surface, foreground = onSurface, ansi = themePalette)
        } else {
            stored
        }
    }

    var choosingStart by rememberSaveable { mutableStateOf(false) }
    if (choosingStart) {
        StartFromDialog(
            schemes = schemes,
            onDismiss = { choosingStart = false },
            onChoose = { copy ->
                choosingStart = false
                editing = copy
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.settings_custom_scheme_new)) },
                    leadingContent = { Icon(Icons.Filled.Add, contentDescription = null) },
                    modifier = Modifier.clickable(role = Role.Button) { choosingStart = true },
                )
                schemes.forEach { scheme ->
                    val copyName = stringResource(R.string.settings_custom_scheme_copy_name, scheme.label)
                    ListItem(
                        headlineContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SchemeSwatch(scheme)
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(scheme.label)
                            }
                        },
                        leadingContent = {
                            RadioButton(selected = scheme.key == currentScheme.key, onClick = null)
                        },
                        trailingContent = {
                            IconButton(
                                onClick = {
                                    editing = if (scheme.isCustom) scheme else scheme.asCopy(copyName)
                                },
                            ) {
                                if (scheme.isCustom) {
                                    Icon(
                                        Icons.Filled.Edit,
                                        stringResource(R.string.settings_custom_scheme_edit, scheme.label),
                                    )
                                } else {
                                    Icon(
                                        Icons.Filled.ContentCopy,
                                        stringResource(R.string.settings_custom_scheme_copy, scheme.label),
                                    )
                                }
                            }
                        },
                        modifier = Modifier.clickable(role = Role.RadioButton) { onSelect(scheme) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

private fun TerminalScheme.asCopy(name: String): TerminalScheme =
    copy(key = TerminalScheme.newCustomKey(), label = name.take(TerminalScheme.MAX_LABEL_LENGTH))

/** Picks the scheme a new one starts from, each shown with a line of text in its own colours. */
@Composable
private fun StartFromDialog(
    schemes: List<TerminalScheme>,
    onDismiss: () -> Unit,
    onChoose: (TerminalScheme) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_custom_scheme_start_from)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                schemes.forEach { scheme ->
                    val copyName = stringResource(R.string.settings_custom_scheme_copy_name, scheme.label)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { onChoose(scheme.asCopy(copyName)) }
                            .padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(scheme.label, style = MaterialTheme.typography.bodyLarge)
                        TerminalSample(editorColors(scheme), ::shortSample)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/** Terminal output drawn in [colors], which are in the editor's slot order. */
@Composable
private fun TerminalSample(
    colors: LongArray,
    sample: (LongArray) -> AnnotatedString,
) {
    Text(
        text = sample(colors),
        color = Color(colors[FOREGROUND]),
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(Color(colors[BACKGROUND]))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            // It is a picture of colours: reading it out would only be noise.
            .clearAndSetSemantics {},
    )
}

private fun editorColors(scheme: TerminalScheme): LongArray =
    longArrayOf(scheme.background, scheme.foreground) + scheme.ansi

@Composable
private fun SchemeSwatch(scheme: TerminalScheme) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Color(scheme.background))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = "A", color = Color(scheme.foreground), fontFamily = FontFamily.Monospace)
    }
}

/** Name, background, text and all 16 ANSI colours of one of the user's schemes. */
@Composable
private fun TerminalSchemeEditor(
    initial: TerminalScheme,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (TerminalScheme) -> Unit,
    onDelete: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial.label) }
    var colors by rememberSaveable {
        mutableStateOf(editorColors(initial))
    }
    var selected by rememberSaveable { mutableIntStateOf(BACKGROUND) }
    var hexValid by remember { mutableStateOf(true) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }

    if (confirmDelete) {
        // Coming back rebuilds the colour editor from the last valid colour.
        val cancelDelete = {
            confirmDelete = false
            hexValid = true
        }
        AlertDialog(
            onDismissRequest = cancelDelete,
            text = { Text(stringResource(R.string.settings_custom_scheme_delete_message, initial.label)) },
            confirmButton = {
                TextButton(onClick = onDelete) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = cancelDelete) { Text(stringResource(R.string.common_cancel)) }
            },
        )
        return
    }

    // Switching rebuilds the editor from the last valid colour; re-tapping the
    // selected slot does not, so an unfinished hex code must stay invalid.
    val select: (Int) -> Unit = { slot ->
        if (slot != selected) {
            selected = slot
            hexValid = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        // Nearly the full width, so eight swatches in a row stay big enough to tap.
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        title = {
            Text(
                if (isNew) stringResource(R.string.settings_custom_scheme_new)
                else stringResource(R.string.settings_custom_scheme_edit, initial.label),
            )
        },
        text = {
            BoxWithConstraints {
                // Stays in view while the sliders move, unless the keyboard or a
                // sideways phone leaves too little room for both.
                // Converted per line: Android 14 barely scales large sp values.
                val lineHeight = with(LocalDensity.current) {
                    MaterialTheme.typography.bodySmall.lineHeight.toDp()
                }
                val pinPreview = maxHeight >= PIN_CONTROLS_MIN_HEIGHT + lineHeight * PREVIEW_LINES
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pinPreview) TerminalSample(colors, ::fullSample)
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(TerminalScheme.MAX_LABEL_LENGTH) },
                            label = { Text(stringResource(R.string.settings_custom_scheme_name)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (!pinPreview) TerminalSample(colors, ::fullSample)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = selected == BACKGROUND,
                                onClick = { select(BACKGROUND) },
                                label = { Text(stringResource(R.string.settings_custom_colors_background)) },
                            )
                            FilterChip(
                                selected = selected == FOREGROUND,
                                onClick = { select(FOREGROUND) },
                                label = { Text(stringResource(R.string.settings_custom_colors_text)) },
                            )
                        }
                        AnsiRow(stringResource(R.string.settings_custom_scheme_normal), 0..7, colors, selected, select)
                        AnsiRow(stringResource(R.string.settings_custom_scheme_bright), 8..15, colors, selected, select)
                        // Says which colour the controls below change: in many schemes the
                        // background and colour 0 look the same but are separate.
                        // The swatch gives feedback when the keyboard pushes the preview out of view.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(colors[selected]))
                                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp)),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(slotName(selected), style = MaterialTheme.typography.titleSmall)
                        }
                        key(selected) {
                            ColorEditor(
                                initial = colors[selected],
                                onChange = { color ->
                                    hexValid = color != null
                                    if (color != null) {
                                        colors = colors.copyOf().also { it[selected] = color }
                                    }
                                },
                            )
                        }
                        Text(
                            text = stringResource(R.string.settings_custom_scheme_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        TerminalScheme(
                            key = initial.key,
                            label = name.trim(),
                            background = colors[BACKGROUND],
                            foreground = colors[FOREGROUND],
                            ansi = colors.drop(FIRST_ANSI),
                        ),
                    )
                },
                enabled = hexValid && name.isNotBlank(),
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            Row {
                if (!isNew) {
                    TextButton(onClick = { confirmDelete = true }) {
                        Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            }
        },
    )
}

/** Appends text in one of the ANSI colours, optionally on another one. */
private fun AnnotatedString.Builder.ansi(colors: LongArray, index: Int, text: String, on: Int? = null) {
    val background = if (on == null) Color.Unspecified else Color(colors[FIRST_ANSI + on])
    withStyle(SpanStyle(color = Color(colors[FIRST_ANSI + index]), background = background)) { append(text) }
}

/** One line, short enough for a narrow phone, that shows a scheme's character: prompt, plain text and the main colours. */
private fun shortSample(colors: LongArray): AnnotatedString = buildAnnotatedString {
    ansi(colors, 12, "~")
    append("$ ")
    ansi(colors, 4, "dir ")
    ansi(colors, 2, "run ")
    ansi(colors, 6, "link ")
    ansi(colors, 3, "warn ")
    ansi(colors, 1, "err ")
    ansi(colors, 5, "key")
}

/** Typical terminal output that uses all 16 colours, so each edit can be judged in context. */
private fun fullSample(colors: LongArray): AnnotatedString = buildAnnotatedString {
    ansi(colors, 10, "user@host")
    append(":")
    ansi(colors, 12, "~/src")
    append("$ ls\n")
    ansi(colors, 4, "docs ")
    ansi(colors, 2, "run.sh ")
    ansi(colors, 6, "link ")
    ansi(colors, 13, "pic.png ")
    append("notes\n")
    append("$ git diff\n")
    ansi(colors, 14, "@@ -1,2 +1,2 @@\n")
    ansi(colors, 1, "- removed line\n")
    ansi(colors, 2, "+ added line\n")
    ansi(colors, 5, "return ")
    ansi(colors, 3, "\"text\" ")
    ansi(colors, 8, "# comment\n")
    ansi(colors, 11, "WARN ")
    append("slow  ")
    ansi(colors, 9, "ERROR ")
    append("failed\n")
    ansi(colors, 0, " NORMAL ", on = 4)
    ansi(colors, 15, " main.kt ", on = 8)
    ansi(colors, 0, " utf-8 ", on = 7)
}

/** What programs call each ANSI colour, whatever it is set to. The bright ones repeat the order. */
private val ANSI_NAMES = listOf(
    R.string.settings_custom_scheme_black,
    R.string.settings_custom_scheme_red,
    R.string.settings_custom_scheme_green,
    R.string.settings_custom_scheme_yellow,
    R.string.settings_custom_scheme_blue,
    R.string.settings_custom_scheme_magenta,
    R.string.settings_custom_scheme_cyan,
    R.string.settings_custom_scheme_white,
)

@Composable
private fun slotName(slot: Int): String = when (slot) {
    BACKGROUND -> stringResource(R.string.settings_custom_colors_background)
    FOREGROUND -> stringResource(R.string.settings_custom_colors_text)
    else -> {
        val index = slot - FIRST_ANSI
        val name = stringResource(ANSI_NAMES[index % ANSI_NAMES.size])
        stringResource(R.string.settings_custom_scheme_color_named, index, name)
    }
}

@Composable
private fun AnsiRow(
    title: String,
    indices: IntRange,
    colors: LongArray,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    Column {
        Text(title, style = MaterialTheme.typography.bodySmall)
        Row {
            indices.forEach { index ->
                val slot = FIRST_ANSI + index
                val isSelected = slot == selected
                val label = stringResource(R.string.settings_custom_scheme_color, index) +
                    ", " + TerminalScheme.formatHex(colors[slot])
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .selectable(selected = isSelected, role = Role.RadioButton) { onSelect(slot) }
                        .semantics { contentDescription = label }
                        .padding(2.dp)
                        .border(
                            width = if (isSelected) 3.dp else 1.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outline,
                            shape = RoundedCornerShape(6.dp),
                        )
                        .padding(if (isSelected) 5.dp else 1.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(colors[slot])),
                )
            }
        }
    }
}

/**
 * Hex field plus hue/saturation/brightness sliders for one colour. Reports null
 * while the hex field is incomplete. The slider positions are held separately
 * from the colour because black and greys have no hue of their own, so deriving
 * them each time would snap the hue slider back to zero.
 */
@Composable
private fun ColorEditor(initial: Long, onChange: (Long?) -> Unit) {
    var hex by remember { mutableStateOf(TextFieldValue(TerminalScheme.formatHex(initial))) }
    var hsv by remember { mutableStateOf(toHsv(initial)) }
    val valid = TerminalScheme.parseHex(hex.text) != null

    // Tapping the field selects the old code, so typing a new one replaces it
    // instead of adding to it, which would be invalid.
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    LaunchedEffect(focused) {
        if (focused) hex = hex.copy(selection = TextRange(0, hex.text.length))
    }

    OutlinedTextField(
        value = hex,
        onValueChange = { typed ->
            // Longer than #RRGGBB on purpose: a pasted #AARRGGBB must show as an
            // error, not be cut down to a different valid colour.
            // A # after other text starts a new code, typed without clearing the old one.
            val restart = typed.text.lastIndexOf('#').coerceAtLeast(0)
            val text = typed.text.drop(restart).trim().take(9)
            // Moving the cursor also lands here, and must not disturb the sliders.
            val changed = text != hex.text
            hex = if (text == typed.text) typed else TextFieldValue(text, TextRange(text.length))
            if (changed) {
                val color = TerminalScheme.parseHex(text)
                if (color != null) hsv = toHsv(color)
                onChange(color)
            }
        },
        label = { Text(stringResource(R.string.settings_custom_colors_hex)) },
        isError = !valid,
        supportingText = if (valid) null else {
            { Text(stringResource(R.string.settings_custom_colors_hex_error)) }
        },
        singleLine = true,
        interactionSource = interactions,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
        ),
        modifier = Modifier.fillMaxWidth(),
    )

    val setHsv: (List<Float>) -> Unit = { next ->
        hsv = next
        val color = android.graphics.Color.HSVToColor(next.toFloatArray()).toLong() and 0xFFFFFFFFL
        val code = TerminalScheme.formatHex(color)
        hex = TextFieldValue(code, TextRange(0, code.length))
        onChange(color)
    }
    HsvSlider(stringResource(R.string.settings_custom_colors_hue), hsv[0], 360f) {
        setHsv(listOf(it, hsv[1], hsv[2]))
    }
    HsvSlider(stringResource(R.string.settings_custom_colors_saturation), hsv[1], 1f) {
        setHsv(listOf(hsv[0], it, hsv[2]))
    }
    HsvSlider(stringResource(R.string.settings_custom_colors_brightness), hsv[2], 1f) {
        setHsv(listOf(hsv[0], hsv[1], it))
    }
}

@Composable
private fun HsvSlider(label: String, value: Float, max: Float, onChange: (Float) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = 0f..max,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

private fun toHsv(color: Long): List<Float> =
    FloatArray(3).also { android.graphics.Color.colorToHSV(color.toInt(), it) }.toList()
