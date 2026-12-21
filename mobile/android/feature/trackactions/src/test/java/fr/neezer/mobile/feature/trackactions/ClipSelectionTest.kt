package fr.neezer.mobile.feature.trackactions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * « Extrait »'s geometry (`ShareSheet.svelte`, ported): every drag leaves a clip
 * between [MIN_CLIP] and [CLIP_MAX] inside the file, capped on the edge NOT
 * dragged; a zoom keeps the time under the fingers in place.
 */
class ClipSelectionTest {

    private val hour = ClipSelection(duration = 3600.0, start = 100.0, end = 130.0)

    @Test
    fun theDefaultIsThirtySecondsAroundThePlayheadInsideTheFile() {
        assertEquals(ClipSelection(181.0, 0.0, 30.0), ClipSelection.initial(181.0, null))
        assertEquals(ClipSelection(181.0, 85.0, 115.0), ClipSelection.initial(181.0, 100.0))
        assertEquals("near the end it slides back", ClipSelection(181.0, 151.0, 181.0), ClipSelection.initial(181.0, 180.0))
        assertEquals("a 12 s file is all of it", ClipSelection(12.0, 0.0, 12.0), ClipSelection.initial(12.0, 6.0))
    }

    @Test
    fun anEdgeNeverCrossesTheOtherNorLeavesTheFile() {
        assertEquals(129.0, hour.withStart(200.0).start, 1e-9)
        assertEquals(0.0, hour.withStart(-5.0).start, 1e-9)
        assertEquals(101.0, hour.withEnd(50.0).end, 1e-9)
        assertEquals("an end past the file", 3600.0, ClipSelection(3600.0, 3500.0, 3510.0).withEnd(4000.0).end, 1e-9)
    }

    @Test
    fun tenMinutesIsTheLongestClipAnchoredOnTheEdgeNotDragged() {
        val longEnd = hour.withEnd(2000.0)
        assertEquals(100.0, longEnd.start, 1e-9)
        assertEquals(700.0, longEnd.end, 1e-9)
        val longStart = ClipSelection(3600.0, 1000.0, 1030.0).withStart(0.0)
        assertEquals(1030.0, longStart.end, 1e-9)
        assertEquals(430.0, longStart.start, 1e-9)
        val drawn = hour.drawn(50.0, 1500.0)
        assertEquals(CLIP_MAX, drawn.length, 1e-9)
        assertEquals(50.0, drawn.start, 1e-9)
    }

    /** « Fichier complet » has no clip: a drag moves the zoomed window, and the clip stays. */
    @Test
    fun aPanMovesTheWindowOnlyAndStopsAtTheEnds() {
        val zoomed = hour.zoomed(4.0, anchorT = 1800.0, anchorFraction = 0.5)
        val panned = zoomed.panned(zoomed.viewStart, 100.0)
        assertEquals("right shows what is before", zoomed.viewStart - 100.0, panned.viewStart, 1e-9)
        assertEquals(100.0, panned.start, 1e-9)
        assertEquals(130.0, panned.end, 1e-9)
        assertEquals(0.0, zoomed.panned(zoomed.viewStart, 9_999.0).viewStart, 1e-9)
        assertEquals("not zoomed, nothing moves", 0.0, hour.panned(0.0, -500.0).viewStart, 1e-9)
    }

    @Test
    fun aSlideKeepsTheLengthAndStopsAtTheEnds() {
        val moved = hour.slid(100.0, 130.0, 20.0)
        assertEquals(120.0, moved.start, 1e-9)
        assertEquals(30.0, moved.length, 1e-9)
        assertEquals(0.0, hour.slid(100.0, 130.0, -500.0).start, 1e-9)
        assertEquals(3600.0, hour.slid(100.0, 130.0, 9000.0).end, 1e-9)
    }

    @Test
    fun aDrawnClipIsAtLeastASecondInEitherDirection() {
        val tiny = hour.drawn(500.0, 500.2)
        assertEquals(500.0, tiny.start, 1e-9)
        assertEquals(501.0, tiny.end, 1e-9)
        val back = hour.drawn(500.0, 499.9)
        assertEquals(499.0, back.start, 1e-9)
        assertEquals(500.0, back.end, 1e-9)
    }

    @Test
    fun aGrabTakesTheNearestEdgeWithinTheSlopElseInsideOrNew() {
        assertEquals(ClipSelection.Grab.Start, hour.grab(101.0, 2.0))
        assertEquals(ClipSelection.Grab.End, hour.grab(129.5, 2.0))
        assertEquals(ClipSelection.Grab.Move, hour.grab(115.0, 2.0))
        assertEquals(ClipSelection.Grab.Create, hour.grab(400.0, 2.0))
    }

    @Test
    fun aZoomKeepsTheAnchoredTimeUnderTheFingers() {
        val zoomed = hour.zoomed(10.0, anchorT = 1800.0, anchorFraction = 0.5)
        assertEquals(360.0, zoomed.visSpan, 1e-9)
        assertEquals(0.5, zoomed.fraction(1800.0), 1e-9)
        assertEquals("the deepest zoom shows 3 s", MIN_WINDOW, hour.zoomed(1e9).visSpan, 1e-9)
        assertFalse(hour.zoomed(1e9).canZoomIn)
        assertFalse(hour.canZoomOut)
        assertTrue(hour.canZoomIn)
        assertEquals("the view never leaves the file", 0.0, hour.zoomed(10.0, 0.0, 0.9).viewStart, 1e-9)
    }

    @Test
    fun fittingShowsTheClipOnSeventyPercentOfTheTimeline() {
        val fitted = hour.fitted()
        assertEquals(42.0, fitted.visSpan, 1e-6)
        assertEquals(0.5, fitted.fraction((hour.start + hour.end) / 2), 1e-6)
        val centred = fitted.centred(0.5)
        assertEquals(0.5, centred.fraction(1800.0), 1e-6)
    }

    @Test
    fun theRulerTheEnvelopeAndTheTag() {
        assertEquals(5, rulerStep(3.2))
        assertEquals(600, rulerStep(420.0))
        assertEquals(7200, rulerStep(5000.0))
        val peaks = listOf(0.1f, 0.9f, 0.2f, 0.3f)
        assertEquals("a wide bar keeps the loudest peak", 0.9f, peakOver(peaks, 4.0, 0.0, 3.0), 1e-6f)
        assertEquals("1m02s", clipLabel(62.4))
        assertEquals("1h02m03s", clipLabel(3723.0))
    }
}
