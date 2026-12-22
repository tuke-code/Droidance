// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens.home

import com.droidance.ui.theme.AppDimensions
import com.droidance.ui.theme.AppIconSize
import com.droidance.ui.theme.AppShapes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droidance.R
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.ui.viewmodel.ComposerPreferences

@Composable
internal fun ComposerSelectionControls(
    modelOptions: List<ComposerModelOption>,
    preferences: ComposerPreferences,
    onModelSelected: (ComposerModelOption) -> Unit,
    onDismiss: () -> Unit
) {
    val activeModel = preferences.model ?: modelOptions.firstOrNull()
    Column(Modifier.width(280.dp).padding(horizontal = 8.dp)) {
        ComposerMenuHeader(stringResource(R.string.composer_model_title), onDismiss)
        modelOptions.forEach { option ->
            ComposerChoiceRow(option.modelId, option.providerName, option == activeModel) {
                onModelSelected(option)
            }
        }
    }
}

@Composable
private fun ComposerMenuHeader(title: String, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        IconButton(onClick = onDismiss, modifier = Modifier.size(AppDimensions.SecondaryTouchSize)) {
            Icon(DroidanceIcons.Close, stringResource(R.string.composer_picker_close), Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ComposerChoiceRow(
    title: String,
    subtitle: String = "",
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(AppShapes.Control)
            .background(if (selected) MaterialTheme.colorScheme.surfaceVariant else androidx.compose.ui.graphics.Color.Transparent)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (selected) Icon(DroidanceIcons.Check, null, Modifier.size(AppIconSize.Inline)) else Spacer(Modifier.size(AppIconSize.Inline))
    }
}
