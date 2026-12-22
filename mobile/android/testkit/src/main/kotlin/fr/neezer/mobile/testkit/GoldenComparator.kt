package fr.neezer.mobile.testkit

import com.dropbox.differ.Image
import com.dropbox.differ.ImageComparator
import com.dropbox.differ.Mask
import com.dropbox.differ.SimpleImageComparator

/**
 * What makes a golden different, in two questions:
 *
 *  * **did a mark change?** At most [MAX_CHANGED_PIXELS] pixels may be further than
 *    ±6 levels (0.04) from the golden, whatever the size of the image and with no
 *    shift. A share of the image (0.001 is 1 152 px of 720 × 1 600) with a 2 px shift
 *    let whole words through: « échec(s) » is 256 px, « 1 » is 82, and a tab bar
 *    whose labels had changed weight (2 855 px) passed for months;
 *  * **did a surface change its tint?** The older rule, kept for that: more than
 *    0.1 % of the image off by more than ±1 level.
 *
 * MEASURED 2026-12-22 on 18 goldens recorded in another environment: the edges of the
 * cards move by ±3 levels (0.0204) on up to 8 991 px, and nothing else does.
 */
object GoldenComparator : ImageComparator {
    const val MAX_CHANGED_PIXELS = 16

    private const val MAX_TINTED_SHARE = 0.001f
    private val marks = SimpleImageComparator(maxDistance = 0.04f)
    private val tint = SimpleImageComparator(maxDistance = 0.007f, hShift = 2, vShift = 2)

    override fun compare(left: Image, right: Image, mask: Mask?): ImageComparator.ComparisonResult {
        val marked = marks.compare(left, right, mask)
        if (marked.pixelDifferences > MAX_CHANGED_PIXELS) return marked
        val tinted = tint.compare(left, right, mask)
        return if (tinted.pixelDifferences > tinted.pixelCount * MAX_TINTED_SHARE) tinted else marked
    }
}
