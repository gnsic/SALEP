// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.gnsic.salep.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class LicensesTest {
    private fun words(text: String) = text.split(Regex("\\s+")).filter(String::isNotEmpty)

    @Test
    fun noWordIsLost() {
        for (name in LICENSE_FILES) {
            val text = File("../$name").readText()
            assertEquals(name, words(text), paragraphs(text).flatMap(::words))
        }
    }

    @Test
    fun linesAreJoinedExceptInLists() {
        val text = "\nA line - that\n  goes on.\n\n\n- one\n- two,\n  still two\n \nEnd\n"
        assertEquals(listOf("A line - that goes on.", "- one\n- two, still two", "End"), paragraphs(text))
    }
}
