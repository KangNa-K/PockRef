package com.pockref.app.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Design tokens for chrome / floating UI elements.
 *
 * Single source of truth for insets, corner radius, surface
 * alpha, and tonal elevation. Tweaks here propagate to every
 * floating surface (top toolbar, bottom-left minimap, bottom-
 * right auto-layout FAB) so the layout grid stays consistent
 * without grep'ing magic numbers across three files.
 *
 * Conventions used by every chrome element:
 *   - EdgeInset: 16dp from the nearest window edge (top,
 *     bottom, leading, trailing all the same)
 *   - ChromeBorderWidth: 1dp — sub-1dp tonalElevation panels
 *     (minimap) get a hairline border so they still read as
 *     a discrete surface on light backgrounds
 *   - Visual hierarchy: FAB > Toolbar > Minimap, in 6dp / 3dp /
 *     1dp tiers so the most-tappable element pops the most
 */
object Dimens {
    val SettingsWindowMaxWidth = 760.dp
    val SettingsContentMaxWidth = 560.dp
    val SettingsNavigationWidth = 120.dp
    val SettingsContentInset = 16.dp
    const val SettingsWindowHeightFraction = 0.84f

    /** All floating elements get exactly this from the nearest edge. */
    val EdgeInset = 16.dp

    val CornerInset = 20.dp
    val TopToolbarHeight = 56.dp
    val BottomPanelChromeSize = 56.dp

    /**
     * M3 minimum interactive component size. Mirrors
     * [androidx.compose.material3.minimumInteractiveComponentSize]'s
     * default of 48dp (WCAG 2.5.5 Level AAA target size). Applied
     * via that Modifier on IconButton sites where the visual icon
     * is smaller than 48dp (e.g. 28dp / 36dp IconButton in the
     * recent-files list and top toolbar) so the hit area stays at
     * 48dp without inflating the visible icon size.
     */
    val MinTouchTarget = 48.dp

    /** Corner radius for every chrome surface (toolbar, minimap, FAB). M3 medium shape. */
    val ChromeCornerRadius = 18.dp
    val PanelCornerRadius = 18.dp
    val ButtonCornerRadius = 12.dp
    val CanvasSidePanelWidth = 336.dp
    val ChromeGroupGap = 4.dp
    val ChromeSectionGap = 8.dp
    val ToolbarIcon = 24.dp
    val GridGap = 16.dp
    val TabletCoverMin = 176.dp
    val CompactCoverMin = 136.dp

    /** Surface alpha for "frosted glass" floating chrome. */
    const val ChromeSurfaceAlpha = 0.72f

    /** Hairline border for low-elevation panels. */
    val ChromeBorderWidth = 1.dp

    // Visual hierarchy via Material 3 tonalElevation. FAB is the
    // most tappable thing on screen, so it gets the most elevation.
    val FabElevation = 6.dp
    val ToolbarElevation = 1.dp
    val MinimapElevation = 1.dp

    /**
     * Sheet chrome tokens — shared by [BottomSheetPanel] and any
     * caller that wants to MATCH the M3 "large component bottom
     * sheet" visual contract without going through M3's
     * [androidx.compose.material3.ModalBottomSheet] (which is a
     * modal Dialog window and intercepts ALL outside touches via
     * its built-in scrim — fatal for use cases where the canvas
     * underneath must remain interactive while the sheet is up,
     * e.g. [SelectionBottomSheet] for "tool panel over a live
     * canvas" and the [CropOverlay] toolbar that sits beneath the
     * draggable floating crop layer).
     *
     * Values mirror the M3 spec for large component bottom sheets:
     *   - 560dp max width on tablets so the sheet doesn't
     *     stretch to full landscape screen width (~1750dp on
     *     SM-X810); centered horizontally inside the parent Box
     *   - 32×4dp pill handle at the top centre, 10dp vertical
     *     padding above the sheet content
     *   - 0dp tonalElevation — M3 sheet default (a flat solid
     *     surface, no tonal tint over the canvas image)
     */
    val SheetCornerRadius = 24.dp
    val SheetMaxWidth = 560.dp
    val SheetHandleWidth = 32.dp
    val SheetHandleHeight = 4.dp

    const val PillCornerRadius = 999
    val DialogCornerRadius = 24.dp
    val CardCornerRadius = 16.dp
    val ChipCornerRadius = ButtonCornerRadius
}
