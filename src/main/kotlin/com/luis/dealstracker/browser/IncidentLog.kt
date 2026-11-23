package com.luis.dealstracker.browser

/** The kinds of trouble a [BrowserWorker] reports. */
enum class IncidentKind {
    /** The browser will not start. */
    LAUNCH,

    /** The site wants a person in the window. */
    HUMAN,

    /** The browser keeps crashing or being closed. */
    UNSTABLE,

    /** Jobs keep failing while the browser is fine. */
    JOBS,

    /** A step froze and even killing the browser did not free it. */
    STUCK,
}

/**
 * Decides when an incident is worth a message, so an outage is announced once rather than once a minute.
 *
 * [raise] says yes the first time an incident opens and again every [reminderMillis] while it stays open.
 * [resolve] closes it and returns how long it lasted, so a "running again" message follows each announced
 * incident. An incident that was never raised has nothing to resolve.
 */
class IncidentLog(private val reminderMillis: Long, private val clock: () -> Long) {
    private class Open(val since: Long, var lastAlert: Long)

    private val open = LinkedHashMap<IncidentKind, Open>()

    /** Records the incident. True when a message should go out now. */
    fun raise(kind: IncidentKind, @Suppress("UNUSED_PARAMETER") detail: String): Boolean {
        val now = clock()
        val current = open[kind]
        if (current == null) {
            open[kind] = Open(now, now)
            return true
        }
        if (now - current.lastAlert >= reminderMillis) {
            current.lastAlert = now
            return true
        }
        return false
    }

    /** Closes the incident. Its duration in ms when it was open, null when it was not. */
    fun resolve(kind: IncidentKind): Long? = open.remove(kind)?.let { clock() - it.since }

    fun open(): Set<IncidentKind> = open.keys.toSet()
}
