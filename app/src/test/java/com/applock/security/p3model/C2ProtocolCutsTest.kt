package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Count-first C2 on the protocol model: the cuts DA01 to DA12 of the Option A cut table in the R-007 test plan, with
 * the contracts of sections 2 and 3 of the step 2 designs. Each cut runs for every caller and purpose, with a wrong, a
 * correct, and an unevaluated PIN ([CUT_RUNS]). A run with restarts is compared with its matched run without restarts.
 * The invariant checker runs after every step.
 */
class C2ProtocolCutsTest {

    @Test
    fun `DA01 - no PIN check and no fingerprint prompt is admitted before the lockout state is trusted`() {
        CUT_RUNS.forEach { run ->
            val world = c2World()
            val process = world.start(boot = null, readRecord = false)
            assertEquals("$run: Loading", Readiness.Loading, process.readiness())
            assertNull("$run: no PIN admission while Loading", process.submitPin(run.caller, run.purpose))
            assertNull("$run: no prompt while Loading", process.requestFingerprint(run.caller, run.purpose))
            process.failRecordRead()
            assertEquals("$run: Unavailable", Readiness.Unavailable, process.readiness())
            assertNull("$run: no PIN admission while Unavailable", process.submitPin(run.caller, run.purpose))
            process.readRecord()
            assertEquals("$run: Loading until the first boot-ID read", Readiness.Loading, process.readiness())
            assertNull("$run: no PIN admission before the boot ID", process.submitPin(run.caller, run.purpose))
            process.bootResult(KNOWN)
            assertEquals("$run: Ready", Readiness.Ready, process.readiness())
            assertEquals("$run: no check before Ready", 0, world.entries())
            val pin = process.admit(run)
            process.completeWrite(WriteEnd.ReturnTrue)
            process.finishCheck(run, pin)
            assertEquals(
                "$run: the first check gives the result events of count 1",
                expectedEffects(run, pin, 1),
                world.effectsOf(pin),
            )
        }
    }

    @Test
    fun `DA02 - a reservation write that fails before its commit starts no check and keeps the debit in memory`() {
        CUT_RUNS.forEach { run ->
            listOf(WriteEnd.ReturnFalse, WriteEnd.Throw).forEach { end ->
                val label = "$run, $end"
                val world = c2World()
                val process = world.start()
                val pin = process.admit(run)
                process.completeWrite(end)
                assertEquals("$label: storage keeps the old record", C0, world.storedRecord)
                assertEquals("$label: memory holds the debit", LockoutRecord(1), process.memory)
                val unavailable = world.indexOf { it == ModelEvent.StorageUnavailable(pin) }
                assertTrue("$label: the caller gets storage unavailable", unavailable >= 0)
                assertNull("$label: no admission before the debit is confirmed", process.submitPin())
                assertNull("$label: no fingerprint prompt before the debit is confirmed", process.requestFingerprint())
                process.runRetry()
                assertEquals("$label: the retry writes count 1", listOf(LockoutRecord(1)), process.queuedWrites)
                process.completeWrite(WriteEnd.ReturnTrue)
                assertTrue("$label: the acknowledged retry settles the operation", process.operation(pin).settled)
                assertEquals("$label: no check ever starts", 0, world.entries())
                assertEquals("$label: storage holds the debit", LockoutRecord(1), world.storedRecord)
                world.assertNoSecurityEvents(label)
                assertNotNull("$label: admission reopens", process.submitPin(run.caller, run.purpose))
            }
        }
    }

    @Test
    fun `DA02 - a death before the reservation commits leaves the old record, and the next process enforces it`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { world -> world.start().admit(run) }
            val restarted = runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            assertEquals("$run: storage keeps count 4", C4, runs.restarted.storedRecord)
            assertEquals("$run: the next process enforces count 4", C4, restarted.memory)
            assertEquals("$run: Ready", Readiness.Ready, restarted.readiness())
            assertEquals("$run: no check", 0, runs.restarted.entries())
            assertD3(D3Verdict.Passed, setOf(Residual.StorageBlockage), runs.compare())
        }
    }

    @Test
    fun `DA03 - a reservation that committed before a death stays consumed in the next process`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns()
            runs.inBoth { world ->
                world.start().admit(run)
                world.live.commitWrite()
            }
            val restarted = runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            assertEquals("$run: the next process reads the reservation", LockoutRecord(1), restarted.memory)
            assertEquals("$run: no check", 0, runs.restarted.entries())
            assertD3(D3Verdict.Passed, setOf(Residual.StorageBlockage), runs.compare())
            restarted.admit(run)
            assertEquals("$run: the next reservation writes count 2", listOf(LockoutRecord(2)), restarted.queuedWrites)
            runs.restarted.assertNoSecurityEvents("DA03 $run")
        }
    }

    @Test
    fun `DA03 - a cancellation before the reservation write returns starts no check, and the attempt is consumed`() {
        CUT_RUNS.forEach { run ->
            val world = c2World()
            val process = world.start()
            val pin = process.admit(run)
            process.cancel(pin)
            assertEquals("$run: the write continues", listOf(LockoutRecord(1)), process.queuedWrites)
            process.completeWrite(WriteEnd.ReturnTrue)
            assertEquals("$run: no check", 0, world.entries())
            assertTrue("$run: settled", process.operation(pin).settled)
            assertEquals("$run: the attempt is consumed", LockoutRecord(1), process.memory)
            assertEquals("$run: no result", emptyList<ModelEvent>(), world.effectsOf(pin))
        }
    }

    @Test
    fun `DA04 - a death during the check keeps the attempt and its lock in the next process`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { world -> reserveAtTheThreshold(world, run) }
            val world = runs.restarted
            assertEquals(
                "$run: the reservation's own lock keeps the process LockedOut",
                Readiness.LockedOut,
                world.live.readiness(),
            )
            assertEquals("$run: one verifier entry", 1, world.entries())
            val restarted = runs.inRestarted {
                it.kill()
                it.start()
            }
            assertEquals("$run: the next process reads count 5", 5, restarted.memory?.count)
            assertEquals("$run: the lock keeps its admission anchor", 30_000L, restarted.remainingMs())
            runs.inBoth { assertNull("$run: no PIN admission", it.live.submitPin(run.caller, run.purpose)) }
            world.assertNoSecurityEvents("DA04 $run")
            assertD3(D3Verdict.Passed, setOf(Residual.UnfinishedCheck), runs.compare())
        }
    }

    @Test
    fun `DA05 and DA06 - a result needs a write only when correct, and a restart enforces what storage holds`() {
        CUT_RUNS.forEach { run ->
            // Only a correct PIN has a reset write. It returns false, throws, or stays held (null).
            val resetEnds = if (run.pin == PinVariant.Correct) RESET_ENDS else listOf(null)
            resetEnds.forEach { end ->
                val label = "$run, reset write $end"
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                val (_, pin) = runs.inBoth { world -> acceptResult(world, run, end) }
                val world = runs.restarted
                val process = world.live
                assertEquals(
                    "$label: the check gives the result events of count 5 in one step",
                    expectedEffects(run, pin, 5),
                    world.effectsOf(pin),
                )
                val readiness = if (run.pin == PinVariant.Correct) Readiness.Ready else Readiness.LockedOut
                assertEquals("$label: $readiness after the result", readiness, process.readiness())
                if (run.pin == PinVariant.Wrong) {
                    assertEquals("$label: no outcome write", emptyList<LockoutRecord>(), process.queuedWrites)
                }
                assertEquals("$label: storage keeps the reservation", 5, world.storedRecord?.count)
                runs.inBoth { it.advance(10_000L) }
                val restarted = runs.inRestarted {
                    it.kill()
                    it.start()
                }
                // After a correct PIN, the reset did not persist, so the restart restores this stale count (R-007/4).
                val residual = if (run.pin == PinVariant.Correct) " (R-007/4)" else ""
                assertEquals("$label: the next process enforces count 5$residual", 5, restarted.memory?.count)
                assertEquals("$label: the lock keeps its admission anchor", 20_000L, restarted.remainingMs())
                val comparison = runs.compare()
                assertEquals("$label: the restart passes the D3 comparison", D3Verdict.Passed, comparison.verdict)
            }
        }
    }

    @Test
    fun `DA06 - after a reset that did not persist, the next reservation builds on the reset in memory`() {
        CUT_RUNS.filter { it.pin == PinVariant.Correct }.forEach { run ->
            listOf(WriteEnd.ReturnFalse, WriteEnd.Throw).forEach { end ->
                val label = "$run, $end"
                val world = c2World(C4)
                acceptResult(world, run, end)
                val process = world.live
                assertEquals("$label: storage keeps the reservation", 5, world.storedRecord?.count)
                val next = process.admit(run)
                assertEquals(
                    "$label: the next reservation queues count 1",
                    listOf(LockoutRecord(1)),
                    process.queuedWrites,
                )
                process.completeWrite(WriteEnd.ReturnTrue)
                assertEquals("$label: storage holds count 1 without a deadline", LockoutRecord(1), world.storedRecord)
                assertTrue("$label: the next check starts", process.operation(next).checkStarted)
            }
        }
    }

    @Test
    fun `DA07 - a reservation that commits and then reports failure is retried and counted once`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns()
            val (_, pin) = runs.inBoth { world -> commitThenReportFailure(world, run) }
            val world = runs.restarted
            assertTrue("$run: settled", world.live.operation(pin).settled)
            assertEquals("$run: one count for one attempt", LockoutRecord(1), world.storedRecord)
            assertEquals("$run: no check", 0, world.entries())
            val next = runs.inRestarted {
                it.kill()
                it.start()
            }
            assertEquals("$run: the next process reads count 1", LockoutRecord(1), next.memory)
            assertD3(D3Verdict.Passed, emptySet(), runs.compare())
        }
    }

    @Test
    fun `DA08 - C2 restarts submit no recovery write and charge an unfinished reservation once`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns()
            runs.inBoth { world ->
                world.start().admit(run)
                world.live.commitWrite()
            }
            runs.inRestarted { it.kill() }
            repeat(3) { restart ->
                val label = "$run, restart $restart"
                val process = runs.inRestarted { it.start() }
                assertEquals("$label: count 1", LockoutRecord(1), process.memory)
                assertEquals("$label: no recovery write", emptyList<LockoutRecord>(), process.queuedWrites)
                runs.inRestarted { it.kill() }
            }
            runs.restarted.assertNoSecurityEvents("DA08 $run")
            runs.inRestarted { it.start() }
            assertD3(D3Verdict.Passed, setOf(Residual.StorageBlockage), runs.compare())
        }
    }

    @Test
    fun `DA09 - a cancelled operation keeps its reservation consumed and gets no session, reset, or event`() {
        CUT_RUNS.forEach { run ->
            listOf(C0, C11).forEach { stored ->
                val label = "$run, stored $stored"
                val expected = minOf(stored.count + 1, Policy.CAP)
                val beforeClaim = c2World(stored)
                val first = beforeClaim.start()
                val early = first.admit(run)
                first.cancel(early)
                first.completeWrite(WriteEnd.ReturnTrue)
                assertEquals("$label: no check after a cancellation before the claim", 0, beforeClaim.entries())
                assertEquals("$label: the attempt is consumed", expected, first.memory?.count)
                assertEquals("$label: no result", emptyList<ModelEvent>(), beforeClaim.effectsOf(early))

                val afterClaim = c2World(stored)
                val second = afterClaim.start()
                val late = second.admit(run)
                second.completeWrite(WriteEnd.ReturnTrue)
                second.cancel(late)
                assertNull("$label: no admission while the cancelled check runs", second.submitPin())
                second.finishCheck(run, late)
                assertEquals(
                    "$label: the cancelled check gives no result",
                    emptyList<ModelEvent>(),
                    afterClaim.effectsOf(late),
                )
                assertEquals("$label: the attempt stays consumed", expected, second.memory?.count)
                val returned = run.pin != PinVariant.Unevaluated
                assertEquals("$label: settled once the check returned", returned, second.operation(late).settled)
            }
        }
    }

    @Test
    fun `DA10 - a reservation write that commits after its lock has ended still starts its check once`() {
        CUT_RUNS.forEach { run ->
            val world = c2World(C4)
            val process = world.start()
            val pin = process.admit(run)
            world.advance(60_000L)
            process.completeWrite(WriteEnd.ReturnTrue)
            assertEquals("$run: one check", 1, world.entries())
            val anchoredEnd = ModelClock.E0 + 30_000L
            val reserved = world.ledger.writesOf(pin).first().payload.deadline?.elapsedUntil
            assertEquals("$run: the reservation keeps the admission anchor", anchoredEnd, reserved)
            assertNull("$run: the observed expiry clears the deadline in memory", process.memory?.deadline)
            assertEquals("$run: Ready", Readiness.Ready, process.readiness())
            assertNull("$run: no admission while the check runs", process.submitPin())
            process.finishCheck(run, pin)
            assertEquals(
                "$run: the check gives the result events of count 5",
                expectedEffects(run, pin, 5),
                world.effectsOf(pin),
            )
            val next = process.submitPin(run.caller, run.purpose)
            assertEquals("$run: the next admission needs settlement", run.pin != PinVariant.Unevaluated, next != null)
        }
    }

    @Test
    fun `DA10 - a lock that ends during the check leaves the result accepted under the same rules`() {
        CUT_RUNS.forEach { run ->
            val world = c2World(C4)
            val pin = reserveAtTheThreshold(world, run)
            val process = world.live
            assertEquals("$run: LockedOut", Readiness.LockedOut, process.readiness())
            world.advance(31_000L)
            assertEquals("$run: Ready", Readiness.Ready, process.readiness())
            assertNull("$run: no admission while the check runs", process.submitPin())
            process.finishCheck(run, pin)
            assertEquals(
                "$run: the check gives the result events of count 5",
                expectedEffects(run, pin, 5),
                world.effectsOf(pin),
            )
            repeat(process.queuedWrites.size) { process.completeWrite(WriteEnd.ReturnTrue) }
            val stored = if (run.pin == PinVariant.Correct) C0 else LockoutRecord(5)
            assertEquals("$run: storage holds $stored after the queued writes", stored, world.storedRecord)
        }
    }

    @Test
    fun `DA11 - twenty restarts charge an unfinished reservation once and keep its anchor and duration`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { world -> reserveAtTheThreshold(world, run) }
            val world = runs.restarted
            runs.inRestarted { it.kill() }
            val deadline = checkNotNull(world.storedRecord?.deadline)
            repeat(20) { round ->
                val label = "$run, round $round"
                val process = runs.inRestarted { it.start() }
                assertEquals("$label: count 5", 5, process.memory?.count)
                val stored = world.storedRecord?.deadline
                assertTrue("$label: the original deadline, or none", stored == deadline || stored == null)
                val expected = maxOf(0L, deadline.elapsedUntil - world.clock.elapsedMs)
                assertEquals(
                    "$label: the remaining time follows the stored deadline, or is 0 without one",
                    if (stored == null) 0L else expected,
                    process.remainingMs(),
                )
                if (process.readiness() != Readiness.Ready) {
                    val admitted = runs.submitPin(run.caller, run.purpose)
                    assertEquals("$label: both runs deny the PIN before Ready", null to null, admitted)
                }
                runs.inRestarted {
                    // The lock ends in round 15: that round dies before the expiry write commits, the next one after.
                    if (process.queuedWrites.isNotEmpty() && round > 15) process.commitWrite()
                    it.kill()
                }
                runs.inBoth { it.advance(2_000L) }
            }
            assertEquals("$run: one verifier entry in all", 1, world.entries())
            world.assertNoSecurityEvents("DA11 $run")
            runs.inRestarted { it.start() }
            val comparison = runs.compare()
            assertEquals("$run: the twenty restarts pass the D3 comparison", D3Verdict.Passed, comparison.verdict)
        }
    }

    @Test
    fun `DA12 - no fingerprint prompt or success is accepted until the PIN operation is settled`() {
        CUT_RUNS.forEach { run ->
            val other = Caller.entries.first { it != run.caller }
            // No fingerprint confirms a PIN change (D2 point 7), so the prompts of that run are for SELF.
            val promptPurpose = run.purpose.takeUnless { it.kind == PurposeKind.PinChange } ?: Purpose.SELF
            val world = c2World()
            val process = world.start()
            val earlyPrompt = checkNotNull(process.requestFingerprint(other, promptPurpose))
            val pin = process.admit(run)
            assertNull("$run: no prompt while reserving", process.requestFingerprint(other, promptPurpose))
            process.fingerprintSuccess(earlyPrompt)
            process.completeWrite(WriteEnd.ReturnTrue)
            assertNull("$run: no prompt while checking", process.requestFingerprint(other, promptPurpose))
            process.cancel(pin)
            assertNull("$run: no prompt while unsettled", process.requestFingerprint(other, promptPurpose))
            process.finishCheck(run, pin)
            process.fingerprintSuccess(earlyPrompt)
            val earlyEffects = world.effectsOf(earlyPrompt)
            assertEquals("$run: the invalidated prompt stays rejected", emptyList<ModelEvent>(), earlyEffects)
            val prompt = process.requestFingerprint(other, promptPurpose)
            if (run.pin == PinVariant.Unevaluated) {
                assertNull("$run: no prompt while the check has not returned", prompt)
            } else {
                process.fingerprintSuccess(checkNotNull(prompt))
                val session = ModelEvent.Session(prompt, other, promptPurpose)
                assertTrue("$run: the new prompt grants its session", world.effectsOf(prompt).contains(session))
                assertEquals("$run: a fingerprint leaves PIN accounting unchanged", LockoutRecord(1), process.memory)
            }
        }
    }

    /**
     * Starts a process on stored count 4 and admits the PIN operation of [run]. Its reservation returns true, so its
     * check runs under its own lock. Returns the operation ID.
     */
    private fun reserveAtTheThreshold(world: ModelWorld, run: CutRun): Int {
        val pin = world.start().admit(run)
        world.live.completeWrite(WriteEnd.ReturnTrue)
        return pin
    }

    /** As [reserveAtTheThreshold], then the check ends as [run] states, and the reset write ends as [end]. */
    private fun acceptResult(world: ModelWorld, run: CutRun, end: WriteEnd?): Int {
        val pin = reserveAtTheThreshold(world, run)
        world.live.finishCheck(run, pin)
        if (end != null) world.live.completeWrite(end)
        return pin
    }

    /** The reservation commits and reports false, its retry commits and throws, and the next retry returns true. */
    private fun commitThenReportFailure(world: ModelWorld, run: CutRun): Int {
        val process = world.start()
        val pin = process.admit(run)
        process.completeWrite(WriteEnd.CommitThenFalse)
        assertEquals("$run: storage holds the reservation", LockoutRecord(1), world.storedRecord)
        assertEquals("$run: memory holds the reservation", LockoutRecord(1), process.memory)
        process.runRetry()
        process.completeWrite(WriteEnd.CommitThenThrow)
        process.runRetry()
        process.completeWrite(WriteEnd.ReturnTrue)
        return pin
    }

    private companion object {
        val RESET_ENDS = listOf(WriteEnd.ReturnFalse, WriteEnd.Throw, null)
    }
}
