// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NumbersTest {
    @Test
    fun numbersAreWrittenWithoutWhatIsNotNeeded() {
        val written = mapOf(
            0L to "0", 100L to "1", 12_050L to "120.5", -4_005L to "\u221240.05", 7L to "0.07", -7L to "\u22120.07",
            -72_000L to "\u2212720", 1_000_000L to "10000",
        )
        for ((number, text) in written) assertEquals(text, numberText(number))
    }

    @Test
    fun whatIsWrittenIsReadAgain() {
        for (number in listOf(0L, 1, -1, 10, -99, 12_345, -1_638_400, Long.MAX_VALUE / 1_000_000)) {
            assertEquals(number, readNumber(numberText(number)))
        }
    }

    @Test
    fun peopleWriteNumbersInManyWays() {
        for (text in listOf("-40.5", "\u221240,5", " -40.50 ", "-040.5")) assertEquals(text, -4_050L, readNumber(text))
        assertEquals(50L, readNumber(".5"))
        assertEquals(500L, readNumber("5."))
        assertEquals("the third digit is rounded", listOf(13L, -13L, 12L), listOf("0.125", "-0.125", "0.1249").map(::readNumber))
    }

    @Test
    fun anythingElseIsNoNumber() {
        for (text in listOf("", "-", ".", "1.2.3", "1,2.3", "1-2", "five", "99999999999999999999")) assertNull(text, readNumber(text))
    }
}
