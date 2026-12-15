package org.evensteven.phone.telecom

import org.junit.Assert.assertEquals
import org.junit.Test

class CellularDtmfTest {
    private val events = mutableListOf<String>()
    private val timers = mutableListOf<Runnable>()
    private val dtmf = CellularDtmf<String>(
        play = { call, digit -> events += "$call:$digit" },
        stop = { call -> events += "$call:stop" },
        schedule = { task, delay ->
            assertEquals(180L, delay)
            timers.add(task)
        },
    )

    @Test
    fun oldTimerCannotTruncateNextDigit() {
        dtmf.send("a", '5')
        dtmf.send("a", '6')
        timers.first().run()
        assertEquals(listOf("a:5", "a:stop", "a:6"), events)
        timers.last().run()
        assertEquals(listOf("a:5", "a:stop", "a:6", "a:stop"), events)
    }

    @Test
    fun switchingCallsStopsPreviousToneAndTeardownStopsCurrentToneOnce() {
        dtmf.send("a", '*')
        dtmf.send("b", '#')
        dtmf.disconnected("a")
        dtmf.finish()
        timers.forEach { it.run() }
        assertEquals(listOf("a:*", "a:stop", "b:#", "b:stop"), events)
    }

    @Test
    fun disconnectedCallGetsNoDelayedCommand() {
        dtmf.send("a", '0')
        dtmf.disconnected("a")
        timers.single().run()
        assertEquals(listOf("a:0"), events)
    }

    @Test
    fun disconnectingAnEqualButDistinctCallKeepsTheActiveTimer() {
        val active = String(charArrayOf('a'))
        val other = String(charArrayOf('a'))

        dtmf.send(active, '1')
        dtmf.disconnected(other)
        timers.single().run()

        assertEquals(listOf("a:1", "a:stop"), events)
    }

    @Test
    fun unsupportedDigitDoesNotInterruptTone() {
        dtmf.send("a", '9')
        dtmf.send("a", 'x')
        timers.single().run()
        assertEquals(listOf("a:9", "a:stop"), events)
    }

    @Test
    fun failedSchedulingStopsToneImmediately() {
        val tones = CellularDtmf<String>(
            play = { call, digit -> events += "$call:$digit" },
            stop = { events += "$it:stop" },
            schedule = { _, _ -> false },
        )
        tones.send("a", '1')
        tones.finish()
        assertEquals(listOf("a:1", "a:stop"), events)
    }

    @Test
    fun failedPlayCannotStopANewerToneStartedByTheCallback() {
        lateinit var tones: CellularDtmf<String>
        tones = CellularDtmf(
            play = { call, digit ->
                events += "$call:$digit"
                if (call == "a") {
                    tones.send("b", '2')
                    error("play failed")
                }
            },
            stop = { events += "$it:stop" },
            schedule = { task, _ -> timers.add(task) },
        )

        tones.send("a", '1')
        assertEquals(listOf("a:1", "a:stop", "b:2"), events)
        timers.single().run()
        assertEquals(listOf("a:1", "a:stop", "b:2", "b:stop"), events)
        tones.finish()
        assertEquals(listOf("a:1", "a:stop", "b:2", "b:stop"), events)
    }

    @Test
    fun failedStopDoesNotPreventTheNextToneOrRepeatTheStop() {
        val tones = CellularDtmf<String>(
            play = { call, digit -> events += "$call:$digit" },
            stop = {
                events += "$it:stop"
                error("stop failed")
            },
            schedule = { task, _ -> timers.add(task) },
        )

        tones.send("a", '1')
        tones.send("b", '2')
        assertEquals(listOf("a:1", "a:stop", "b:2"), events)
        assertEquals(2, timers.size)
        timers.first().run()
        assertEquals(listOf("a:1", "a:stop", "b:2"), events)
        timers.last().run()
        assertEquals(listOf("a:1", "a:stop", "b:2", "b:stop"), events)
        tones.finish()
        assertEquals(listOf("a:1", "a:stop", "b:2", "b:stop"), events)
    }

    @Test
    fun oldSchedulingFailureKeepsNewToneAlive() {
        val trace = mutableListOf<String>()
        val scheduled = mutableListOf<Runnable>()
        lateinit var tones: CellularDtmf<String>
        tones = CellularDtmf(
            play = { call, digit ->
                trace += "$call:$digit"
                if (call == "a") tones.send("b", '2')
            },
            stop = { trace += "$it:stop" },
            schedule = { task, _ ->
                if (scheduled.isEmpty()) scheduled.add(task) else false
            }
        )
        tones.send("a", '1')
        assertEquals(listOf("a:1", "a:stop", "b:2"), trace)
        scheduled.single().run()
        assertEquals(listOf("a:1", "a:stop", "b:2", "b:stop"), trace)
        tones.finish()
        assertEquals(listOf("a:1", "a:stop", "b:2", "b:stop"), trace)
    }
}
