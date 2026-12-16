package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerSheetTest {
    @Test
    fun slowDragSettlesAtHalfHeightInEitherDirection() {
        assertFalse(shouldExpandPlayer(0.49f, -100f, wasExpanded = false))
        assertTrue(shouldExpandPlayer(0.5f, -100f, wasExpanded = false))
        assertTrue(shouldExpandPlayer(0.51f, 100f, wasExpanded = true))
        assertFalse(shouldExpandPlayer(0.5f, 100f, wasExpanded = true))
    }

    @Test
    fun fastReleaseFollowsTheFinalDirectionRegardlessOfDistance() {
        assertTrue(shouldExpandPlayer(0.15f, -1200f, wasExpanded = false))
        assertFalse(shouldExpandPlayer(0.85f, 1200f, wasExpanded = true))
        assertTrue(shouldExpandPlayer(0.25f, -1200f, wasExpanded = true))
        assertFalse(shouldExpandPlayer(0.75f, 1200f, wasExpanded = false))
    }
}
