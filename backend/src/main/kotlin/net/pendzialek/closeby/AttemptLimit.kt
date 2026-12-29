package net.pendzialek.closeby

/** At most [max] failed attempts within [windowMs], for everybody together: behind the proxy all callers look alike. */
class AttemptLimit(private val max: Int, private val windowMs: Long, private val now: () -> Long) {
    private val failures = ArrayDeque<Long>()

    /** Runs [check] unless the limit is reached (then null); a false result counts as a failure. */
    @Synchronized
    fun attempt(check: () -> Boolean): Boolean? {
        while (failures.isNotEmpty() && failures.first() <= now() - windowMs) failures.removeFirst()
        if (failures.size >= max) return null
        return check().also { if (!it) failures.addLast(now()) }
    }
}
