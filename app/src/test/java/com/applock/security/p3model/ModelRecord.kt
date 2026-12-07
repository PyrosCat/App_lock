package com.applock.security.p3model

/** A boot-ID result of the platform boundary: a known ID, or UNKNOWN for a read that failed (D5 point 4). */
sealed interface BootId {
    data class Known(val id: String) : BootId

    data object Unknown : BootId
}

/** The wall deadline, the elapsed deadline E, and the boot ID B of one lock creation (D5 point 3). */
data class Deadline(val wallUntil: Long, val elapsedUntil: Long, val bootId: BootId)

/** The complete lockout record of D5 point 3. A null [deadline] stands for NONE in all three clock keys. */
data class LockoutRecord(val count: Int, val deadline: Deadline? = null)

/** The fixed 1.0.0 policy of section 1.5 of the step 2 designs: threshold 5, cap 11, 30 s doubled up to 30 min. */
object Policy {
    const val THRESHOLD = 5
    const val CAP = 11
    const val BASE_MS = 30_000L
    const val MAX_MS = 30 * 60_000L

    /** The lock duration d of a count at or above the threshold. */
    fun duration(count: Int): Long {
        var duration = BASE_MS
        repeat((count - THRESHOLD).coerceAtLeast(0)) { duration = minOf(duration * 2, MAX_MS) }
        return duration
    }

    /**
     * The deadline of a record with [count] at the anchor [wallMs] and [elapsedMs]. Null below the threshold. An
     * addition that overflows throws (D5 point 3).
     */
    fun deadline(count: Int, wallMs: Long, elapsedMs: Long, bootId: BootId): Deadline? {
        if (count < THRESHOLD) return null
        val duration = duration(count)
        return Deadline(Math.addExact(wallMs, duration), Math.addExact(elapsedMs, duration), bootId)
    }

    /** Whether the lock of [count] that ends at [deadline] starts after the elapsed time [now]: u < S. */
    fun startsAfter(count: Int, deadline: Deadline, now: Long): Boolean = now < deadline.elapsedUntil - duration(count)

    /**
     * Rules b to d of D5 point 4: the remaining time at the elapsed time [now] of the lock of [count] that ends at
     * [deadline], under the current boot ID [current]. Under rule d, retained earlier-boot [proof] or u < S selects
     * d - u.
     */
    fun remaining(count: Int, deadline: Deadline, current: BootId, now: Long, proof: Boolean): Long {
        val stored = deadline.bootId
        val bothKnown = stored is BootId.Known && current is BootId.Known
        val remaining = when {
            bothKnown && stored == current -> deadline.elapsedUntil - now
            bothKnown -> duration(count) - now
            proof || startsAfter(count, deadline, now) -> duration(count) - now
            else -> deadline.elapsedUntil - now
        }
        return remaining.coerceAtLeast(0L)
    }
}

/** The readiness states of D2, in the row order of section 1.4 of the step 2 designs. */
enum class Readiness {
    CompatibilityBlocked,
    Loading,
    Unavailable,
    CredentialInvalid,
    SetupRequired,
    Replacing,
    LockedOut,
    Ready,
}

/** The storage compatibility input of section 1.3. */
enum class Compatibility { Pending, CannotComplete, Compatible, Blocked }

/** The credential classification input of section 1.3. */
enum class Credentials { Pending, CannotComplete, Configured, ConfirmedEmpty, Invalid }

/** The lockout-record input of section 1.3. A Valid input comes with the record in memory. */
enum class RecordInput { Pending, CannotComplete, Valid, Absent, Invalid, Unsupported }

/**
 * One reading of the wall time and the elapsed realtime u of the model. A reading never changes: only a [ModelWorld]
 * replaces its clock with a later reading, so a design hook cannot move the time.
 *
 * The elapsed realtime of a reading counts from the kernel start, so it is never negative. The model takes no reading
 * above [LATEST], so every deadline of D5 point 3 from a reading can be constructed. This restricts the domain of the
 * model, not D5: D5 point 3 checks overflow when a deadline is constructed ([Policy.deadline]). A clock change that
 * overflows a Long is refused.
 */
data class ModelClock(val wallMs: Long = W0, val elapsedMs: Long = E0) {
    init {
        require(elapsedMs >= 0L) { "the elapsed realtime counts from the kernel start, so it is not negative" }
        require(wallMs <= LATEST && elapsedMs <= LATEST) {
            "a reading of the model clock leaves room for the longest lock of the policy"
        }
    }

    /** Real time moves both clocks forward by [ms]. */
    fun advanced(ms: Long): ModelClock {
        require(ms >= 0) { "real time does not move backwards" }
        return ModelClock(Math.addExact(wallMs, ms), Math.addExact(elapsedMs, ms))
    }

    /** The user or the network sets the wall clock forwards or backwards. The elapsed realtime does not change. */
    fun adjusted(deltaMs: Long): ModelClock = ModelClock(Math.addExact(wallMs, deltaMs), elapsedMs)

    /** A kernel reboot that takes [downtimeMs] of real time. The elapsed realtime starts again at zero. */
    fun rebooted(downtimeMs: Long): ModelClock {
        require(downtimeMs >= 0) { "real time does not move backwards" }
        return ModelClock(Math.addExact(wallMs, downtimeMs), 0L)
    }

    companion object {
        const val W0 = 1_000_000L
        const val E0 = 5_000_000L

        /** The latest reading of the model: the longest lock of the policy from it ends at Long.MAX_VALUE. */
        const val LATEST = Long.MAX_VALUE - Policy.MAX_MS
    }
}

/** The callers of section 1.9 that admit operations. `LockEngineRuntime` only reads the lockout state. */
enum class Caller { SelfGate, LegacyLockScreen, Overlay }

/** The kinds of authentication purpose that D2 point 6 of the decision record distinguishes. */
enum class PurposeKind { ProtectedApp, AppAndSettings, PinChange }

/**
 * The authentication purpose of an operation: what its result authorizes, and for which package (section 2.2). Two
 * purposes with the same target and different kinds are different purposes.
 */
data class Purpose(val kind: PurposeKind, val target: String) {
    companion object {
        private const val APPLOCK = "com.applock"

        /** App and settings access through the self-gate of `MainActivity`. */
        val SELF = Purpose(PurposeKind.AppAndSettings, APPLOCK)

        /** Current-PIN confirmation for a PIN replacement, on the same package as [SELF]. */
        val PIN_CHANGE = Purpose(PurposeKind.PinChange, APPLOCK)

        fun protectedApp(target: String) = Purpose(PurposeKind.ProtectedApp, target)
    }
}
