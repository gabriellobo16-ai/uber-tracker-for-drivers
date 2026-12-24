package com.ubertracker.drivers.engine

import kotlin.math.min

/** Screen area the HUD may use, in pixels. [left]..[bottom] exclude system bars and camera cutouts. */
data class ScreenArea(
    val width: Int,
    val height: Int,
    val density: Float,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = width,
    val bottom: Int = height,
) {
    val widthDp: Float get() = width / density
    val heightDp: Float get() = height / density

    /** Identifies one display shape, so folded, unfolded and rotated screens each keep their own HUD position. */
    val key: String get() = "${width}x$height"
}

/** Where the HUD goes and how wide it is, on any screen. */
object HudLayout {
    private const val WIDE_DP = 600
    private const val WIDE_HUD_DP = 440
    private const val PHONE_HUD_DP = 400
    private const val SHORT_DP = 480
    private const val EDGE_DP = 8

    fun widthPx(a: ScreenArea): Int {
        val target = if (a.widthDp >= WIDE_DP) WIDE_HUD_DP else PHONE_HUD_DP
        return min((target * a.density).toInt(), a.right - a.left - 2 * edge(a))
    }

    /** A phone held sideways has no room for both the details and an offer. */
    fun isShort(a: ScreenArea): Boolean = a.heightDp < SHORT_DP

    /** Upper center. */
    fun defaultPosition(a: ScreenArea, hudWidth: Int): Pair<Int, Int> =
        (a.left + a.right - hudWidth) / 2 to a.top + edge(a)

    fun clamp(a: ScreenArea, x: Int, y: Int, hudWidth: Int, hudHeight: Int): Pair<Int, Int> {
        val e = edge(a)
        val minX = a.left + e
        val minY = a.top + e
        return x.coerceIn(minX, maxOf(minX, a.right - e - hudWidth)) to
            y.coerceIn(minY, maxOf(minY, a.bottom - e - hudHeight))
    }

    private fun edge(a: ScreenArea) = (EDGE_DP * a.density).toInt()
}
