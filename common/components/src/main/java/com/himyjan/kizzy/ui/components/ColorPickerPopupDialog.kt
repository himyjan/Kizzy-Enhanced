package com.himyjan.kizzy.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.WideColor
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog

@Composable
fun ColorPickerPopupDialog(show: Boolean, onDismissRequest: () -> Unit, initialColor: Color, onColorChanged: (Color) -> Unit) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val swatches = remember { listOf(Color(0xFF6750A4), Color(0xFF006874), Color(0xFF984061), Color(0xFF2B6C3B), Color(0xFF885200), Color(0xFF1E5EB3), Color(0xFFBF1527), Color(0xFF5865F2), Color(0xFFFFFFFF), Color(0xFF000000)) }
    // Keep edits in draftColor until Apply is clicked so Cancel or dismissal discards uncommitted changes.
    var draftColor by remember(initialColor, show) { mutableStateOf(initialColor) }
    LaunchedEffect(initialColor, show) { if (show) draftColor = initialColor }
    val currentSerialized = remember(initialColor) { WideColor.from(initialColor).serialize() }
    val selectedSerialized = remember(draftColor) { WideColor.from(draftColor).serialize() }
    if (show) {
        FrostedAlertDialog(
            onDismissRequest = onDismissRequest,
            confirmButton = { Button(onClick = { onColorChanged(draftColor); onDismissRequest() }) { Text(text = stringResource(R.string.color_picker_apply)) } },
            dismissButton = { TextButton(onClick = onDismissRequest) { Text(text = stringResource(R.string.color_picker_cancel)) } },
            title = { Text(text = stringResource(R.string.color_picker_title)) },
            text = {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(text = "Current", style = MaterialTheme.typography.labelMedium)
                            Box(modifier = Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(8.dp)).background(initialColor).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(8.dp)))
                            Text(text = currentSerialized, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(text = "Selected", style = MaterialTheme.typography.labelMedium)
                            Box(modifier = Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(8.dp)).background(draftColor).border(1.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)))
                            Text(text = selectedSerialized, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                    }
                    ColorWheelPie(selectedColor = draftColor, onColorChanged = { updated -> draftColor = updated }, wheelSize = 220.dp)
                    OutlinedButton(onClick = { clipboardManager.setText(AnnotatedString(selectedSerialized)) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { Text(text = "Copy Selected Color") }
                    Text(text = stringResource(R.string.color_picker_swatches), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 16.dp))
                    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        swatches.forEach { swatch -> val isSelected = swatch.toArgb() == draftColor.toArgb(); Box(modifier = Modifier.size(32.dp).clip(CircleShape).background(swatch).border(width = if (isSelected) 3.dp else 1.dp, color = MaterialTheme.colorScheme.onSurface, shape = CircleShape).clickable { draftColor = swatch }) }
                    }
                    PasteColorInputSection(onColorParsedAndAutoSave = { parsedColor, _ -> draftColor = parsedColor }, currentColor = WideColor.from(draftColor), onCopySerialized = { clipboardManager.setText(AnnotatedString(selectedSerialized)) })
                }
            },
        )
    }
}
