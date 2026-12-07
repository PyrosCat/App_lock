package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The clocks on the protocol model: case X04 of the R-007 test plan, a kernel reboot, the overflow checks of a
 * deadline and of the model clock, and the earlier admission of D5 point 11, with the rules of section 1.8 of the
 * step 2 designs. The wall clock moves apart from the elapsed realtime, and a kernel reboot starts the elapsed
 * realtime again while storage keeps the last committed record.
 */
class ClockModelTest {

    @Test
    fun `X04 - during a lock, wall-clock jumps change neither the remaining time nor the stored record`() {
        val world = lockedWorld()
        val process = world.live
        val stored = world.storedRecord
        listOf(HOUR, -2 * HOUR).forEach { jump ->
            world.adjustWall(jump)
            assertEquals("jump $jump: the remaining time stays 30 s", 30_000L, process.remainingMs())
            assertEquals("jump $jump: LockedOut", Readiness.LockedOut, process.readiness())
            assertNull("jump $jump: no PIN admission", process.submitPin())
        }
        assertEquals("the jumps submit no write", emptyList<LockoutRecord>(), process.queuedWrites)
        assertEquals("the stored record keeps its values", stored, world.storedRecord)
        world.advance(29_999L)
        assertEquals("the lock holds until its elapsed deadline", Readiness.LockedOut, process.readiness())
        world.advance(1L)
        assertEquals("Ready at the elapsed deadline", Readiness.Ready, process.readiness())
        assertEquals("the expiry write keeps the count", listOf(LockoutRecord(5)), process.queuedWrites)
    }

    @Test
    fun `X04 - retries after wall-clock jumps write the payload of their creation`() {
        val world = c2World(C4)
        val process = world.start()
        process.admitPin()
        val reservation = process.queuedWrites.single()
        process.completeWrite(WriteEnd.ReturnFalse)
        world.adjustWall(HOUR)
        process.runRetry()
        assertEquals("the retry after +1 h writes the original payload", listOf(reservation), process.queuedWrites)
        process.completeWrite(WriteEnd.Throw)
        world.adjustWall(-2 * HOUR)
        process.runRetry()
        assertEquals("the retry after -1 h writes the original payload", listOf(reservation), process.queuedWrites)
        assertEquals("the lock keeps its elapsed end", 30_000L, process.remainingMs())
        process.completeWrite(WriteEnd.ReturnTrue)
        assertEquals("storage holds the payload of the admission", reservation, world.storedRecord)

        val lost = c2World(stored = null)
        val replacing = lost.start()
        val replacement = replacing.queuedWrites.single()
        replacing.completeWrite(WriteEnd.ReturnFalse)
        lost.adjustWall(-HOUR)
        replacing.runRetry()
        assertEquals(
            "the replacement retry after -1 h writes the original payload",
            listOf(replacement),
            replacing.queuedWrites,
        )
    }

    @Test
    fun `X04 - a restart after a wall-clock jump keeps the elapsed deadline`() {
        val runs = MatchedRuns(c2World(C4), c2World(C4))
        runs.inBoth { world ->
            lock(world)
            world.adjustWall(HOUR)
            world.advance(10_000L)
        }
        val next = runs.inRestarted {
            it.kill()
            it.start()
        }
        assertEquals("rule b: E - u", 20_000L, next.remainingMs())
        assertD3(D3Verdict.Passed, emptySet(), runs.compare())
    }

    @Test
    fun `X04 - a kernel reboot after a wall-clock jump enforces the lock duration from the new boot`() {
        listOf<BootId>(NEXT_BOOT, BootId.Unknown).forEach { firstRead ->
            val world = lockedWorld()
            world.advance(10_000L)
            world.adjustWall(-HOUR)
            world.reboot(NEXT_BOOT, downtimeMs = 20_000L)
            val process = world.start(boot = firstRead)
            assertEquals("$firstRead: storage keeps the record", 5, process.memory?.count)
            assertEquals("$firstRead: rules c and d give d - u from the new boot", 30_000L, process.remainingMs())
            assertNull("$firstRead: no PIN admission", process.submitPin())
            world.advance(29_999L)
            assertEquals("$firstRead: LockedOut until u = d", Readiness.LockedOut, process.readiness())
            world.advance(1L)
            assertEquals("$firstRead: Ready at u = d", Readiness.Ready, process.readiness())
        }
    }

    @Test
    fun `a kernel reboot with a negative downtime is refused and leaves the world unchanged`() {
        val world = lockedWorld()
        val entries = world.ledger.entries.size
        assertThrows(IllegalArgumentException::class.java) { world.reboot(NEXT_BOOT, downtimeMs = -1L) }
        assertNotNull("the process still runs", world.process)
        assertEquals("the world counts no restart", 0, world.restarts)
        assertEquals("the ledger is unchanged", entries, world.ledger.entries.size)
        assertFalse("the world counts no reboot", world.rebooted)
    }

    @Test
    fun `a deadline whose wall or elapsed addition overflows is refused`() {
        listOf(Long.MAX_VALUE to ModelClock.E0, ModelClock.W0 to Long.MAX_VALUE).forEach { (wallMs, elapsedMs) ->
            assertThrows(ArithmeticException::class.java) {
                Policy.deadline(Policy.THRESHOLD, wallMs, elapsedMs, KNOWN)
            }
        }
        val lastAnchor = Long.MAX_VALUE - Policy.BASE_MS
        val deadline = Policy.deadline(Policy.THRESHOLD, lastAnchor, lastAnchor, KNOWN)
        val end = Deadline(Long.MAX_VALUE, Long.MAX_VALUE, KNOWN)
        assertEquals("the last anchor ends at Long.MAX_VALUE", end, deadline)
    }

    @Test
    fun `a clock reading above LATEST, or a clock change that overflows, is refused and changes nothing`() {
        val longest = Policy.deadline(Policy.CAP, ModelClock.LATEST, ModelClock.LATEST, KNOWN)
        val end = Deadline(Long.MAX_VALUE, Long.MAX_VALUE, KNOWN)
        assertEquals("the longest lock from the latest reading ends at Long.MAX_VALUE", end, longest)
        assertThrows(IllegalArgumentException::class.java) { ModelClock(ModelClock.LATEST + 1, ModelClock.E0) }
        assertThrows(IllegalArgumentException::class.java) { ModelClock(ModelClock.W0, ModelClock.LATEST + 1) }
        val world = lockedWorld()
        val clock = world.clock
        val entries = world.ledger.entries.size
        assertThrows(IllegalArgumentException::class.java) { world.adjustWall(ModelClock.LATEST) }
        assertThrows(ArithmeticException::class.java) { world.adjustWall(Long.MAX_VALUE) }
        assertThrows(ArithmeticException::class.java) { world.advance(Long.MAX_VALUE) }
        assertThrows(ArithmeticException::class.java) { world.reboot(NEXT_BOOT, downtimeMs = Long.MAX_VALUE) }
        assertEquals("the clock is unchanged", clock, world.clock)
        assertEquals("the ledger is unchanged", entries, world.ledger.entries.size)
        assertNotNull("the process still runs", world.process)
        assertFalse("the world counts no reboot", world.rebooted)
    }

    @Test
    fun `a clock reading with a negative elapsed realtime is refused`() {
        assertThrows(IllegalArgumentException::class.java) { ModelClock(ModelClock.W0, -1L) }
        assertEquals("elapsed realtime 0 is the kernel start", 0L, ModelClock(ModelClock.W0, 0L).elapsedMs)
    }

    @Test
    fun `D5 earlier admission - a restart that reads a different boot ID is an adopted departure (R-007_10)`() {
        val runs = MatchedRuns(earlierBootWorld(), earlierBootWorld())
        val (held, _) = runs.inBoth { world -> world.start(boot = BootId.Unknown) }
        assertEquals("rule d without proof: E - u", 5_000L, held.remainingMs())
        val next = runs.inRestarted {
            it.kill()
            it.start()
        }
        assertEquals("rule c: no lock time remains at u = 35 s, because d is 30 s", 0L, next.remainingMs())
        val (refused, admitted) = runs.inBoth { world -> world.live.submitPin() }
        assertNull("without a restart, nothing is admitted at u = 35 s", refused)
        checkNotNull(admitted) { "the new process admits the PIN" }
        runs.inRestarted {
            next.completeWrite(WriteEnd.ReturnTrue)
            next.completeWrite(WriteEnd.ReturnTrue)
        }
        val comparison = runs.compare()
        assertEquals("one more verifier entry at u = 35 s", 1, comparison.extraEntries)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.EarlierAdmission), comparison)
    }

    @Test
    fun `D5 earlier admission - a retry from UNKNOWN to a known boot ID after a restart is also R-007_10`() {
        val runs = MatchedRuns(earlierBootWorld(), earlierBootWorld())
        runs.inBoth { world -> world.start(boot = BootId.Unknown) }
        val next = runs.inRestarted {
            it.kill()
            it.start(boot = BootId.Unknown)
        }
        assertEquals("rule d without proof after the first read", 5_000L, next.remainingMs())
        runs.inRestarted { next.bootResult(it.bootId) }
        assertEquals("rule c after the retry", 0L, next.remainingMs())
        val (refused, admitted) = runs.submitPin()
        assertNull("without a restart, nothing is admitted at u = 35 s", refused)
        checkNotNull(admitted) { "the new process admits the PIN" }
        runs.inRestarted {
            next.completeWrite(WriteEnd.ReturnTrue)
            next.completeWrite(WriteEnd.ReturnTrue)
        }
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.EarlierAdmission), runs.compare())
    }

    @Test
    fun `D5 earlier admission - a known boot ID before the restart records no R-007_10`() {
        val world = c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L))
        world.start()
        world.kill()
        world.start()
        val residuals = world.restartResiduals
        assertFalse("no R-007/10 in $residuals", Residual.EarlierAdmission in residuals)
    }

    @Test
    fun `D5 earlier admission - a known boot ID that removes no delay records no R-007_10`() {
        val noLock = c2World(C0)
        val lockOfThisBoot = LockoutRecord(5, Deadline(ModelClock.W0, 40_000L, KNOWN))
        val sameBoot = c2World(lockOfThisBoot, ModelClock(ModelClock.W0, 35_000L))
        listOf("no deadline" to noLock, "the stored B" to sameBoot).forEach { (case, world) ->
            world.start(boot = BootId.Unknown)
            world.kill()
            world.start()
            assertFalse("$case: no R-007/10", Residual.EarlierAdmission in world.restartResiduals)
        }
    }

    @Test
    fun `D5 earlier admission - a known boot ID after proof has ended the lock records no R-007_10`() {
        val world = c2World(earlierBootLock(elapsedUntil = 130_000L), ModelClock(ModelClock.W0, 90_000L))
        world.start(boot = null)
        world.kill()
        val next = world.start(boot = BootId.Unknown)
        assertEquals("Ready at u = 90 s, because u < S gives proof and d is 30 s", Readiness.Ready, next.readiness())
        next.bootResult(KNOWN)
        assertFalse("no R-007/10", Residual.EarlierAdmission in world.restartResiduals)
    }

    /**
     * The proof keeps the lock of count 5 until u = 30 s. A PIN admitted then queues its reservation behind the expiry
     * write, so the true return of that write is no longer current. It still shows that storage holds the record
     * without its deadline, so a later matching known boot ID contradicts no proof (D5 point 8).
     */
    @Test
    fun `D5 validation - an acknowledged expiry write ends the proof, even when a later reservation is pending`() {
        val stored = LockoutRecord(Policy.THRESHOLD, Deadline(ModelClock.W0 + 35_000L, 40_000L, KNOWN))
        val world = c2World(stored, ModelClock(ModelClock.W0, 5_000L))
        val process = world.start(boot = BootId.Unknown)
        assertEquals("u = 5 s is below S = 10 s, so the proof keeps 25 s", 25_000L, process.remainingMs())
        world.advance(25_000L)
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue) // the expiry write
        assertEquals("storage holds count 5 without a deadline", LockoutRecord(Policy.THRESHOLD), world.storedRecord)
        process.bootResult(KNOWN)
        assertEquals("the matching known boot ID leaves the record valid", Readiness.Ready, process.readiness())
        assertTrue("the operation stays active", process.operation(pin).active)
        process.completeWrite(WriteEnd.ReturnTrue) // the reservation
        assertTrue("the acknowledged reservation starts the check", process.operation(pin).checkStarted)
    }

    @Test
    fun `a known boot ID other than that of the current kernel boot is refused`() {
        val process = c2World().start(boot = BootId.Unknown)
        assertThrows(IllegalArgumentException::class.java) { process.bootResult(NEXT_BOOT) }
    }

    /** Stored count 4: a wrong PIN is accepted, so the record holds count 5 and a 30 s lock. */
    private fun lockedWorld(): ModelWorld = c2World(C4).also(::lock)

    /** The process of [world] starts, and a wrong PIN is accepted. */
    private fun lock(world: ModelWorld) {
        val process = world.start()
        process.returnCheck(process.startCheck(), correct = false)
    }

    /** A world at u = 35 s whose stored lock of an earlier boot ends at E = 40 s. */
    private fun earlierBootWorld() =
        c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L))

    private companion object {
        const val HOUR = 3_600_000L
        val NEXT_BOOT = BootId.Known("boot-2")
    }
}
