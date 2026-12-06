package com.bigmoe.onedge.ui.common

import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.bigmoe.onedge.core.t

/**
 * A tooltip for a control: shown on mouse hover or a long press. Every new control gets one (CLAUDE.md).
 * The tooltip is not focusable and keeps a gap to the control: a focusable popup over the pointer took the hover
 * away from the control, so the tooltip went on and off while the mouse rested on it.
 */
@Composable
fun Tip(text: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(spacingBetweenTooltipAndAnchor = 12.dp),
        tooltip = { PlainTooltip { Text(t(text)) } },
        state = rememberTooltipState(isPersistent = false),
        focusable = false,
        content = content
    )
}
