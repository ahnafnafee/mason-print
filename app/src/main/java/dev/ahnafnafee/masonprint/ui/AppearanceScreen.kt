package dev.ahnafnafee.masonprint.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.ahnafnafee.masonprint.data.prefs.AppPrefs
import dev.ahnafnafee.masonprint.ui.icons.Lucide
import dev.ahnafnafee.masonprint.ui.theme.ThemeChoice
import dev.ahnafnafee.masonprint.ui.theme.ThemeMode
import dev.ahnafnafee.masonprint.ui.theme.ThemePalette
import dev.ahnafnafee.masonprint.ui.theme.colorScheme
import dev.ahnafnafee.masonprint.ui.theme.isDark
import dev.ahnafnafee.masonprint.ui.theme.withHighContrast

@Composable
internal fun AppearanceAction(modifier: Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(Lucide.Palette, contentDescription = "Appearance")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppearanceScreen(prefs: AppPrefs, onBack: () -> Unit) {
    val dark = ThemeChoice.mode.isDark(LocalConfiguration.current)
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Appearance") },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Lucide.ArrowLeft, contentDescription = "Back") }
            },
        )
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Color theme")
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ThemePalette.entries.forEach { palette ->
                            val base = palette.colorScheme(dark)
                            val preview = if (ThemeChoice.highContrast) base.withHighContrast(dark) else base
                            AppearanceOption(
                                label = palette.label,
                                description = palette.description,
                                selected = ThemeChoice.palette == palette,
                                onClick = { ThemeChoice.setPalette(prefs, palette) },
                                leading = {
                                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                        val accent = if (palette == ThemePalette.Mason) preview.tertiaryFixed else preview.tertiary
                                        listOf(preview.primary, accent).forEach { color ->
                                            Box(Modifier.size(15.dp).background(color, CircleShape))
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Accessibility")
                    HighContrastOption(
                        checked = ThemeChoice.highContrast,
                        onChange = { ThemeChoice.setHighContrast(prefs, it) },
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel("Display mode")
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        ThemeMode.entries.forEach { mode ->
                            AppearanceOption(
                                label = mode.label,
                                description = if (mode == ThemeMode.System) "Follows your phone" else null,
                                selected = ThemeChoice.mode == mode,
                                onClick = { ThemeChoice.set(prefs, mode) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppearanceOption(
    label: String,
    description: String?,
    selected: Boolean,
    onClick: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = if (selected) MaterialTheme.shapes.extraLarge else MaterialTheme.shapes.large,
        color = if (selected) colors.primaryContainer else colors.surfaceContainerLow,
        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurface,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            leading?.invoke()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            RadioButton(selected = selected, onClick = null)
        }
    }
}

@Composable
private fun HighContrastOption(checked: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("High contrast", style = MaterialTheme.typography.titleMedium)
                Text("Stronger text and borders", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = checked, onCheckedChange = null)
        }
    }
}
