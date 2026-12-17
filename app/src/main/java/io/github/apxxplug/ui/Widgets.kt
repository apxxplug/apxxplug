package io.github.apxxplug.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SecureTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.apxxplug.R
import io.github.apxxplug.remote.Names
import io.github.apxxplug.remote.Wire
import kotlinx.coroutines.delay

// Spacing scale: 4 / 8 / 12 / 16 / 24 dp. Pages: 16 dp sides, 12 dp between items, sections 24 dp apart.

/** Scrolling page body. */
@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
    content = content,
)

@Composable
fun PageTitle(text: String) = Text(text, style = MaterialTheme.typography.headlineSmall)

@Composable
fun Section(text: String) =
    Text(text, Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)

/** One sentence under the control it explains. */
@Composable
fun Help(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign: TextAlign? = null) =
    Text(text, modifier, color = color, style = MaterialTheme.typography.bodySmall, textAlign = textAlign)

@Composable
fun Ico(@DrawableRes id: Int, description: String?, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) =
    Icon(painterResource(id), description, modifier, tint)

/** Strong red in both themes: the dark scheme's error is a pale salmon, too soft for STOP. */
private val DANGER = Color(0xFFC62828)

/** Main action of a page or block: full width. [danger] = red (STOP, quit). */
@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, danger: Boolean = false, enabled: Boolean = true, @DrawableRes icon: Int? = null) =
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled,
        colors = if (danger) ButtonDefaults.buttonColors(DANGER, Color.White) else ButtonDefaults.buttonColors(),
    ) {
        if (icon != null) { Ico(icon, null, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, style = MaterialTheme.typography.titleMedium)
    }

/** Secondary action. */
@Composable
fun TonalButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, @DrawableRes icon: Int? = null, enabled: Boolean = true) =
    FilledTonalButton(onClick, modifier, enabled = enabled, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        if (icon != null) { Ico(icon, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }

@Composable
fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) =
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked, onChange, enabled = enabled)
    }

/** The app's slider: the toy pad's track and ball, name above, value inside. A page scrolls over it. */
@Composable
fun LabeledSlider(
    label: String, value: String, fraction: Float, onChange: (Float) -> Unit,
    modifier: Modifier = Modifier, enabled: Boolean = true, steps: Int = 0,
) = Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(label, style = MaterialTheme.typography.bodyMedium, color = if (enabled) Color.Unspecified else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
    Pad(PadMode.H, fraction, 0f, { _, _ -> value }, { x, _ -> onChange(x) }, Modifier.fillMaxWidth().height(48.dp), enabled,
        steps = steps, grabAtOnce = false)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Segments(labels: List<String>, selected: Int, onPick: (Int) -> Unit, enabled: Boolean = true) =
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        labels.forEachIndexed { i, l ->
            SegmentedButton(i == selected, { onPick(i) }, SegmentedButtonDefaults.itemShape(i, labels.size), enabled = enabled, label = {
                Text(l, maxLines = 1, overflow = TextOverflow.Ellipsis)
            })
        }
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Chips(labels: List<String>, selected: Int, onPick: (Int) -> Unit, enabled: Boolean = true) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, l -> FilterChip(i == selected, { onPick(i) }, { Text(l) }, enabled = enabled) }
    }

/** Header that opens and closes the block under it. */
@Composable
fun Collapsible(title: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    // Looks like a Section header, with the chevron at the end.
    Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
        Ico(R.drawable.ic_expand, null, modifier = Modifier.rotate(if (open) 180f else 0f), tint = MaterialTheme.colorScheme.primary)
    }
    if (open) Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
fun Field(
    value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier,
    singleLine: Boolean = true, enabled: Boolean = true,
    placeholder: String? = null, keyboard: KeyboardType = KeyboardType.Text, trailing: (@Composable () -> Unit)? = null,
) = LineField(value, onChange, { Text(label) }, modifier.fillMaxWidth(), enabled, singleLine, placeholder, trailing,
    KeyboardOptions(keyboardType = keyboard))

/** Text field drawn as a line under the text: no box, text in line with the page edge. */
@Composable
fun LineField(
    value: String, onChange: (String) -> Unit, label: @Composable () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, singleLine: Boolean = true, placeholder: String? = null, trailing: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default, keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    val source = remember { MutableInteractionSource() }
    val c = MaterialTheme.colorScheme
    BasicTextField(
        value, onChange, modifier.defaultMinSize(minHeight = TextFieldDefaults.MinHeight), enabled = enabled, singleLine = singleLine,
        minLines = if (singleLine) 1 else 2, keyboardOptions = keyboardOptions, keyboardActions = keyboardActions, interactionSource = source,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = if (enabled) c.onSurface else c.onSurface.copy(alpha = 0.38f)),
        cursorBrush = SolidColor(c.primary),
    ) { inner ->
        TextFieldDefaults.DecorationBox(
            value, inner, enabled, singleLine, VisualTransformation.None, source,
            label = label, placeholder = placeholder?.let { { Text(it) } }, trailingIcon = trailing, colors = lineField(),
            contentPadding = TextFieldDefaults.contentPaddingWithLabel(start = 0.dp, end = 0.dp),
        )
    }
}

@Composable
fun PasswordField(state: TextFieldState, label: String) =
    SecureTextField(state, Modifier.fillMaxWidth(), label = { Text(label) }, colors = lineField(),
        contentPadding = TextFieldDefaults.contentPaddingWithLabel(start = 0.dp, end = 0.dp))

/** Text fields are just a line under the text, no box. */
@Composable
fun lineField() = TextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent, errorContainerColor = Color.Transparent,
)

/**
 * Field that saves a moment after typing stops, not on every key, and when it leaves the screen sooner.
 * [trailing] gets a setter for the text. [max] = most characters, with a counter under the field.
 */
@Composable
fun SavedField(saved: String, save: (String) -> Unit, label: String, singleLine: Boolean = true, placeholder: String? = null,
               max: Int? = null, trailing: (@Composable (set: (String) -> Unit) -> Unit)? = null) {
    var text by rememberSaveable { mutableStateOf(saved) }
    val last by rememberUpdatedState(saved)
    val store by rememberUpdatedState(save)
    LaunchedEffect(text) { delay(700); if (text != last) store(text) }
    DisposableEffect(Unit) { onDispose { if (text != last) store(text) } }
    Field(text, { text = if (max != null) Wire.cut(it, max) else it }, label, singleLine = singleLine, placeholder = placeholder,
        trailing = trailing?.let { t -> { t { text = it } } })
    if (max != null) Help("${text.codePointCount(0, text.length)} / $max", Modifier.fillMaxWidth(), textAlign = TextAlign.End)
}

/** "Your name", with a dice inside the field for a random one. */
@Composable
fun NameField(ui: Ui) = SavedField(ui.s.settings.name, { if (it.isNotBlank()) ui.s.setName(it) }, stringResource(R.string.your_name)) { set ->
    IconButton({ set(Names.random()) }) { Ico(R.drawable.ic_dice, stringResource(R.string.random_name)) }
}

/** Small rounded label: status, who controls, people. */
@Composable
fun Pill(text: String, color: Color = MaterialTheme.colorScheme.secondaryContainer, @DrawableRes icon: Int? = null) =
    Surface(color = color, shape = MaterialTheme.shapes.small) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) { Ico(icon, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)) }
            Text(text, style = MaterialTheme.typography.labelMedium)
        }
    }
