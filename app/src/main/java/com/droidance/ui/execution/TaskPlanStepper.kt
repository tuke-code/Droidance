// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.execution

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droidance.R
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AccentBlue
import com.droidance.ui.theme.LocalAppMotionEnabled
import com.droidance.ui.theme.StatusSuccess

/** The last published checklist stays available in history, with no live indicator. */
@Composable
internal fun TaskPlanStepper(
    steps: List<TaskPlanStepUiState>,
    animateActive: Boolean,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val rail = colors.onSurface.copy(alpha = 0.15f)
    Column(modifier.fillMaxWidth().testTag("execution-plan-stepper")) {
        steps.forEachIndexed { index, step ->
            val active = step.status == TaskPlanStepStatus.IN_PROGRESS
            val last = index == steps.lastIndex
            val description = stringResource(when (step.status) {
                TaskPlanStepStatus.PENDING -> R.string.execution_step_pending
                TaskPlanStepStatus.IN_PROGRESS -> if (animateActive) R.string.execution_step_active
                    else R.string.execution_step_last_active
                TaskPlanStepStatus.DONE -> R.string.execution_step_done
                TaskPlanStepStatus.FAILED -> R.string.execution_step_failed
            })
            Row(
                Modifier.fillMaxWidth().testTag("execution-plan-step")
                    .semantics(mergeDescendants = true) { stateDescription = description }
                    .drawBehind {
                        val x = 8.dp.toPx()
                        val y = 12.dp.toPx()
                        val gap = 10.dp.toPx()
                        if (index > 0) drawLine(rail, Offset(x, 0f), Offset(x, y - gap), 1.dp.toPx())
                        if (!last) drawLine(rail, Offset(x, y + gap), Offset(x, size.height), 1.dp.toPx())
                    }
            ) {
                Box(Modifier.padding(top = 4.dp).size(16.dp).clearAndSetSemantics {},
                    contentAlignment = Alignment.Center) {
                    when (step.status) {
                        TaskPlanStepStatus.DONE -> Icon(
                            DroidanceIcons.Check, contentDescription = null, tint = Color.White,
                            modifier = Modifier.background(StatusSuccess, CircleShape).padding(2.dp)
                        )
                        TaskPlanStepStatus.FAILED -> Icon(
                            DroidanceIcons.Close, contentDescription = null, tint = colors.error,
                            modifier = Modifier.background(colors.errorContainer, CircleShape).padding(2.dp)
                        )
                        TaskPlanStepStatus.PENDING ->
                            Box(Modifier.size(14.dp).border(1.dp, colors.outline, CircleShape))
                        TaskPlanStepStatus.IN_PROGRESS -> {
                            if (animateActive && LocalAppMotionEnabled.current) {
                                CircularProgressIndicator(Modifier.size(15.dp), color = colors.onSurface, strokeWidth = 2.dp)
                            } else {
                                Box(Modifier.size(14.dp).border(1.dp, colors.onSurface, CircleShape))
                                Box(Modifier.size(6.dp).background(colors.onSurface, CircleShape))
                            }
                        }
                    }
                }
                Text(
                    step.title,
                    modifier = Modifier.weight(1f).padding(start = 10.dp, top = 3.dp, bottom = if (last) 3.dp else 10.dp),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    color = when (step.status) {
                        TaskPlanStepStatus.IN_PROGRESS -> colors.onSurface
                        TaskPlanStepStatus.FAILED -> colors.error
                        else -> colors.onSurfaceVariant
                    }
                )
            }
        }
    }
}
