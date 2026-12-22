// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.theme

import androidx.compose.ui.unit.dp

/** Shared spatial and component dimension scale across screens and overlays. */
internal object AppDimensions {
    /** Outer horizontal page margin for lists, forms, details, and composer. */
    val PageMargin = 16.dp
    /** Horizontal inset for section headers and standalone hints above cards (16dp + 12dp). */
    val SectionHeaderIndent = 28.dp
    /** Vertical spacing between card groups. */
    val GroupSpacing = 20.dp
    /** Minimum height for standard single-line settings and list rows. */
    val RowMinHeight = 54.dp
    /** Minimum height for compact option rows in sheets and pickers. */
    val CompactRowMinHeight = 48.dp
    /** Minimum height for full-width bottom primary actions. */
    val PrimaryActionMinHeight = 48.dp
    /** Horizontal padding inside bottom sheets. */
    val SheetHorizontalPadding = 20.dp
    /** Touch target for secondary icon buttons (drawer footer, compact headers, row actions). */
    val SecondaryTouchSize = 40.dp
    /** Icon container tile size for cards that frame leading icons. */
    val IconTileSize = 40.dp
    /** Circular step badge diameter in pairing guides. */
    val StepBadgeSize = 24.dp
    /** Uniform switch scale across the entire app. */
    const val SwitchScale = 0.8f
}
