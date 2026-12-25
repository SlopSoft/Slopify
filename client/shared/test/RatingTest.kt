package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RatingTest {
    @Test
    fun pressingTheSameButtonTwiceClearsTheRating() {
        for (liked in listOf(true, false)) {
            assertEquals(liked, nextRating(null, liked))
            assertEquals(liked, nextRating(!liked, liked))
            assertNull(nextRating(liked, liked))
        }
    }
}
