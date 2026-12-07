package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Count-first C2 on the protocol model: cases DA13 and DA14 in the R-007 test plan. Most cases run for every caller
 * and purpose, with a wrong, a correct, and an unevaluated PIN ([CUT_RUNS]). A variant with a restart runs in parallel
 * with its matched run without a restart, with the same inputs and times, and the D3 comparison gives its verdict.
 * The lead adopted R-007/11 and R-007/12, so a departure that they permit is an adopted departure. A lost pending
 * replacement, which only the proposed R-007/13 would permit, fails the comparison until the lead adopts R-007/13.
 */
@Suppress("LargeClass") // one test suite of cases DA13 and DA14: each case checks one variant of them
class C2BlockageRestartTest {

    @Test
    fun `DA13a - a held reservation write blocks every admission, even after 60 s, until a restart (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns()
            runs.inBoth { world ->
                val first = world.start()
                first.cancel(first.admit(run))
            }
            runs.inRestarted { it.kill() }
            runs.inBoth { it.advance(60_000L) }
            val next = runs.inRestarted { it.start() }
            val (refused, admitted) = runs.submitPin(run.caller, run.purpose)
            assertNull("$run: no PIN admission without a restart", refused)
            val prompts = runs.requestFingerprint(run.caller, run.purpose)
            assertEquals("$run: both runs deny the prompt while a PIN operation is unsettled", null to null, prompts)
            val pin = checkNotNull(admitted) { "$run: the new process admits the PIN" }
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            val reservation = runs.restarted.storedRecord
            assertEquals("$run: the new entry has its own reservation", LockoutRecord(1), reservation)
            val comparison = runs.compare()
            assertEquals("$run: one more verifier entry under R-007/11", 1, comparison.extraEntries)
            assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.StorageBlockage), comparison)
            next.finishCheck(run, pin)
            assertEquals(
                "$run: the new check gives the result events of count 1",
                expectedEffects(run, pin, 1),
                runs.restarted.effectsOf(pin),
            )
        }
    }

    @Test
    fun `DA13a - every later check with its own confirmed reservation stays within R-007_11`() {
        val runs = MatchedRuns()
        runs.inBoth { world ->
            val held = world.start()
            held.cancel(held.admitPin())
        }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        (1..3).forEach { count ->
            val pin = runs.startCheckOnlyIn(runs.restarted)
            runs.inRestarted { it.live.returnCheck(pin, correct = false) }
            val reservation = runs.restarted.storedRecord
            assertEquals("check $count has its own confirmed reservation", LockoutRecord(count), reservation)
        }
        val comparison = runs.compare()
        assertEquals("three more verifier entries", 3, comparison.extraEntries)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.StorageBlockage), comparison)
    }

    @Test
    fun `DA13b - failing confirmation retries keep admission closed until an acknowledged write settles the debit`() {
        CUT_RUNS.forEach { run ->
            val world = c2World()
            val process = world.start()
            val pin = process.admit(run)
            process.completeWrite(WriteEnd.ReturnFalse)
            process.runRetry()
            process.completeWrite(WriteEnd.Throw)
            process.runRetry()
            process.completeWrite(WriteEnd.ReturnFalse)
            assertNull("$run: no PIN admission while unconfirmed", process.submitPin(run.caller, run.purpose))
            assertNull("$run: no prompt while unconfirmed", process.requestFingerprint(run.caller, run.purpose))
            assertEquals("$run: the debit keeps its count", LockoutRecord(1), process.memory)
            process.runRetry()
            process.completeWrite(WriteEnd.ReturnTrue)
            assertTrue("$run: settled", process.operation(pin).settled)
            assertEquals("$run: no check", 0, world.entries())
            world.assertNoSecurityEvents("DA13b $run")

            val runs = MatchedRuns()
            runs.inBoth { world ->
                world.start().admit(run)
                world.live.completeWrite(WriteEnd.ReturnFalse)
            }
            val next = runs.inRestarted {
                it.kill()
                it.start()
            }
            assertEquals("$run: the debit that only memory held ends with the process", C0, next.memory)
            val comparison = runs.compare()
            assertEquals("$run: the restart returns one attempt", 1, comparison.restoredCapacity)
            assertD3(D3Verdict.AdoptedDeparture, DEBIT_LOST, comparison)
            assertNotNull("$run: the next process admits", next.submitPin(run.caller, run.purpose))
        }
    }

    @Test
    fun `DA13c - an expiry write that keeps the debit settles an unconfirmed reservation`() {
        CUT_RUNS.forEach { run ->
            val world = c2World(C4)
            val process = world.start()
            val pin = process.admit(run)
            process.completeWrite(WriteEnd.ReturnFalse)
            assertEquals("$run: memory enforces the debit's lock", Readiness.LockedOut, process.readiness())
            process.runRetry()
            process.completeWrite(WriteEnd.Throw)
            world.advance(31_000L)
            assertEquals("$run: the expiry write keeps the debit", listOf(LockoutRecord(5)), process.queuedWrites)
            assertNull("$run: no PIN admission while unconfirmed", process.submitPin(run.caller, run.purpose))
            process.completeWrite(WriteEnd.ReturnTrue)
            assertTrue("$run: settled", process.operation(pin).settled)
            assertEquals("$run: storage holds the debit", LockoutRecord(5), world.storedRecord)
            assertEquals("$run: no check", 0, world.entries())
            world.assertNoSecurityEvents("DA13c $run")
            assertNotNull("$run: admission reopens", process.submitPin(run.caller, run.purpose))
        }
    }

    @Test
    fun `DA13d - a retry that returns true after the expiry settles the operation and publishes no deadline`() {
        CUT_RUNS.forEach { run ->
            val world = c2World(C4)
            val process = world.start()
            val pin = process.admit(run)
            process.completeWrite(WriteEnd.ReturnFalse)
            process.runRetry()
            world.advance(31_000L)
            val reservation = LockoutRecord(5, Deadline(ModelClock.W0 + 30_000L, ModelClock.E0 + 30_000L, KNOWN))
            val queued = listOf(reservation, LockoutRecord(5))
            assertEquals("$run: the expiry write waits behind the retry", queued, process.queuedWrites)
            process.completeWrite(WriteEnd.ReturnTrue)
            assertTrue("$run: the late retry still settles", process.operation(pin).settled)
            assertEquals("$run: still Ready after the late retry", Readiness.Ready, process.readiness())
            process.completeWrite(WriteEnd.ReturnFalse)
            assertNotNull("$run: no wait for the failing expiry write", process.submitPin(run.caller, run.purpose))
        }
    }

    @Test
    fun `DA13c and DA13d - the next process reads count 4 after a restart before storage holds the debit (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            listOf(false, true).forEach { retryRunning ->
                val label = "${if (retryRunning) "DA13d" else "DA13c"} $run"
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                runs.inBoth { world -> expireBeforeConfirmation(world, run, retryRunning) }
                val next = runs.inRestarted {
                    it.kill()
                    it.start()
                }
                assertEquals("$label: without a restart, memory holds the debit", 5, runs.matched.live.memory?.count)
                assertEquals("$label: the next process reads count 4", C4, next.memory)
                val comparison = runs.compare()
                assertEquals("$label: the restart returns one attempt", 1, comparison.restoredCapacity)
                assertD3(D3Verdict.AdoptedDeparture, DEBIT_LOST, comparison)
            }
        }
    }

    /** DA13c holds the failing expiry write, and DA13d holds the reservation retry, when the deadline ends. */
    private fun expireBeforeConfirmation(world: ModelWorld, run: CutRun, retryRunning: Boolean) {
        val process = world.start()
        process.admit(run)
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        if (!retryRunning) process.completeWrite(WriteEnd.Throw)
        world.advance(31_000L)
    }

    @Test
    fun `DA13e - a debit that only memory held ends with the process (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            failTwiceThenWait(runs, run)
            val matched = runs.matched
            assertEquals("$run: without a restart, memory enforces count 5", 5, matched.live.memory?.count)
            assertEquals("$run: LockedOut", Readiness.LockedOut, matched.live.readiness())
            assertEquals("$run: storage holds count 4", C4, matched.storedRecord)

            val next = runs.inRestarted {
                it.kill()
                it.start()
            }
            assertEquals("$run: the restart returns the count from 5 to 4", C4, next.memory)
            assertEquals("$run: the restart removes the lock that only memory held", Readiness.Ready, next.readiness())
            val comparison = runs.compare()
            assertEquals("$run: the restart returns one attempt", 1, comparison.restoredCapacity)
            assertEquals("$run: the restart removes the 20 s left of the lock", 20_000L, comparison.removedDelayMs)
            assertD3(D3Verdict.AdoptedDeparture, DEBIT_LOST, comparison)
        }
    }

    @Test
    fun `DA13e - at the count cap, a lock that only memory held ends with the process (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C11), c2World(C11))
            failTwiceThenWait(runs, run)
            val heldLock = runs.matched.live.readiness()
            assertEquals("$run: without a restart, memory enforces the cap lock", Readiness.LockedOut, heldLock)
            assertEquals("$run: storage holds count 11 without a deadline", C11, runs.matched.storedRecord)

            val next = runs.inRestarted {
                it.kill()
                it.start()
            }
            assertEquals("$run: the lock that only memory held ends", Readiness.Ready, next.readiness())
            val comparison = runs.compare()
            assertEquals("$run: no attempt returns at the cap", 0, comparison.restoredCapacity)
            assertEquals("$run: the restart removes 1,790 s of lock time", 1_790_000L, comparison.removedDelayMs)
            assertD3(D3Verdict.AdoptedDeparture, DEBIT_LOST, comparison)
        }
    }

    @Test
    fun `DA13e - after the matched lock ends, the comparison keeps the lock time that a restart removed (R-007_11)`() {
        val runs = MatchedRuns(c2World(C11), c2World(C11))
        failTwiceThenWait(runs, CUT_RUNS.first())
        runs.inRestarted {
            it.kill()
            it.start()
        }
        runs.inBoth { it.advance(1_800_000L) }
        val comparison = runs.compare()
        assertEquals("no lock time differs at the comparison", 0L, comparison.removedDelayMs)
        assertEquals("the restart removed 1,790 s of lock time", 1_790_000L, comparison.effects.single().removedDelayMs)
        assertD3(D3Verdict.AdoptedDeparture, DEBIT_LOST, comparison)
    }

    @Test
    fun `DA13e - over an earlier boot's stored lock, the lost debit permits what rules c and d remove (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            listOf(KNOWN, BootId.Unknown).forEach { firstRead ->
                val label = "$run, first read $firstRead"
                val stored = earlierBootLock(elapsedUntil = 130_000L)
                val runs = MatchedRuns(
                    c2World(stored, ModelClock(ModelClock.W0, 90_000L)),
                    c2World(stored, ModelClock(ModelClock.W0, 90_000L)),
                )
                runs.inBoth { world -> failReservationBehindExpiry(world, run, firstRead) }
                val readiness = runs.restarted.live.readiness()
                assertEquals("$label: LockedOut by the debit", Readiness.LockedOut, readiness)
                val next = runs.inRestarted {
                    it.kill()
                    it.start()
                }
                assertEquals("$label: the earlier boot's lock has ended", Readiness.Ready, next.readiness())
                val comparison = runs.compare()
                assertEquals("$label: the restart returns one attempt", 1, comparison.restoredCapacity)
                assertEquals("$label: the restart removes the 60 s of the debit", 60_000L, comparison.removedDelayMs)
                assertD3(D3Verdict.AdoptedDeparture, DEBIT_LOST, comparison)
            }
        }
    }

    /**
     * At u = 90 s, the stored lock of an earlier boot has ended under rule c, or under rule d with proof, because u is
     * below S = 100 s. The expiry write of that lock fails, and the reservation of [run] (count 6, a 60 s lock) fails
     * behind it.
     */
    private fun failReservationBehindExpiry(world: ModelWorld, run: CutRun, firstRead: BootId) {
        val process = world.start(boot = firstRead)
        process.admit(run)
        process.completeWrite(WriteEnd.ReturnFalse)
        process.completeWrite(WriteEnd.ReturnFalse)
    }

    private fun failReservationTwice(process: ModelProcess, run: CutRun) {
        process.admit(run)
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        process.completeWrite(WriteEnd.Throw)
    }

    /** In both runs, the reservation of [run] fails twice, and 10 s pass. */
    private fun failTwiceThenWait(runs: MatchedRuns, run: CutRun) {
        runs.inBoth { world ->
            failReservationTwice(world.start(), run)
            world.advance(10_000L)
        }
    }

    @Test
    fun `DA14a and DA14b - a restart during a held check allows one more verifier entry with its own reservation`() {
        CUT_RUNS.forEach { run ->
            listOf(false, true).forEach { cancelled ->
                val label = "$run, cancelled $cancelled"
                val runs = MatchedRuns()
                runs.inBoth { world ->
                    val first = world.start()
                    val firstPin = first.admit(run)
                    first.completeWrite(WriteEnd.ReturnTrue)
                    if (cancelled) first.cancel(firstPin)
                }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(10_000L) }
                val next = runs.inRestarted { it.start() }
                val (refused, admitted) = runs.submitPin(run.caller, run.purpose)
                assertNull("$label: no PIN admission while the check runs", refused)
                val prompts = runs.requestFingerprint(run.caller, run.purpose)
                assertEquals("$label: both runs deny the prompt while a check runs", null to null, prompts)
                val nextPin = checkNotNull(admitted) { "$label: the new process admits the PIN" }
                runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
                val comparison = runs.compare()
                assertEquals("$label: one more verifier entry under R-007/12", 1, comparison.extraEntries)
                assertEquals("$label: both attempts stay consumed", LockoutRecord(2), runs.restarted.storedRecord)
                assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
                next.finishCheck(run, nextPin)
                val effects = runs.restarted.effectsOf(nextPin)
                assertEquals(
                    "$label: the new check gives the result events of count 2",
                    expectedEffects(run, nextPin, 2),
                    effects,
                )
            }
        }
    }

    @Test
    fun `DA14a - checks that only catch up with the matched run are not extra entries`() {
        val runs = MatchedRuns()
        val (matchedFirst, _) = runs.inBoth { world -> world.start().startCheck() }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        val second = runs.startCheckOnlyIn(runs.restarted)
        // The running check returns a wrong PIN, and the caller submits again: the first check of the matched run, and
        // the extra check of the run with restarts.
        val running = mapOf(runs.matched to matchedFirst, runs.restarted to second)
        runs.inBoth { world ->
            world.live.returnCheck(running.getValue(world), correct = false)
            world.live.startCheck()
        }
        val comparison = runs.compare()
        assertEquals("one more verifier entry than the matched run", 1, comparison.extraEntries)
        assertEquals("the restart caused one extra entry", 1, comparison.effects.single().extraEntries)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `DA14a - a second extra verifier entry after one unfinished check fails the D3 comparison`() {
        val runs = MatchedRuns()
        runs.inBoth { world -> world.start().startCheck() }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        val second = runs.startCheckOnlyIn(runs.restarted)
        runs.inRestarted { it.live.returnCheck(second, correct = false) }
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), runs.compare())
        runs.startCheckOnlyIn(runs.restarted)
        val comparison = runs.compare()
        assertEquals("two extra verifier entries", 2, comparison.extraEntries)
        assertD3(D3Verdict.Failed, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `DA14a - a held or failing expiry write blocks nothing, so a second extra entry still fails`() {
        listOf(null, WriteEnd.ReturnFalse).forEach { expiryEnd ->
            val label = "expiry write ${expiryEnd ?: "held"}"
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { world -> expireDuringCheck(world, expiryEnd) }
            runs.inRestarted { world -> world.kill() }
            val residuals = runs.restarted.restartResiduals
            assertEquals("$label: R-007/12 is the only residual", setOf(Residual.UnfinishedCheck), residuals)
            val next = runs.inRestarted { it.start() }
            val first = startRestartedCheckBehindQueuedWrites(runs)
            runs.inRestarted { next.returnCheck(first, correct = true) }
            assertD3(D3Verdict.AdoptedDeparture, residuals, runs.compare())
            startRestartedCheckBehindQueuedWrites(runs)
            val comparison = runs.compare()
            assertEquals("$label: two extra verifier entries", 2, comparison.extraEntries)
            assertD3(D3Verdict.Failed, residuals, comparison)
        }
    }

    /**
     * The caller submits a PIN to both runs. The matched check still runs, so only the restarted process admits it, and
     * every write that it has queued returns true, the reservation last. Returns the operation ID.
     */
    private fun startRestartedCheckBehindQueuedWrites(runs: MatchedRuns): Int {
        val (refused, admitted) = runs.submitPin()
        assertNull("the matched run denies the PIN while its check runs", refused)
        val pin = checkNotNull(admitted) { "the restarted process admits the PIN" }
        runs.inRestarted { world ->
            val process = world.live
            repeat(process.queuedWrites.size) { process.completeWrite(WriteEnd.ReturnTrue) }
        }
        return pin
    }

    /**
     * From stored count 4, a check runs under its own lock. The lock ends, and the expiry write stays held, or ends
     * as [expiryEnd] states.
     */
    private fun expireDuringCheck(world: ModelWorld, expiryEnd: WriteEnd?) {
        val process = world.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        world.advance(31_000L)
        if (expiryEnd != null) process.completeWrite(expiryEnd)
    }

    @Test
    fun `DA14c - after a replacement during the check, admission waits for the check, whose result is discarded`() {
        CUT_RUNS.forEach { run ->
            val world = c2World()
            val process = world.start()
            val pin = process.admit(run)
            process.completeWrite(WriteEnd.ReturnTrue)
            process.supplyRecordInput(RecordInput.Invalid)
            assertEquals("$run: Replacing", Readiness.Replacing, process.readiness())
            val replacement = LockoutRecord(11, Deadline(ModelClock.W0 + 1_800_000L, ModelClock.E0 + 1_800_000L, KNOWN))
            assertEquals(
                "$run: the only queued write is the replacement of count 11",
                listOf(replacement),
                process.queuedWrites,
            )
            process.completeWrite(WriteEnd.ReturnTrue)
            assertEquals("$run: LockedOut", Readiness.LockedOut, process.readiness())
            world.advance(1_800_000L)
            assertEquals("$run: the lock of the replacement has ended", Readiness.Ready, process.readiness())
            assertNull("$run: no PIN admission before the check returns", process.submitPin(run.caller, run.purpose))
            assertNull("$run: no prompt before the check returns", process.requestFingerprint(run.caller, run.purpose))
            process.finishCheck(run, pin)
            assertEquals(
                "$run: the expiry write is the only queued write",
                listOf(LockoutRecord(11)),
                process.queuedWrites,
            )
            assertEquals("$run: no result", emptyList<ModelEvent>(), world.effectsOf(pin))
            assertEquals("$run: storage keeps the replacement", replacement, world.storedRecord)
            val next = process.submitPin(run.caller, run.purpose)
            assertEquals("$run: admission once the check returned", run.pin != PinVariant.Unevaluated, next != null)
        }
    }

    @Test
    fun `DA14c - a check that returns while the replacement write is held submits no outcome write`() {
        CUT_RUNS.forEach { run ->
            val world = c2World()
            val process = world.start()
            val pin = process.admit(run)
            process.completeWrite(WriteEnd.ReturnTrue)
            process.supplyRecordInput(RecordInput.Invalid)
            process.finishCheck(run, pin)
            assertEquals(
                "$run: the held replacement is the only queued write",
                listOf(11),
                process.queuedWrites.map { it.count },
            )
            assertEquals("$run: Replacing", Readiness.Replacing, process.readiness())
            assertEquals("$run: no result", emptyList<ModelEvent>(), world.effectsOf(pin))
            process.completeWrite(WriteEnd.ReturnTrue)
            assertEquals("$run: LockedOut once the write returns true", Readiness.LockedOut, process.readiness())
            assertEquals("$run: storage holds count 11", 11, world.storedRecord?.count)
        }
    }

    @Test
    fun `DA14d - a replacement while the reservation write is pending suppresses the later steps of the operation`() {
        CUT_RUNS.forEach { run ->
            listOf(WriteEnd.ReturnTrue, WriteEnd.ReturnFalse, WriteEnd.Throw, WriteEnd.CommitThenFalse).forEach { end ->
                runReplacementWhileReserving(end, run)
            }
        }
    }

    /**
     * The record becomes invalid while a provider fault keeps the process Unavailable, a row of section 1.4 that comes
     * before Replacing. The replaced-record rule of section 2.5 holds from that moment, so the return of the pending
     * reservation write changes no memory and arms no retry. The replacement starts once the providers recover.
     */
    @Test
    fun `DA14d - an invalid record that a provider fault hides still suppresses the later steps of the operation`() {
        listOf(WriteEnd.ReturnFalse, WriteEnd.ReturnTrue).forEach { end ->
            val world = c2World()
            val process = world.start()
            process.admitPin()
            world.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured)
            process.checkProviders()
            process.supplyRecordInput(RecordInput.Invalid)
            assertEquals("$end: the provider fault hides Replacing", Readiness.Unavailable, process.readiness())
            process.completeWrite(end)
            assertEquals("$end: memory keeps count 0", C0, process.memory)
            val thrown = assertThrows(IllegalStateException::class.java) { process.runRetry() }
            assertEquals("$end: the return arms no retry", "no WRITE chain is armed", thrown.message)
            val stored = if (end == WriteEnd.ReturnTrue) LockoutRecord(1) else C0
            assertEquals("$end: storage holds $stored", stored, world.storedRecord)
            world.supplyProviderResults(Compatibility.Compatible, Credentials.Configured)
            process.checkProviders()
            assertEquals("$end: Replacing once the providers recover", Readiness.Replacing, process.readiness())
            val queued = process.queuedWrites.map { it.count }
            assertEquals("$end: the replacement is the only queued write", listOf(Policy.CAP), queued)
        }
    }

    @Test
    fun `DA13e and DA14d - a lost debit with a lost replacement permits its own count and no replacement lock`() {
        CUT_RUNS.forEach { run ->
            val world = c2World()
            val process = world.start()
            process.admit(run)
            process.completeWrite(WriteEnd.ReturnFalse)
            process.supplyRecordInput(RecordInput.Invalid)
            assertEquals("$run: Replacing", Readiness.Replacing, process.readiness())
            world.kill()
            val debit = ResidualOccurrence(Residual.MemoryOnlyDebit, 1, entries = 1, capacity = 1)
            val expected = listOf(ResidualOccurrence(Residual.LostReplacement, 1), debit)
            val message = "$run: the lost replacement, and the debit of count 1 without lock time"
            assertEquals(message, expected, world.occurrences)
        }
    }

    @Test
    fun `DA14d - a restart before the replacement commits enforces the last committed record (R-007_13)`() {
        CUT_RUNS.forEach { run ->
            listOf(WriteEnd.ReturnTrue, WriteEnd.CommitThenFalse).forEach { end ->
                val label = "$run, $end"
                val runs = MatchedRuns(da14dWorld(), da14dWorld())
                val (_, pin) = runs.inBoth { world -> pendingReplacement(world, end, run) }
                runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
                val next = runs.inRestarted { world ->
                    world.kill()
                    world.start(boot = EARLIER_BOOT)
                }
                val reservation = LockoutRecord(6, Deadline(ModelClock.W0 + 60_000L, 150_000L, BootId.Unknown))
                assertEquals("$label: the next process enforces the committed reservation", reservation, next.memory)
                assertEquals("$label: its lock ends at u = 150 s", 45_000L, next.remainingMs())
                val early = runs.submitPin(run.caller, run.purpose)
                assertEquals("$label: both runs deny the PIN before u = 150 s", null to null, early)
                runs.inBoth { it.advance(45_000L) }
                val (refused, admitted) = runs.submitPin(run.caller, run.purpose)
                assertNull("$label: nothing is admitted at u = 150 s without a restart", refused)
                val later = checkNotNull(admitted) { "$label: the new process admits the PIN" }
                runs.inRestarted {
                    next.completeWrite(WriteEnd.ReturnTrue)
                    next.completeWrite(WriteEnd.ReturnTrue)
                }
                assertTrue("$label: the new check starts", next.operation(later).checkStarted)
                val suppressed = runs.restarted.effectsOf(pin)
                assertEquals(
                    "$label: the suppressed operation gets no result events",
                    emptyList<ModelEvent>(),
                    suppressed,
                )
                val comparison = runs.compare()
                assertEquals("$label: one more verifier entry under R-007/13", 1, comparison.extraEntries)
                assertD3(D3Verdict.Failed, setOf(Residual.LostReplacement), comparison)
                next.finishCheck(run, later)
                assertEquals(
                    "$label: the new check gives the result events of count 7",
                    expectedEffects(run, later, 7),
                    runs.restarted.effectsOf(later),
                )
            }
        }
    }

    @Test
    fun `DA14d - a restart before any commit enforces the original record, valid without the proof (R-007_13)`() {
        CUT_RUNS.forEach { run ->
            listOf(WriteEnd.ReturnFalse, WriteEnd.Throw).forEach { end ->
                val label = "$run, $end"
                val runs = MatchedRuns(da14dWorld(), da14dWorld())
                runs.inBoth { world -> pendingReplacement(world, end, run) }
                runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
                val next = runs.inRestarted { world ->
                    world.kill()
                    world.start(boot = EARLIER_BOOT)
                }
                assertEquals("$label: the next process reads the original record", originalRecord, next.memory)
                assertEquals("$label: the record is valid and locked", Readiness.LockedOut, next.readiness())
                assertEquals("$label: its lock ends at E = 130 s", 25_000L, next.remainingMs())
                assertTrue("$label: no replacement write", next.queuedWrites.none { it.count == Policy.CAP })
                runs.inBoth { it.advance(25_000L) }
                val (refused, admitted) = runs.submitPin(run.caller, run.purpose)
                assertNull("$label: nothing is admitted at u = 130 s without a restart", refused)
                val later = checkNotNull(admitted) { "$label: the new process admits the PIN" }
                runs.inRestarted {
                    next.completeWrite(WriteEnd.ReturnTrue)
                    next.completeWrite(WriteEnd.ReturnTrue)
                }
                val comparison = runs.compare()
                assertEquals("$label: a verifier entry at u = 130 s under R-007/13", 1, comparison.extraEntries)
                assertD3(D3Verdict.Failed, setOf(Residual.LostReplacement), comparison)
                next.finishCheck(run, later)
                assertEquals(
                    "$label: the new check gives the result events of count 6",
                    expectedEffects(run, later, 6),
                    runs.restarted.effectsOf(later),
                )
            }
        }
    }

    @Test
    fun `DA14d - a committed replacement whose acknowledgement was lost keeps count 11 and its deadline`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(da14dWorld(), da14dWorld())
            runs.inBoth { world -> pendingReplacement(world, WriteEnd.ReturnTrue, run) }
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
            val next = runs.inRestarted { world ->
                world.live.commitWrite()
                world.kill()
                world.start(boot = EARLIER_BOOT)
            }
            val replacement = LockoutRecord(11, Deadline(ModelClock.W0 + 1_815_000L, 1_905_000L, EARLIER_BOOT))
            assertEquals("$run: the next process enforces the replacement", replacement, next.memory)
            assertEquals("$run: its lock ends at u = 1,905 s", 1_800_000L, next.remainingMs())
            assertD3(D3Verdict.Passed, setOf(Residual.StorageBlockage), runs.compare())
            runs.restarted.advance(1_799_999L)
            assertNull("$run: no admission before u = 1,905 s", next.submitPin(run.caller, run.purpose))
            assertEquals("$run: no verifier entry", 0, runs.restarted.entries())
        }
    }

    /**
     * Setup steps 1 to 5 of DA14d: the expiry write of the original record fails at u = 90 s, the PIN operation of
     * [run] is admitted with its reservation write held, the boot-ID retries fail, and B returns at u = 105 s. B is
     * the boot ID of the current kernel boot.
     */
    private fun heldReservationWhenBReturns(world: ModelWorld, run: CutRun): Int {
        val process = world.start(boot = BootId.Unknown)
        process.completeWrite(WriteEnd.ReturnFalse)
        val pin = process.admit(run)
        listOf(1_000L, 2_000L, 4_000L).forEach { delay ->
            world.advance(delay)
            process.bootResult(BootId.Unknown)
        }
        world.advance(8_000L)
        process.bootResult(EARLIER_BOOT)
        return pin
    }

    /** The schedule of DA14d up to the return of the held reservation write as [end] states, at u = 105 s. */
    private fun pendingReplacement(world: ModelWorld, end: WriteEnd, run: CutRun): Int {
        val pin = heldReservationWhenBReturns(world, run)
        world.live.completeWrite(end)
        return pin
    }

    private val originalRecord = earlierBootLock(elapsedUntil = 130_000L)

    /** A world of DA14d: the original record of an earlier boot, at u = 90 s of the current boot B. */
    private fun da14dWorld() = c2World(originalRecord, ModelClock(ModelClock.W0, 90_000L), boot = EARLIER_BOOT)

    /** DA14d without a restart. The restart runs above cover the window between the two commits (R-007/13). */
    private fun runReplacementWhileReserving(end: WriteEnd, run: CutRun) {
        val label = "$run, $end"
        val world = da14dWorld()
        val pin = heldReservationWhenBReturns(world, run)
        val process = world.live
        val firstWrite = world.ledger.events<ModelEvent.WriteSubmitted>().first()
        val expiry = firstWrite.kind to firstWrite.payload
        assertEquals("$label: rule d with proof ends the lock at once", MutationKind.Expiry to LockoutRecord(5), expiry)
        val reservation = LockoutRecord(6, Deadline(ModelClock.W0 + 60_000L, 150_000L, BootId.Unknown))
        val reserved = world.ledger.writesOf(pin).single().payload
        assertEquals("$label: count 6, a 60 s lock, and boot ID UNKNOWN", reservation, reserved)
        assertEquals("$label: Replacing, because B contradicts the proof", Readiness.Replacing, process.readiness())
        assertFalse("$label: the operation is invalidated", process.operation(pin).active)
        val replacement = LockoutRecord(11, Deadline(ModelClock.W0 + 1_815_000L, 1_905_000L, EARLIER_BOOT))
        val queued = listOf(reservation, replacement)
        assertEquals("$label: the replacement waits behind the held write", queued, process.queuedWrites)

        process.completeWrite(end)
        assertEquals("$label: the return submits no write", listOf(replacement), process.queuedWrites)
        val invalid = LockoutRecord(5)
        assertEquals("$label: memory keeps the invalid record, whose lock ended at u = 90 s", invalid, process.memory)
        assertEquals("$label: still Replacing", Readiness.Replacing, process.readiness())
        assertEquals(
            "$label: the operation settles only after a true return",
            end == WriteEnd.ReturnTrue,
            process.operation(pin).settled,
        )
        process.completeWrite(WriteEnd.ReturnTrue)
        assertTrue("$label: the acknowledged replacement settles the operation", process.operation(pin).settled)
        assertEquals("$label: storage holds the replacement", replacement, world.storedRecord)
        world.advance(1_799_999L)
        assertNull("$label: no PIN admission before the lock ends", process.submitPin(run.caller, run.purpose))
        assertNull("$label: no prompt before the lock ends", process.requestFingerprint(run.caller, run.purpose))
        world.advance(1L)
        assertEquals("$label: Ready at the end of the replacement lock", Readiness.Ready, process.readiness())
        assertEquals("$label: no verifier entry", 0, world.entries())
        assertEquals("$label: no session, reset, or event", emptyList<ModelEvent>(), world.effectsOf(pin))
        assertEquals("$label: no retry, release, or outcome write", 1, world.ledger.writesOf(pin).size)
        val admission = world.indexOf { it is ModelEvent.Admitted && it.operation == pin }
        val oldExpiryWrites = world.ledger.entries.drop(admission).map { it.event }
            .filterIsInstance<ModelEvent.WriteSubmitted>()
            .filter { it.kind == MutationKind.Expiry && it.payload.count == 5 }
        assertEquals("$label: no expiry write of the old record", emptyList<Any>(), oldExpiryWrites)
        assertNotNull("$label: the next PIN operation is admitted", process.submitPin(run.caller, run.purpose))
    }

    private companion object {
        /**
         * The residuals of a death with a debit that only memory held and whose confirmation had not succeeded. Both
         * belong to R-007/11.
         */
        val DEBIT_LOST = setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit)
    }
}
