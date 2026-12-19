package org.evensteven.remotecontrol

/**
 * Distinct-value gate for user-shown text (issue #489): a text surface emits
 * only when its displayed value actually changes, keyed per surface. Timer
 * digits change every second, so callers key the timer separately (or exclude
 * it) instead of flooding the stream.
 *
 * Not thread-safe by itself; the Android emitter guards it with a lock.
 */
class EvenStevenTextDeduper {

    private val lastByKey = HashMap<String, String>()

    /** Returns true (and remembers [value]) only when [value] differs from the last one for [key]. */
    fun shouldEmit(key: String, value: String): Boolean {
        if (lastByKey[key] == value) return false
        lastByKey[key] = value
        return true
    }

    fun reset(key: String) {
        lastByKey.remove(key)
    }

    fun resetAll() {
        lastByKey.clear()
    }
}
