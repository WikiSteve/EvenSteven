package org.evensteven.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class CallLogMigrationTest {
    @Test fun originalSchemaHasNoImplicitUpgrade() {
        migrateCallLog(1, 1) { error("Unexpected SQL") }
        val failure = assertThrows(IllegalStateException::class.java) {
            migrateCallLog(1, 2) { throw AssertionError("Unexpected SQL") }
        }
        assertEquals("Missing call log migration from 1 to 2", failure.message)
    }

    @Test fun unsupportedDirectionsNeverExecuteSql() {
        for ((from, to) in listOf(2 to 1, 0 to 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                migrateCallLog(from, to) { throw AssertionError("Unexpected SQL") }
            }
        }
    }

    @Test fun missingOrEmptyStepRejectsEntireChainBeforeFirstWrite() {
        val first = mapOf(1 to listOf("first"))
        for (steps in listOf(first, first + (2 to emptyList<String>()))) {
            assertThrows(IllegalStateException::class.java) {
                migrateCallLog(1, 3, steps) { throw AssertionError("Unexpected SQL") }
            }
        }
    }

    @Test fun runsOnlyRequestedStepsInVersionOrder() {
        val steps = mapOf(3 to listOf("c"), 2 to listOf("a", "b"), 1 to listOf("old"))
        val seen = mutableListOf<String>()
        migrateCallLog(2, 4, steps) { seen.add(it) }
        assertEquals(listOf("a", "b", "c"), seen)
    }

    @Test fun statementFailureEscapesToTransactionOwner() {
        val failure = IllegalStateException("write failed")
        val seen = mutableListOf<String>()
        val thrown = assertThrows(IllegalStateException::class.java) {
            migrateCallLog(1, 2, mapOf(1 to listOf("a", "b", "c"))) {
                seen.add(it)
                if (it == "b") throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(listOf("a", "b"), seen)
    }
}
