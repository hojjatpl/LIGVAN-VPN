package ir.hojjat.aethervpn.ui.home

/**
 * HA-13..HA-16: one source of truth for Home geometry.
 *
 * Pure dp arithmetic (no Compose/Android types) so the invariants
 * can be unit-checked on a plain JVM. The approved portrait phone
 * layout is preserved exactly: at 393x852 seam=281dp (33%),
 * hero=341dp (40%), power=108dp, content top pad=74dp.
 *
 * Width now matters (content cap, dome cap, narrow power cap),
 * tall phones distribute their extra height into gaps and a
 * slightly larger power button instead of one empty block, short
 * phones compress the seam so the speed cards clear the dock (or
 * scroll with a fade when even the minimum seam cannot fit), and
 * wide landscape gets its own two-pane arrangement.
 */
internal data class HomeGeometrySpec(
    val landscape: Boolean,
    val seamY: Float,
    val heroHeight: Float,
    val powerSize: Float,
    val contentMaxWidth: Float,
    /** Padding from the seam to the status block (power/2 + gap). */
    val contentTopPad: Float,
    val statusGap: Float,
    val speedGap: Float,
    val domeMaxRadius: Float,
    val compact: Boolean,
)

internal fun homeGeometrySpec(widthDp: Float, heightDp: Float): HomeGeometrySpec {
    val w = widthDp.coerceAtLeast(240f)
    val h = heightDp.coerceAtLeast(320f)
    val landscape = w > h && w >= 640f

    var power = when {
        landscape -> 92f
        h < 560f -> 92f
        h < 640f -> 100f
        h >= 900f -> 116f
        else -> 108f
    }
    if (w < 330f) power = minOf(power, 100f)

    val contentMaxWidth = minOf(w, 560f)
    val domeMaxRadius = minOf(minOf(w, 560f) * 0.46f, 232f)

    if (landscape) {
        // Power sits in the hero pane, centred a little below the
        // middle; the sheet pane scrolls independently.
        return HomeGeometrySpec(
            landscape = true,
            seamY = h * 0.55f,
            heroHeight = h,
            powerSize = power,
            contentMaxWidth = contentMaxWidth,
            contentTopPad = 32f,
            statusGap = 16f,
            speedGap = 14f,
            domeMaxRadius = domeMaxRadius,
            compact = true,
        )
    }

    // HA-14: only genuinely tall phones grow; a normal phone
    // (<=880dp) keeps the approved spacing untouched.
    val tallExtra = (h - 880f).coerceIn(0f, 60f) * 0.55f
    // HA-20: the helper reserves two lines, so the visible gap
    // below it is smaller than the old 26dp spacer; total rhythm
    // stays close to the approved layout and never jumps.
    val statusGap = (16f + tallExtra * 0.7f).coerceAtMost(32f)
    val speedGap = (14f + tallExtra * 0.35f).coerceAtMost(24f)
    val contentTopPad = power / 2f +
        (if (h < 640f) 16f else 20f) + tallExtra * 0.35f

    val seamIdeal = h * 0.33f
    // Power top must clear the TopBar (~104dp incl. status bar).
    val seamMin = 104f + power / 2f
    // HA-15: seam low enough that status + location + speed end
    // above the dock (dock reserve 104dp). Status block estimate
    // includes the two-line helper reserve.
    val belowSeam = contentTopPad + 70f + statusGap + 72f +
        speedGap + 112f
    val seamFit = h - 104f - belowSeam
    val seam = maxOf(seamMin, minOf(seamIdeal, maxOf(seamFit, seamMin)))
    val hero = seam + (h * 0.07f).coerceIn(24f, 64f)

    return HomeGeometrySpec(
        landscape = false,
        seamY = seam,
        heroHeight = hero,
        powerSize = power,
        contentMaxWidth = contentMaxWidth,
        contentTopPad = contentTopPad,
        statusGap = statusGap,
        speedGap = speedGap,
        domeMaxRadius = domeMaxRadius,
        compact = h < 700f,
    )
}
