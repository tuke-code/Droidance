// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.connection

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.droidance.ui.components.droidanceCardBorder
import com.droidance.ui.theme.AppDimensions
import com.droidance.ui.theme.AppShapes
import com.droidance.ui.theme.StatusSuccess

@Composable
internal fun ConnectionChoiceCard(
    title: String,
    description: String,
    icon: ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    activeLabel: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val fallbackBorder = droidanceCardBorder(selected = selected)
    val borderColor by animateColorAsState(
        if (selected) scheme.onSurface else fallbackBorder.brush.let {
            if (com.droidance.ui.theme.LocalAppIsDark.current) Color.White.copy(alpha = 0.07f)
            else Color.Black.copy(alpha = 0.055f)
        },
        label = "selection"
    )
    Surface(
        modifier = modifier.fillMaxWidth().clip(AppShapes.Card)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = AppShapes.Card,
        color = scheme.surface,
        border = BorderStroke(if (selected) 1.dp else 0.5.dp, borderColor)
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(AppDimensions.IconTileSize).background(scheme.surfaceVariant, AppShapes.Control),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, modifier = Modifier.size(21.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (selected) Box(Modifier.size(6.dp).background(StatusSuccess, CircleShape))
                    Text(title, style = MaterialTheme.typography.titleMedium)
                }
                Text(description, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            if (activeLabel != null) {
                Text(activeLabel, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
        }
    }
}
