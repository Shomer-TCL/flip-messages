package com.shomer.messages.util

/** Wall time preserves old receipts and permits normal expiry across reboots.
 * Same-boot elapsed time prevents manual/NTP clock corrections from opening
 * the anti-loop window early. Unknown boot identity uses a process-unique
 * fallback, never assumes two different process uptimes are the same boot. */
internal object AutoReplyClock {
    data class Sample(val wall: Long, val elapsed: Long, val boot: String,
                      val safeElapsed: Long = elapsed)
    data class Stamp(val wall: Long, val elapsed: Long, val boot: String, val source: String) {
        fun encode(): String = "$wall:$elapsed:$boot:$source"
    }
    data class Resolved(val stamp: Stamp?, val persist: Boolean = false)

    private val process = "p" + java.util.UUID.randomUUID().toString()
    private var observedProcessStart: Long? = null
    private val bootFormat = Regex("(?:b[0-9]+|p[0-9a-f-]{36})")
    private val tokenFormat = Regex("[0-9a-f]{64}")
    fun bootToken(bootCount: Int?): String = bootCount?.takeIf { it >= 0 }?.let { "b$it" } ?: process
    @Synchronized
    fun sample(wall: Long, elapsed: Long, bootCount: Int?): Sample {
        val boot = bootToken(bootCount)
        val start = observedProcessStart ?: elapsed.also { observedProcessStart = it }
        return Sample(wall, elapsed, boot,
            if (boot == process) (elapsed - start).coerceAtLeast(0) else elapsed)
    }
    private fun token(source: String?) = source?.takeIf(tokenFormat::matches).orEmpty()

    fun stamp(now: Sample, wall: Long = now.wall, source: String?): Stamp =
        Stamp(wall, now.elapsed, now.boot, token(source))

    fun decode(raw: String?): Stamp? {
        val f = raw?.split(':', limit = 4) ?: return null
        if (f.size != 4 || !bootFormat.matches(f[2]) || (f[3].isNotEmpty() && !tokenFormat.matches(f[3]))) return null
        val wall = f[0].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val elapsed = f[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Stamp(wall, elapsed, f[2], f[3])
    }

    /** A legacy/future receipt has no trustworthy age. Anchor it exactly once
     * to the current boot and wait its complete configured cooldown. Keep the
     * original wall time and source receipt intact so neither dedup nor once
     * quota is reset. Across reboot, establish a new conservative anchor. */
    fun resolve(now: Sample, wall: Long, source: String?, raw: String?): Resolved {
        if (wall <= 0) return Resolved(null)
        val old = decode(raw)?.takeIf { it.wall == wall && it.source == token(source) }
        if (old != null && old.boot == now.boot && old.elapsed <= now.elapsed) return Resolved(old)
        if (wall > now.wall) return Resolved(stamp(now, wall, source), persist = true)
        return Resolved(null)
    }

    fun cooling(now: Sample, wall: Long, stamp: Stamp?, cooldown: Long, minimum: Long): Boolean {
        if (wall <= 0) return false
        if (stamp != null && stamp.wall == wall && stamp.boot == now.boot && stamp.elapsed <= now.elapsed)
            return now.elapsed - stamp.elapsed < cooldown
        // Monotonic evidence cannot cross boots. A clock jump must not permit
        // a new reply immediately after restart, even if wall age looks old.
        if (now.safeElapsed < minimum || wall > now.wall) return true
        return now.wall - wall < cooldown
    }
}
