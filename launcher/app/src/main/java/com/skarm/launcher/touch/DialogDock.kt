package com.skarm.launcher.touch

/** A rectangle in overlay coordinates, kept free of android.graphics so it runs in plain unit tests. */
class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun intersects(o: Box): Boolean = left < o.right && o.left < right && top < o.bottom && o.top < bottom

    fun inflated(by: Float) = Box(left - by, top - by, right + by, bottom + by)

    fun overlapArea(o: Box): Float {
        val w = minOf(right, o.right) - maxOf(left, o.left)
        val h = minOf(bottom, o.bottom) - maxOf(top, o.top)
        return if (w > 0f && h > 0f) w * h else 0f
    }
}

/**
 * Where the selected control's small dialog goes: the middle of the screen, or the nearest spot to it that clears the
 * selected control ([avoid]) and the [reserved] areas (the tab strip, the standalone editor's Done button), [gap] away
 * from each and [margin] in from the screen edges. If nothing is clear (a huge dialog on a small screen) it takes the
 * spot that covers the least.
 */
object DialogDock {
    fun place(
        screenW: Float,
        screenH: Float,
        dialogW: Float,
        dialogH: Float,
        avoid: Box?,
        reserved: List<Box>,
        margin: Float,
        gap: Float,
    ): Pair<Float, Float> {
        val obstacles = reserved.map { it.inflated(gap) } + listOfNotNull(avoid?.inflated(gap))
        val maxX = maxOf(margin, screenW - dialogW - margin)
        val maxY = maxOf(margin, screenH - dialogH - margin)
        val homeX = ((screenW - dialogW) / 2f).coerceIn(margin, maxX)
        val homeY = ((screenH - dialogH) / 2f).coerceIn(margin, maxY)

        // The middle, and the spots flush against each obstacle's four sides.
        val xs = (listOf(homeX) + obstacles.flatMap { listOf(it.left - dialogW, it.right) }).map { it.coerceIn(margin, maxX) }
        val ys = (listOf(homeY) + obstacles.flatMap { listOf(it.top - dialogH, it.bottom) }).map { it.coerceIn(margin, maxY) }

        var best = homeX to homeY
        var bestCover = Float.MAX_VALUE
        var bestDistance = Float.MAX_VALUE
        for (x in xs) {
            for (y in ys) {
                val box = Box(x, y, x + dialogW, y + dialogH)
                val cover = obstacles.sumOf { box.overlapArea(it).toDouble() }.toFloat()
                val dx = x - homeX
                val dy = y - homeY
                val distance = dx * dx + dy * dy
                if (cover < bestCover || (cover == bestCover && distance < bestDistance)) {
                    best = x to y
                    bestCover = cover
                    bestDistance = distance
                }
            }
        }
        return best
    }
}
