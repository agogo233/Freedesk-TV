package com.freedesk.tv

import kotlin.math.min

/** Compact TV canvas; changes application layout only, never the device's display settings. */
internal fun televisionLayoutDensity(widthPx: Int, heightPx: Int, systemDensity: Float, compact: Boolean): Float {
    require(widthPx > 0 && heightPx > 0 && systemDensity.isFinite() && systemDensity > 0)
    return if (compact) min(widthPx / 1280f, heightPx / 720f).coerceAtLeast(0.5f) else systemDensity
}

/**
 * 跨设备自适应布局密度：
 * - 电视、无触控投影仪或短边 >= 540dp 的平板均以 1280x720(横) / 720x1280(竖) 为基准等比缩放；
 * - 手机等小屏触控设备以 960x540(横) / 540x960(竖) 为基准，兼顾完整显示与舒适触控点击面积。
 */
internal fun adaptiveLayoutDensity(
    widthPx: Int,
    heightPx: Int,
    systemDensity: Float,
    compact: Boolean,
    television: Boolean,
    hasTouchscreen: Boolean,
): Float {
    require(widthPx > 0 && heightPx > 0 && systemDensity.isFinite() && systemDensity > 0f)
    if (!compact) return systemDensity
    val shortSideDp = min(widthPx, heightPx) / systemDensity
    val largeDisplay = television || !hasTouchscreen || shortSideDp >= 540f
    val landscape = widthPx >= heightPx
    val (baseWidth, baseHeight) = when {
        largeDisplay && landscape -> 1280f to 720f
        largeDisplay -> 720f to 1280f
        landscape -> 960f to 540f
        else -> 540f to 960f
    }
    return min(widthPx / baseWidth, heightPx / baseHeight).coerceAtLeast(0.5f)
}

internal const val DENSE_POSTER_MIN_WIDTH = 128f
internal const val DENSE_POSTER_GRID_VERTICAL_PADDING = 8f
internal const val DENSE_POSTER_GRID_GAP = 12f

internal const val HOME_POSTER_SIDE_PADDING = 8f
internal const val HOME_POSTER_GAP = 12f

internal fun homePosterWidth(viewportWidth: Int, sidePadding: Int, gap: Int, minWidth: Int): Int {
    val contentWidth = (viewportWidth - 2 * sidePadding).coerceAtLeast(1)
    val columns = ((contentWidth + gap) / (minWidth + gap)).coerceIn(1, 7)
    return (contentWidth - (columns - 1) * gap) / columns
}

/** Prefer two complete rows while retaining a readable card on short viewports. */
internal fun densePosterMaxWidth(viewportHeight: Float): Float {
    val rowHeight = (viewportHeight - 2 * DENSE_POSTER_GRID_VERTICAL_PADDING - DENSE_POSTER_GRID_GAP) / 2f
    // Leave room for the title, metadata and vertical padding at the compact TV font scale.
    return (12f + (rowHeight - 48f) * 2f / 3f).coerceAtLeast(DENSE_POSTER_MIN_WIDTH)
}
