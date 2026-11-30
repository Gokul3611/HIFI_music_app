package com.stash.core.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.LocalIsDarkTheme
import com.stash.core.ui.theme.StashElevation
import com.stash.core.ui.theme.StashTheme

/**
 * Cards-compliant container surface:
 * - Light mode: crisp white card (`bg-surface`) with `1.dp` shadow and no border.
 * - Dark / AMOLED mode: stepped translucent surface with `1.dp` hairline border.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val extendedColors = StashTheme.extendedColors
    val isDark = LocalIsDarkTheme.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = if (isDark) extendedColors.glassBackground else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        shadowElevation = if (isDark) 0.dp else StashElevation.Card,
        border = if (isDark) BorderStroke(1.dp, extendedColors.glassBorder) else null,
    ) {
        Box(modifier = Modifier.padding(16.dp), content = content)
    }
}
