package org.mlm.mages.ui.components.nav

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

/** The device's physical screen corner radius, or [fallback] when unknown. */
@Composable
internal expect fun deviceCornerRadius(fallback: Dp): Dp