package io.github.ayuemin.voiceauthor

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Direction and vertical-intent rules of the library drawer's swipe recognizer
 * ([classifySwipe]). Pure Kotlin, no Android runtime.
 */
class LibraryDrawerSwipeTest {

    private val slop = 8f

    @Test fun rightwardMovementPastSlopClaimsTheOpeningDrawer() {
        assertEquals(SwipeVerdict.Pending, classifySwipe(2f, 0f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Pending, classifySwipe(slop, 0f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Claim, classifySwipe(slop + 0.1f, 0f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Claim, classifySwipe(30f, 4f, slop, direction = 1f))
    }

    @Test fun leftwardMovementIsNeverClaimedByTheOpeningRecognizer() {
        assertEquals(SwipeVerdict.Abandon, classifySwipe(-slop - 0.1f, 0f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Abandon, classifySwipe(-40f, 2f, slop, direction = 1f))
        // The same rule mirrored for the closing (leftward) recognizer of the sheet.
        assertEquals(SwipeVerdict.Claim, classifySwipe(-slop - 0.1f, 0f, slop, direction = -1f))
        assertEquals(SwipeVerdict.Abandon, classifySwipe(slop + 0.1f, 0f, slop, direction = -1f))
    }

    @Test fun verticalIntentAbandonsBeforeAnythingIsConsumed() {
        assertEquals(SwipeVerdict.Abandon, classifySwipe(0f, slop + 0.1f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Abandon, classifySwipe(3f, -20f, slop, direction = 1f))
        // Vertical must exceed the horizontal movement to win a diagonal.
        assertEquals(SwipeVerdict.Pending, classifySwipe(2f, 5f, slop, direction = 1f))
    }

    @Test fun diagonalBelowSlopStaysPending() {
        // Within the slop the verdict must not claim: taps and small jitter stay untouched.
        assertEquals(SwipeVerdict.Pending, classifySwipe(0f, 0f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Pending, classifySwipe(6f, 6f, slop, direction = 1f))
        assertEquals(SwipeVerdict.Pending, classifySwipe(-6f, 6f, slop, direction = 1f))
    }

    @Test fun verticalWinsAtEqualMagnitudes() {
        // A gesture exactly diagonal with equal components is treated as vertical intent,
        // so an ambiguous drag keeps scrolling instead of yanking the drawer.
        assertEquals(SwipeVerdict.Abandon, classifySwipe(20f, 20f, slop, direction = 1f))
    }
}
