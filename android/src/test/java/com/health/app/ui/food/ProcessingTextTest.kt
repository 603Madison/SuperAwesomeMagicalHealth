package com.health.app.ui.food

import com.health.api.Processing
import com.health.api.ProcessedShare
import com.health.api.ProcessingFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProcessingTextTest {
    @Test
    fun theShareSaysHowMuchCouldBeTold() {
        val share = ProcessedShare(calories = 1000.0, knownCalories = 800.0, ultraCalories = 200.0, guessedCalories = 0.0)
        assertEquals(25, ProcessingText.percent(share))
        assertEquals("25% of the 80% of calories that could be told", ProcessingText.share(share))
        assertEquals("Today, 50% of calories came from ultra-processed foods.", ProcessingText.day(ProcessedShare(400.0, 400.0, 200.0, 0.0)))
        assertEquals(
            "Today, 50% of calories came from ultra-processed foods. Some are a best guess from the food's name.",
            ProcessingText.day(ProcessedShare(400.0, 400.0, 200.0, 100.0)),
        )
    }

    @Test
    fun nothingIsSaidWhenNothingCouldBeTold() {
        assertNull(ProcessingText.share(ProcessedShare(500.0, 0.0, 0.0, 0.0)))
        assertNull(ProcessingText.share(null))
        assertNull(ProcessingText.note(null, null))
    }

    @Test
    fun notesAreShort() {
        assertEquals("Ultra-processed (from its ingredients)", ProcessingText.note(Processing.ULTRA_PROCESSED, ProcessingFrom.INGREDIENTS))
        assertEquals("Processed", ProcessingText.note(Processing.PROCESSED, ProcessingFrom.YOU))
    }
}
