package org.evensteven.phone.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

/** Issue #489 T2: only fixed cause labels and numeric SIP codes may reach the stream. */
class EvenStevenEndReasonTest {

    @Test
    fun causeAloneWhenNoSipCode() {
        assertEquals("local", EvenStevenEndReason.label("local", null))
    }

    @Test
    fun causeAndCodeWhenFinalResponse() {
        assertEquals("remote:486", EvenStevenEndReason.label("remote", 486))
    }

    @Test
    fun codeOutsideSipRangeIsDropped() {
        assertEquals("remote", EvenStevenEndReason.label("remote", 0))
        assertEquals("rejected", EvenStevenEndReason.label("rejected", 700))
        assertEquals("rejected", EvenStevenEndReason.label("rejected", 99))
    }

    @Test
    fun causeIsNormalizedAndWhitelisted() {
        assertEquals("remote", EvenStevenEndReason.label("Remote", null))
        assertEquals("other", EvenStevenEndReason.label("not a label!", null))
        assertEquals("other", EvenStevenEndReason.label("", null))
    }

    @Test
    fun labelsStayShortTokens() {
        val label = EvenStevenEndReason.label("local", 487)
        assertEquals("local:487", label)
        assertEquals(true, label.length <= 24)
    }
}
