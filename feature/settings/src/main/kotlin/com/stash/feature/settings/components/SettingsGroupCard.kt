package com.stash.feature.settings.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.LocalIsDarkTheme
import com.stash.core.ui.theme.StashElevation
import com.stash.core.ui.theme.StashTheme

/**
 * Cards-compliant settings group container:
 * - Light mode: crisp white card with `1.dp` shadow and no border, full-bleed `1.dp` dividers.
 * - Dark / AMOLED mode: stepped translucent surface with `1.dp` hairline border.
 */
@Composable
fun SettingsGroupCard(
    modifier: Modifier = Modifier,
    rows: List<@Composable () -> Unit>,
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
        Column(modifier = Modifier.fillMaxWidth()) {
            rows.forEachIndexed { i, row ->
                if (i > 0) {
                    HorizontalDivider(color = settingsDivider, thickness = 1.dp)
                }
                row()
            }
        }
    }
}
