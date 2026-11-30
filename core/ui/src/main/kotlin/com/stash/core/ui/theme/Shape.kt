package com.stash.core.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** Cards radius scale: compact 4-6dp, controls 8dp, cards 13dp, dialogs/sheets 20dp. */
val StashShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(8.dp),
    large = RoundedCornerShape(13.dp),
    extraLarge = RoundedCornerShape(20.dp),
)
