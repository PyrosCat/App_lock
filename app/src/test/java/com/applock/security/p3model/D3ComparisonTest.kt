package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The verdict rules of the D3 comparison (section 3.4 of the step 2 designs). The departures that each restart caused
 * must stay within what its adopted residual occurrences permit, and each extra verifier entry needs a cover inside
 * the window of one of them. A storage blockage covers any number of entries while the matched process stays
 * blocked. An unfinished check covers one entry until the matched check returns. A lost debit permits its count and
 * lock time, and it covers one entry until a reset or an idle state that both runs hold. R-007/13 is proposed, so a
 * departure at a restart with R-007/13 fails.
 */
@Suppress("LargeClass") // one test suite of one comparison: each case checks one of its rules
class D3ComparisonTest {

    @Test
    fun `a run without a departure passes, whatever its residuals`() {
        val lost = effect(occurrences = listOf(ResidualOccurrence(Residual.LostReplacement, 1)))
        listOf(emptyList(), listOf(lost)).forEach { effects ->
            assertEquals("effects $effects: Passed", D3Verdict.Passed, comparison(effects = effects).verdict)
        }
    }

    @Test
    fun `a residual permits each measure up to its own amount`() {
        val debit = ResidualOccurrence(Residual.MemoryOnlyDebit, 1, entries = 1, capacity = 1, delayMs = 20_000L)
        val earlier = ResidualOccurrence(Residual.EarlierAdmission, 1, entries = 1, delayMs = 5_000L)
        val blockage = ResidualOccurrence(Residual.StorageBlockage, 1, entries = null)
        val cases = listOf(
            Triple(ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1), effect(entries = 1), true),
            Triple(ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1), effect(entries = 2), false),
            Triple(blockage, effect(entries = 3), true),
            Triple(blockage, effect(capacity = 1), false),
            Triple(blockage, effect(delayMs = 1L), false),
            Triple(debit, effect(entries = 1, capacity = 1), true),
            Triple(debit, effect(entries = 2), false),
            Triple(ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1), effect(capacity = 1), false),
            Triple(ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1), effect(delayMs = 1L), false),
            Triple(debit, effect(capacity = 1, delayMs = 20_000L), true),
            Triple(debit, effect(capacity = 2), false),
            Triple(debit, effect(delayMs = 20_001L), false),
            Triple(earlier, effect(entries = 1, delayMs = 5_000L), true),
            Triple(earlier, effect(capacity = 1), false),
        )
        cases.forEach { (occurrence, measuredEffect, permitted) ->
            val run = measuredEffect.copy(occurrences = listOf(occurrence))
            val measured = comparison(
                extraEntries = run.extraEntries,
                restoredCapacity = run.restoredCapacity,
                removedDelayMs = run.removedDelayMs,
                effects = listOf(run),
            )
            val expected = if (permitted) D3Verdict.AdoptedDeparture else D3Verdict.Failed
            assertEquals("$occurrence with $measuredEffect: $expected", expected, measured.verdict)
        }
    }

    @Test
    fun `a residual occurrence refuses a number of entries that its residual does not permit`() {
        val cases = mapOf(
            Residual.StorageBlockage to (listOf(0, 1) to "no fixed number of entries"),
            Residual.ProviderRecovery to (listOf(1) to "no fixed number of entries"),
            Residual.MemoryOnlyDebit to (listOf(null, 0, 2) to "one entry"),
            Residual.EarlierAdmission to (listOf(null, 2) to "one entry"),
            Residual.UnfinishedCheck to (listOf(null, 0) to "one entry for each unfinished check"),
            Residual.LostReplacement to (listOf(null, 1) to "no entry"),
        )
        cases.forEach { (residual, case) ->
            val (counts, permitted) = case
            counts.forEach { entries ->
                val thrown = assertThrows(IllegalArgumentException::class.java) {
                    ResidualOccurrence(residual, 1, entries = entries)
                }
                val refusal = "a $residual occurrence permits $permitted"
                assertEquals("$residual with entries $entries: the occurrence is refused", refusal, thrown.message)
            }
        }
    }

    @Test
    fun `a residual of one restart does not excuse the departure of another restart`() {
        val unused = effect(occurrences = listOf(ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1)))
        val later = effect(restart = 2, entries = 1)
        val measured = comparison(extraEntries = 1, effects = listOf(unused, later))
        assertEquals("restart 2's extra entry fails D3, whatever restart 1 permits", D3Verdict.Failed, measured.verdict)
    }

    @Test
    fun `a departure that no restart caused fails`() {
        val beforeRestarts = comparison(extraEntries = 1, entriesBeforeRestarts = 1)
        assertEquals("an extra entry before the first restart fails D3", D3Verdict.Failed, beforeRestarts.verdict)
        val noEffect = comparison(restoredCapacity = 1, effects = listOf(effect()))
        assertEquals("a restored capacity that no restart caused fails D3", D3Verdict.Failed, noEffect.verdict)
    }

    @Test
    fun `a final difference that no restart removed is explained only by an extra reset`() {
        val unfinished = listOf(ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1))
        val oneEntry = effect(entries = 1, occurrences = unfinished)
        val wrong = comparison(extraEntries = 1, restoredCapacity = 1, effects = listOf(oneEntry))
        assertEquals("an extra wrong PIN explains no restored capacity", D3Verdict.Failed, wrong.verdict)
        val correct = wrong.copy(extraResets = 1, resetCapacity = 1)
        assertEquals("an extra reset explains its restored capacity", D3Verdict.AdoptedDeparture, correct.verdict)
    }

    @Test
    fun `each final measure stays within the restarts' amount of that measure`() {
        val earlier = ResidualOccurrence(Residual.EarlierAdmission, 1, entries = 1, delayMs = 5_000L)
        val delayOnly = effect(entries = 1, delayMs = 5_000L, occurrences = listOf(earlier))
        val debit = ResidualOccurrence(Residual.MemoryOnlyDebit, 1, entries = 1, capacity = 1)
        val capacityOnly = effect(capacity = 1, occurrences = listOf(debit))
        val delayAsCapacity = comparison(extraEntries = 1, restoredCapacity = 1, effects = listOf(delayOnly))
        assertEquals("a removed delay explains no restored capacity", D3Verdict.Failed, delayAsCapacity.verdict)
        val moreDelay = comparison(extraEntries = 1, removedDelayMs = 20_000L, effects = listOf(delayOnly))
        assertEquals("5,000 ms that a restart removed explain no 20,000 ms", D3Verdict.Failed, moreDelay.verdict)
        val capacityAsDelay = comparison(restoredCapacity = 1, removedDelayMs = 1_000L, effects = listOf(capacityOnly))
        assertEquals("a restored attempt explains no removed delay", D3Verdict.Failed, capacityAsDelay.verdict)
        val sameDelay = comparison(extraEntries = 1, removedDelayMs = 5_000L, effects = listOf(delayOnly))
        assertEquals("the delay that the restart removed is permitted", D3Verdict.AdoptedDeparture, sameDelay.verdict)
        val sameCapacity = comparison(restoredCapacity = 1, effects = listOf(capacityOnly))
        val permitted = D3Verdict.AdoptedDeparture
        assertEquals("the attempt that the restart restored is permitted", permitted, sameCapacity.verdict)
    }

    @Test
    fun `an extra reset explains a final difference only when storage held it at the restart (R-007_4)`() {
        listOf(WriteEnd.ReturnTrue to 1, WriteEnd.ReturnFalse to 0).forEach { (resetEnd, held) ->
            val label = "reset write $resetEnd"
            val runs = MatchedRuns()
            val second = runs.restartDuringHeldCheck()
            val pin = runs.startCheckOnlyIn(runs.restarted)
            runs.inRestarted { world ->
                second.returnCheck(pin, correct = true)
                second.completeWrite(resetEnd)
                world.kill()
                world.start()
            }
            val comparison = runs.compare()
            assertEquals("$label: extra resets that still hold", held, comparison.extraResets)
            assertEquals("$label: capacity that the held reset restores", held, comparison.restoredCapacity)
            assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
        }
    }

    @Test
    fun `an extra entry counts at its time, even when the matched run catches up later or in a later cut`() {
        val cases = listOf(1 to D3Verdict.AdoptedDeparture, 2 to D3Verdict.Failed)
        cases.forEach { (extra, verdict) ->
            listOf(10_000L, 0L).forEach { catchUpDelay ->
                val label = "$extra extra entries, catch-up after $catchUpDelay ms"
                val runs = MatchedRuns()
                val (heldPin, _) = runs.inBoth { world -> world.start().startCheck() }
                runs.inRestarted { world ->
                    world.kill()
                    world.start()
                }
                var restartedPin = runs.startCheckOnlyIn(runs.restarted)
                repeat(extra - 1) {
                    restartedPin = runs.nextWrongCheckIn(runs.restarted, restartedPin)
                }
                runs.inBoth { world -> world.advance(catchUpDelay) }
                var matchedPin = heldPin
                repeat(extra) {
                    matchedPin = runs.nextWrongCheckIn(runs.matched, matchedPin)
                }
                val comparison = runs.compare()
                val offset = "$label: the matched entries for other requests offset no extra entry"
                assertEquals(offset, extra, comparison.extraEntries)
                val added = comparison.effects.single().extraEntries
                assertEquals("$label: the restart added them before the catch-up", extra, added)
                assertD3(verdict, setOf(Residual.UnfinishedCheck), comparison)
            }
        }
    }

    @Test
    fun `a request after a restart gives an extra entry only while the matched check still runs`() {
        val (whileRunning, afterReturn) = listOf(false, true).map { matchedReturnsFirst ->
            val runs = MatchedRuns()
            val (heldPin, _) = runs.inBoth { world -> world.start().startCheck() }
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            if (matchedReturnsFirst) {
                runs.inMatched { it.live.returnCheck(heldPin, correct = false) }
                val (matchedPin, restartedPin) = runs.submitPin()
                assertTrue("both runs admit the PIN", matchedPin != null && restartedPin != null)
                runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            } else {
                runs.startCheckOnlyIn(runs.restarted)
                runs.inMatched { it.live.returnCheck(heldPin, correct = false) }
            }
            runs.compare()
        }
        assertEquals("the restart added one entry while the matched check ran", 1, whileRunning.extraEntries)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), whileRunning)
        assertEquals("no extra entry when both runs admit the request", 0, afterReturn.effects.single().extraEntries)
        assertD3(D3Verdict.Passed, setOf(Residual.UnfinishedCheck), afterReturn)
    }

    @Test
    fun `an extra entry stays extra when the matched run begins the same request in a later step`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        val (matchedPin, restartedPin) = runs.submitPin()
        assertTrue("both runs admit the PIN", matchedPin != null && restartedPin != null)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inBoth { it.advance(10_000L) }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val comparison = runs.compare()
        assertEquals("one extra entry, from the check that began 10 s earlier", 1, comparison.extraEntries)
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("no residual covers the earlier entry", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, emptySet(), comparison)
    }

    /**
     * Point 4 of decision record section 11 records this case as an unresolved finding. Both runs accept a correct
     * PIN, and restart 1 loses the pending reset write. The next reservation write of the run with restarts then runs
     * first, so the check of the next request begins there in the step that completes the matched reset write.
     */
    @Test
    fun `a lost pending reset write lets the next check begin before the matched check, so D3 fails (unresolved)`() {
        val runs = MatchedRuns()
        runs.lostResetBeforeNextPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val comparison = runs.compare()
        assertEquals("the matched run checked both PINs", 2, runs.matched.entries())
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("no adopted residual covers the earlier check", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, emptySet(), comparison)
    }

    /**
     * Point 4 of decision record section 11, with both checks in one step: the check of the run with restarts begins,
     * both clocks move 10 s, and then the matched check begins.
     */
    @Test
    fun `a check that begins 10 s before the matched check in the same step is an extra entry`() {
        val runs = MatchedRuns()
        runs.lostResetBeforeNextPin()
        runs.inBoth { world ->
            world.live.completeWrite(WriteEnd.ReturnTrue)
            world.advance(10_000L)
            if (world === runs.matched) world.live.completeWrite(WriteEnd.ReturnTrue)
        }
        val cuts = listOf(runs.matched, runs.restarted).map { it.ledger.verifierEntries().last().cut }
        assertEquals("both checks begin in one step", cuts.first(), cuts.last())
        val comparison = runs.compare()
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("the earlier check is extra", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, emptySet(), comparison)
    }

    /** Both runs accept a correct PIN, restart 1 loses the pending reset write, and both runs admit the next PIN. */
    private fun MatchedRuns.lostResetBeforeNextPin() {
        inBoth { it.start() }
        val first = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        returnChecks(first, correct = true)
        inRestarted { world ->
            world.kill()
            world.start()
        }
        submitPin()
    }

    @Test
    fun `two verifier entries of one run in one step count as two extra entries, as in two steps`() {
        val oneStep = MatchedRuns()
        oneStep.restartDuringHeldCheck()
        // Two requests reach both runs in one step. Only the restarted process admits them, one after the other.
        oneStep.inBoth { world ->
            val process = world.live
            process.submitPin()?.let { first ->
                process.completeWrite(WriteEnd.ReturnTrue)
                process.returnCheck(first, correct = false)
            }
            process.submitPin()?.let { process.completeWrite(WriteEnd.ReturnTrue) }
        }
        val twoSteps = MatchedRuns()
        twoSteps.restartDuringHeldCheck()
        twoSteps.nextWrongCheckIn(twoSteps.restarted, twoSteps.startCheckOnlyIn(twoSteps.restarted))
        listOf("one step" to oneStep, "two steps" to twoSteps).forEach { (label, runs) ->
            val comparison = runs.compare()
            val unexplained = listOf("restart 1: ExtraEntries 2, permitted 1")
            val message = "$label: the unfinished check covers one of two extra entries"
            assertEquals(message, unexplained, comparison.unexplained)
            assertD3(D3Verdict.Failed, setOf(Residual.UnfinishedCheck), comparison)
        }
    }

    @Test
    fun `a schedule refuses an event outside its steps, a request to one run, and worlds that already have events`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.restarted.kill()
        assertThrows(IllegalStateException::class.java) { runs.compare() }
        assertThrows(IllegalStateException::class.java) { runs.inMatched { it.live.startCheck() } }
        val oneSided = MatchedRuns()
        oneSided.inBoth { it.start() }
        assertThrows(IllegalStateException::class.java) { oneSided.inMatched { it.live.submitPin() } }
        val branched = MatchedRuns()
        branched.inBoth { it.start() }
        val matchedOnly = { world: ModelWorld -> if (world === branched.matched) world.live.submitPin() }
        assertThrows(IllegalStateException::class.java) { branched.inBoth(matchedOnly) }
        val started = c2World()
        started.start()
        assertThrows(IllegalArgumentException::class.java) { MatchedRuns(started, c2World()) }
    }

    @Test
    fun `a step of one run refuses a change of the other run`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        val bothTick = { world: ModelWorld ->
            runs.matched.live.tick()
            world.live.tick()
        }
        val thrown = assertThrows(IllegalStateException::class.java) { runs.inRestarted(bothTick) }
        val refusal = "a step of one run leaves the other run unchanged"
        assertEquals("the schedule refuses the step", refusal, thrown.message)
    }

    @Test
    fun `a schedule refuses a restart or a later process start in a step of both runs`() {
        val refusal = "each restart and each later process start are steps of the run with restarts only"
        val restarted = MatchedRuns()
        restarted.inBoth { it.start() }
        val restart = { world: ModelWorld ->
            if (world === restarted.restarted) {
                world.kill()
                world.start()
            }
        }
        val thrown = assertThrows(IllegalStateException::class.java) { restarted.inBoth(restart) }
        assertEquals("the schedule refuses a restart in a step of both runs", refusal, thrown.message)
        val started = MatchedRuns()
        started.inBoth { it.start() }
        started.inRestarted { it.kill() }
        val laterStart = { world: ModelWorld -> if (world === started.restarted) world.start() }
        val thrownStart = assertThrows(IllegalStateException::class.java) { started.inBoth(laterStart) }
        assertEquals("the schedule refuses a later start in a step of both runs", refusal, thrownStart.message)
    }

    @Test
    fun `a schedule refuses corresponding writes that end differently, even in different steps`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.submitPin()
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnFalse) }
        val thrown = assertThrows(IllegalStateException::class.java) {
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        }
        val refusal = "corresponding writes of both runs commit alike and return the same result"
        assertEquals("the schedule refuses the second write", refusal, thrown.message)
        assertThrows(IllegalStateException::class.java) { runs.inBoth { it.advance(1_000L) } }
    }

    @Test
    fun `a schedule classifies each write as matched, pending, killed before its return, or in one run only`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        val first = runs.submitPin()
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val waiting = "the returned matched write waits for its counterpart"
        assertEquals(waiting, mapOf(1 to WriteMatch.Pending), runs.writeMatches(runs.matched))
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val matched = "the write returned alike in both runs"
        assertEquals(matched, mapOf(1 to WriteMatch.Matched), runs.writeMatches(runs.restarted))
        runs.returnChecks(first, correct = true)
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val killed = mapOf(1 to WriteMatch.Matched, 2 to WriteMatch.KilledBeforeReturn)
        val counterpartDied = "the counterpart of the matched reset write died before returning"
        assertEquals(counterpartDied, killed, runs.writeMatches(runs.matched))
        val died = "the reset write of the run with restarts died before returning"
        assertEquals(died, killed, runs.writeMatches(runs.restarted))
        val unique = MatchedRuns()
        unique.restartDuringHeldCheck()
        unique.startCheckOnlyIn(unique.restarted)
        val restartedOnly = mapOf(1 to WriteMatch.Matched, 2 to WriteMatch.OneRunOnly)
        val oneRun = "the second write of the run with restarts has no counterpart"
        assertEquals(oneRun, restartedOnly, unique.writeMatches(unique.restarted))
    }

    /**
     * Only the matched run writes the expiry of the lock that restart 1 lost ([restartLosesLock]). Later both runs
     * write the expiry of a D1 replacement lock, and those two writes pair. In the first case, the earlier expiry
     * returns false, and both later writes return true. In the second case, the earlier expiry returns true, and the
     * later writes end differently.
     */
    @Test
    fun `expiry writes pair by the lock that they end, even after an expiry that only one run wrote`() {
        val alike = MatchedRuns(c2World(C4), c2World(C4))
        alike.expiryOfReplacementLock(earlierEnd = WriteEnd.ReturnFalse)
        alike.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val paired = mapOf(
            1 to WriteMatch.Matched,
            2 to WriteMatch.OneRunOnly,
            3 to WriteMatch.OneRunOnly,
            4 to WriteMatch.Matched,
            5 to WriteMatch.Matched,
        )
        val matchedWrites = "every matched write pairs, except the retry of the lost debit and the expiry of its lock"
        assertEquals(matchedWrites, paired, alike.writeMatches(alike.matched))
        val differ = MatchedRuns(c2World(C4), c2World(C4))
        differ.expiryOfReplacementLock(earlierEnd = WriteEnd.ReturnTrue)
        differ.inMatched { it.live.completeWrite(WriteEnd.ReturnFalse) }
        val thrown = assertThrows(IllegalStateException::class.java) {
            differ.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        }
        val refusal = "corresponding writes of both runs commit alike and return the same result"
        assertEquals("the schedule refuses the expiry write that commits in one run only", refusal, thrown.message)
    }

    /**
     * After [replacementOfOneRunFirst], both later replacement writes pair. In the first case, both return true. In
     * the second case, only the matched write commits.
     */
    @Test
    fun `replacement writes pair by the record that they replace, even after a replacement that only one run wrote`() {
        val alike = replacementOfOneRunFirst()
        alike.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val paired = mapOf(1 to WriteMatch.OneRunOnly, 2 to WriteMatch.Matched)
        val restartedWrites = "only the later replacement of the run with restarts has a counterpart"
        assertEquals(restartedWrites, paired, alike.writeMatches(alike.restarted))
        val differ = replacementOfOneRunFirst()
        val thrown = assertThrows(IllegalStateException::class.java) {
            differ.inRestarted { it.live.completeWrite(WriteEnd.ReturnFalse) }
        }
        val refusal = "corresponding writes of both runs commit alike and return the same result"
        assertEquals("the schedule refuses the replacement write that commits in one run only", refusal, thrown.message)
    }

    /**
     * A supplied invalid next read reaches only the process that restart 1 starts, so only the run with restarts
     * begins a D1 replacement, which commits. Later a supplied invalid record gives both runs a replacement, and the
     * matched replacement write returns true. Returns the schedule.
     */
    private fun replacementOfOneRunFirst(): MatchedRuns {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.inBoth { it.supplyNextRead(RecordInput.Invalid) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inBoth { it.live.supplyRecordInput(RecordInput.Invalid) }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        return runs
    }

    /**
     * After [restartLosesLock], whose matched expiry write ends with [earlierEnd], a supplied invalid record gives
     * both runs a D1 replacement, which both runs commit. Then the replacement lock ends, so each run submits the
     * expiry write of that lock.
     */
    private fun MatchedRuns.expiryOfReplacementLock(earlierEnd: WriteEnd) {
        restartLosesLock(earlierEnd)
        inBoth { it.live.supplyRecordInput(RecordInput.Invalid) }
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inBoth { it.advance(Policy.MAX_MS) }
    }

    /**
     * After [replacementOfOneRunFirst], the later replacement of the run with restarts returns true. It started at the
     * same moment as the earlier one, so both replacement locks of that run end at one deadline. After that deadline,
     * the expiry write returns true in the matched run and false in the other.
     */
    @Test
    fun `expiry writes of replacement locks pair by their replacement, even when two replacements share a deadline`() {
        val runs = replacementOfOneRunFirst()
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val replacements = runs.restarted.ledger.events<ModelEvent.WriteSubmitted>()
            .filter { it.kind == MutationKind.Replacement }
        val deadlines = replacements.map { it.payload.deadline }.toSet()
        assertEquals("both replacements of the run with restarts end at one deadline", 1, deadlines.size)
        runs.inBoth { it.advance(Policy.MAX_MS) }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val thrown = assertThrows(IllegalStateException::class.java) {
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnFalse) }
        }
        val refusal = "corresponding writes of both runs commit alike and return the same result"
        assertEquals("the schedule refuses the expiry write that commits in one run only", refusal, thrown.message)
    }

    /** Both runs start a check that stays held. Then only the run with restarts restarts. Returns its new process. */
    private fun MatchedRuns.restartDuringHeldCheck(): ModelProcess {
        inBoth { world -> world.start().startCheck() }
        return inRestarted { world ->
            world.kill()
            world.start()
        }
    }

    /**
     * In [world], the check of operation [running] returns a wrong PIN. Then the caller submits a PIN to both runs, and
     * only [world] admits it, because the check of the other run still runs. Returns the new operation ID.
     */
    private fun MatchedRuns.nextWrongCheckIn(world: ModelWorld, running: Int): Int {
        inOnly(world) { it.live.returnCheck(running, correct = false) }
        return startCheckOnlyIn(world)
    }

    @Test
    fun `a D1 replacement after a reset supersedes it, so the reset explains nothing`() {
        val runs = MatchedRuns()
        val second = runs.restartDuringHeldCheck()
        val pin = runs.startCheckOnlyIn(runs.restarted)
        runs.inRestarted { second.returnCheck(pin, correct = true) }
        runs.inBoth { it.live.supplyRecordInput(RecordInput.Invalid) }
        // The reset write of the restarted process fails. Then the replacement write of each run returns true.
        runs.inRestarted { second.completeWrite(WriteEnd.ReturnFalse) }
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        assertEquals("storage holds the replacement", Policy.CAP, runs.restarted.storedRecord?.count)
        val comparison = runs.compare()
        assertEquals("no extra reset holds", 0, comparison.extraResets)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `a reset holds again after a restart when the replacement that superseded it in memory never committed`() {
        val runs = MatchedRuns()
        val second = runs.restartDuringHeldCheck()
        val pin = runs.startCheckOnlyIn(runs.restarted)
        runs.inRestarted {
            second.returnCheck(pin, correct = true)
            second.completeWrite(WriteEnd.ReturnTrue)
        }
        runs.inBoth { it.live.supplyRecordInput(RecordInput.Invalid) }
        val replacing = runs.compare()
        assertEquals("the pending replacement supersedes the reset in memory", 0, replacing.extraResets)
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        assertEquals("storage holds the reset", C0, runs.restarted.storedRecord)
        val comparison = runs.compare()
        assertEquals("the reset that storage holds", 1, comparison.extraResets)
        assertD3(D3Verdict.Failed, setOf(Residual.UnfinishedCheck, Residual.LostReplacement), comparison)
    }

    @Test
    fun `an extra correct PIN after an unfinished check explains the capacity that its reset restored`() {
        val runs = MatchedRuns()
        val next = runs.restartDuringHeldCheck()
        val pin = runs.startCheckOnlyIn(runs.restarted)
        runs.inRestarted { next.returnCheck(pin, correct = true) }
        val comparison = runs.compare()
        assertEquals("the reset restores one attempt at the comparison", 1, comparison.restoredCapacity)
        assertEquals("one extra reset that holds", 1, comparison.extraResets)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `an extra reset explains the later ladder difference that its cleared count causes`() {
        val runs = MatchedRuns()
        runs.extraResetOfCount2()
        repeat(4) { runs.sharedPin(correct = false) }
        val comparison = runs.compare()
        assertEquals("the matched run is at count 5 and the restarted run at 4", 1, comparison.restoredCapacity)
        assertEquals("only the matched run starts the lock of count 5", Policy.BASE_MS, comparison.removedDelayMs)
        assertEquals("the cleared count 2 explains up to 2 attempts", 2, comparison.resetCapacity)
        assertEquals("the carried count 6 explains up to its 60 s lock", 2 * Policy.BASE_MS, comparison.resetDelayMs)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `an extra reset explains the lock of a later debit before its check returns`() {
        val runs = MatchedRuns()
        val pins = runs.debitsOfCount5And4(WriteEnd.ReturnTrue)
        val held = runs.compare()
        assertEquals("only the matched run starts the lock of count 5", Policy.BASE_MS, held.removedDelayMs)
        assertEquals("the carried count 6 explains up to its 60 s lock", 2 * Policy.BASE_MS, held.resetDelayMs)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), held)
        runs.returnChecks(pins, correct = false)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), runs.compare())
    }

    @Test
    fun `an extra reset explains the lock of a later debit whose reservation returns false`() {
        val runs = MatchedRuns()
        runs.debitsOfCount5And4(WriteEnd.ReturnFalse) // row 4: the debit stays in memory, and no check follows
        val comparison = runs.compare()
        assertEquals("only the matched run starts the lock of count 5", Policy.BASE_MS, comparison.removedDelayMs)
        assertEquals("the carried count 6 explains up to its 60 s lock", 2 * Policy.BASE_MS, comparison.resetDelayMs)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `an extra reset explains nothing after a reset that both runs hold, so later lost debits fail the run`() {
        var startedProcesses = 0
        // From its third process on, the run with restarts debits no PIN: a defect that starts after the shared reset.
        val restarted = faultyReservationWorld(C0) {
            if (++startedProcesses < 3) C2Design() else reserveNoDebit()
        }
        val runs = MatchedRuns(restarted = restarted)
        runs.extraResetOfCount2()
        runs.sharedPin(correct = true)
        assertEquals("the shared reset ends what the extra reset explains", 0, runs.compare().resetCapacity)
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        repeat(2) { runs.sharedPin(correct = false) }
        val comparison = runs.compare()
        assertEquals("the matched run is at count 2 and the restarted run at 0", 2, comparison.restoredCapacity)
        assertEquals("the extra reset explains no capacity", 0, comparison.resetCapacity)
        assertD3(D3Verdict.Failed, setOf(Residual.UnfinishedCheck), comparison)
    }

    @Test
    fun `a restart explains nothing after a reset that both runs hold, so a later lost debit fails the run`() {
        var startedProcesses = 0
        // From its third process on, the run with restarts debits no PIN: a defect that starts after the shared reset.
        val restarted = faultyReservationWorld(C0) {
            if (++startedProcesses < 3) C2Design() else reserveNoDebit()
        }
        val runs = MatchedRuns(restarted = restarted)
        runs.inBoth { it.start() }
        val first = runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnFalse) }
        runs.inRestarted { world -> // the restart loses the debit that only memory held
            world.kill()
            world.start()
        }
        runs.inMatched { it.live.runRetry() }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inMatched { it.live.returnCheck(checkNotNull(first.first), correct = false) }
        runs.sharedPin(correct = true)
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.sharedPin(correct = false)
        val comparison = runs.compare()
        assertEquals("restart 1 keeps the capacity that it restored", 1, comparison.effects.first().restoredCapacity)
        assertEquals("the matched run is at count 1 and the restarted run at 0", 1, comparison.restoredCapacity)
        val unexplained = "capacity 1 differs, and the restarts after the last reset or idle state that both runs " +
            "held restored 0"
        assertTrue("the unexplained differences include \"$unexplained\"", unexplained in comparison.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
    }

    @Test
    fun `a restart before a reset that both runs held explains nothing after a later D1 replacement`() {
        val defect = "lock time 30000 ms differs, and the restarts after the last reset or idle state that both runs " +
            "held removed 0 ms"
        listOf(false, true).forEach { sameStep ->
            val lostLock = replacementAfterSharedReset(lostLock = true, sameStep)
            val removed = lostLock.effects.first().removedDelayMs
            assertEquals("same step $sameStep: restart 1 keeps the lock time that it removed", 30_000L, removed)
            val afterRestart2 = lostLock.earlierCuts.first { it.restarts == 2 }.clearedRestarts
            assertEquals("same step $sameStep: the shared reset clears restart 1", 1, afterRestart2)
            val idleMessage = "same step $sameStep: the idle state after the replacement lock clears both restarts"
            assertEquals(idleMessage, 2, lostLock.clearedRestarts)
            val includes = "same step $sameStep: the unexplained differences include \"$defect\""
            assertTrue(includes, defect in lostLock.unexplained)
            assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), lostLock)
        }
        val control = replacementAfterSharedReset(lostLock = false)
        assertEquals("without a lost lock, restart 1 removes no lock time", 0L, control.effects.first().removedDelayMs)
        assertD3(D3Verdict.Failed, emptySet(), control)
    }

    @Test
    fun `a restart before a reset that both runs held explains nothing after a later restart loses that reset`() {
        val runs = MatchedRuns(c2World(C4), c2World(C4))
        runs.restartLosesLock()
        val shared = runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.returnChecks(shared, correct = true)
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // only the matched reset write commits
        assertEquals("the shared reset clears restart 1", 1, runs.compare().clearedRestarts)
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        val comparison = runs.compare()
        val removed = comparison.effects.first().removedDelayMs
        assertEquals("restart 1 keeps the lock time that it removed", 30_000L, removed)
        assertEquals("restart 1 stays cleared after restart 2 loses the shared reset", 1, comparison.clearedRestarts)
    }

    @Test
    fun `an extra reset before a reset that both runs held explains nothing after a restart loses that reset`() {
        var startedProcesses = 0
        // From its third process on, the run with restarts debits no PIN: a defect after the lost shared reset.
        val restarted = faultyReservationWorld(C0) {
            if (++startedProcesses < 3) C2Design() else reserveNoDebit()
        }
        val runs = MatchedRuns(restarted = restarted)
        runs.extraResetOfCount2()
        val shared = runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.returnChecks(shared, correct = true)
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // only the matched reset write commits
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        repeat(2) { runs.sharedPin(correct = false) }
        val comparison = runs.compare()
        assertEquals("the matched run is at count 2 and the restarted run at 1", 1, comparison.restoredCapacity)
        assertEquals("the extra reset explains no capacity", 0, comparison.resetCapacity)
        assertD3(D3Verdict.Failed, setOf(Residual.UnfinishedCheck), comparison)
    }

    /**
     * An extra reset of count 2 without a lock. Both runs debit a PIN. Only the run with restarts restarts during its
     * check, admits a second PIN, and accepts it as correct. Then the matched check of the first PIN returns wrong, so
     * the matched run stays at count 1.
     */
    private fun MatchedRuns.extraResetOfCount2() {
        inBoth { it.start() }
        val first = checkNotNull(submitPin().first)
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inRestarted { world ->
            world.kill()
            world.start()
        }
        val extra = submitPin()
        assertEquals("the matched run denies the extra PIN", null, extra.first)
        val extraPin = checkNotNull(extra.second)
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inRestarted { it.live.returnCheck(extraPin, correct = true) } // the reset clears count 2, with no lock
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inMatched { it.live.returnCheck(first, correct = false) }
    }

    /** Both runs admit and debit a PIN, and its checks return [correct]. A reset write follows a correct PIN. */
    private fun MatchedRuns.sharedPin(correct: Boolean) {
        val pins = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        returnChecks(pins, correct)
        if (correct) inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
    }

    /** The checks of [pins], the operations of one request in the matched run and the other, return [correct]. */
    private fun MatchedRuns.returnChecks(pins: Pair<Int?, Int?>, correct: Boolean) {
        inBoth { world ->
            val pin = if (world === matched) pins.first else pins.second
            world.live.returnCheck(checkNotNull(pin), correct = correct)
        }
    }

    /**
     * After an extra reset of count 2, three shared wrong PINs leave the counts 4 and 3. Both runs then admit a PIN
     * after the 30 s lock that the last debit explains with its carried count 5, so only the new debit explains the
     * next lock. Its reservations return with [end], and its checks stay held. Returns the operation IDs that the
     * matched run and the other admit.
     */
    private fun MatchedRuns.debitsOfCount5And4(end: WriteEnd): Pair<Int?, Int?> {
        extraResetOfCount2()
        repeat(3) { sharedPin(correct = false) }
        inBoth { it.advance(Policy.BASE_MS + 1_000L) }
        val pins = submitPin()
        inBoth { it.live.completeWrite(end) }
        return pins
    }

    /** A faulty design: each reservation holds the record of memory unchanged, so no PIN is debited. */
    private fun reserveNoDebit(): AdmissionDesign = object : AdmissionDesign by C2Design() {
        override fun admit(context: DesignContext, operation: PinOperation) {
            context.reserve(operation, checkNotNull(context.memory) { "admission needs a trusted record" })
        }
    }

    /** A faulty design: each reservation at or above the threshold ends its lock 30 s early. */
    private fun shortenedLocks(): AdmissionDesign = object : AdmissionDesign by C2Design() {
        override fun admit(context: DesignContext, operation: PinOperation) {
            val base = checkNotNull(context.memory) { "admission needs a trusted record" }
            val count = minOf(base.count + 1, Policy.CAP)
            val boot = checkNotNull(context.bootId) { "admission needs a completed boot-ID read" }
            val early = Policy.deadline(count, context.wallMs, context.elapsedMs, boot)?.let { deadline ->
                deadline.copy(wallUntil = deadline.wallUntil - 30_000L, elapsedUntil = deadline.elapsedUntil - 30_000L)
            }
            context.reserve(operation, LockoutRecord(count, early))
        }
    }

    /**
     * A faulty design: each reservation carries a lock that starts 10 minutes after its admission, even below the
     * threshold. Until the lock starts, D5 point 8 makes the record invalid for a matching known boot ID.
     */
    private fun locksStartingLater(): AdmissionDesign = object : AdmissionDesign by C2Design() {
        override fun admit(context: DesignContext, operation: PinOperation) {
            val base = checkNotNull(context.memory) { "admission needs a trusted record" }
            val count = minOf(base.count + 1, Policy.CAP)
            val boot = checkNotNull(context.bootId) { "admission needs a completed boot-ID read" }
            val endOffsetMs = 600_000L + Policy.duration(count)
            val deadline = Deadline(context.wallMs + endOffsetMs, context.elapsedMs + endOffsetMs, boot)
            context.reserve(operation, LockoutRecord(count, deadline))
        }
    }

    /** A world for a design with faulty reservations. Its checker leaves the reservations to the D3 comparison. */
    private fun faultyReservationWorld(stored: LockoutRecord, design: () -> AdmissionDesign) =
        ModelWorld(stored, ModelClock(), KNOWN, reservationOf = null, designFactory = design)

    /**
     * Both runs start at count 4 and debit a PIN to count 5 with a 30 s lock, which only memory holds. The run with
     * restarts restarts and loses the debit and its lock. The matched run stores them, its lock ends, and its expiry
     * write ends with [expiryEnd].
     */
    private fun MatchedRuns.restartLosesLock(expiryEnd: WriteEnd = WriteEnd.ReturnTrue) {
        inBoth { it.start() }
        submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnFalse) }
        inRestarted { world ->
            world.kill()
            world.start()
        }
        inMatched { it.live.runRetry() }
        inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inBoth { it.advance(Policy.BASE_MS) }
        inMatched { it.live.completeWrite(expiryEnd) } // the expiry write of the matched lock
    }

    /**
     * Both runs admit a PIN for one request, and its reservation commits. Then both runs accept it as correct and
     * commit its reset, a supplied invalid record gives Replacing, and both runs commit the D1 replacement. These four
     * actions come in one step when [sameStep], else in one step each.
     */
    private fun MatchedRuns.sharedResetThenReplacement(sameStep: Boolean) {
        val pins = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val actions = listOf<(ModelWorld) -> Unit>(
            { world ->
                val pin = checkNotNull(if (world === matched) pins.first else pins.second)
                world.live.returnCheck(pin, correct = true)
            },
            { world -> world.live.completeWrite(WriteEnd.ReturnTrue) }, // the reset write
            { world -> world.live.supplyRecordInput(RecordInput.Invalid) },
            { world -> world.live.completeWrite(WriteEnd.ReturnTrue) }, // the D1 replacement
        )
        if (sameStep) inBoth { world -> actions.forEach { it(world) } } else actions.forEach { inBoth(it) }
    }

    /**
     * Restart 1, then a reset that both runs hold, a D1 replacement that both runs commit, restart 2, and a shared
     * wrong PIN after the replacement lock. With [lostLock], restart 1 loses a debit and its 30 s lock that only
     * memory held. With [sameStep], the replacement comes in the step of the reset. From its third process on, the run
     * with restarts ends each lock 30 s early. Returns the comparison of both runs.
     */
    private fun replacementAfterSharedReset(lostLock: Boolean, sameStep: Boolean = false): D3Comparison {
        var startedProcesses = 0
        val restarted = faultyReservationWorld(C4) {
            if (++startedProcesses < 3) C2Design() else shortenedLocks()
        }
        val runs = MatchedRuns(c2World(C4), restarted)
        if (lostLock) {
            runs.restartLosesLock()
        } else {
            runs.inBoth { it.start() }
            val first = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.returnChecks(first, correct = false)
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            runs.inBoth { it.advance(Policy.BASE_MS) }
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry writes
        }
        runs.sharedResetThenReplacement(sameStep)
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inBoth { it.advance(Policy.MAX_MS) }
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry writes of the replacement lock
        runs.sharedPin(correct = false)
        return runs.compare()
    }

    @Test
    fun `an extra reset explains only its own amounts, so a larger difference still fails`() {
        val cut = CutMeasures(
            cut = 1,
            restarts = 0,
            restoredCapacity = 11,
            removedDelayMs = 3_600_000L,
            extraResets = 1,
            resetCapacity = 2,
        )
        val earlier = comparison().copy(earlierCuts = listOf(cut))
        assertEquals(
            "an earlier cut that differs by more than its reset explains still fails D3",
            D3Verdict.Failed,
            earlier.verdict,
        )
        val atComparison = comparison(restoredCapacity = 11, removedDelayMs = 3_600_000L)
            .copy(extraResets = 1, resetCapacity = 2)
        val expected = listOf(
            "capacity 11 differs, and the restarts restored 0 and the extra resets explain 2",
            "lock time 3600000 ms differs, and the restarts removed 0 ms",
        )
        val message = "the reset explains 2 restored attempts and no removed lock time"
        assertEquals(message, expected, atComparison.unexplained)
    }

    @Test
    fun `a departure that ended before the comparison is still judged`() {
        val debit = ResidualOccurrence(Residual.MemoryOnlyDebit, 1, entries = 1, delayMs = 1_000L)
        val unexplained = comparison(effects = listOf(effect(delayMs = 1_000L)))
        assertEquals("a removed lock without a residual fails D3", D3Verdict.Failed, unexplained.verdict)
        val permitted = comparison(effects = listOf(effect(delayMs = 1_000L, occurrences = listOf(debit))))
        assertEquals(
            "a removed lock that a lost debit permits is an adopted departure",
            D3Verdict.AdoptedDeparture,
            permitted.verdict,
        )
    }

    @Test
    fun `a departure at a restart with the proposed R-007_13 fails, even when an adopted residual permits it`() {
        val occurrences = listOf(
            ResidualOccurrence(Residual.StorageBlockage, 1, entries = null),
            ResidualOccurrence(Residual.LostReplacement, 1),
        )
        val measured = comparison(extraEntries = 1, effects = listOf(effect(entries = 1, occurrences = occurrences)))
        assertEquals("the departure fails, because R-007/13 is only proposed", D3Verdict.Failed, measured.verdict)
    }

    @Test
    fun `a comparison keeps its values when the worlds change later`() {
        val runs = MatchedRuns()
        runs.restartDuringHeldCheck()
        runs.startCheckOnlyIn(runs.restarted)
        val captured = runs.compare()
        val before = captured.toString()
        runs.inBoth { it.live.supplyRecordInput(RecordInput.Invalid) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        assertEquals("the captured comparison keeps every value", before, captured.toString())
        assertEquals("its verdict is unchanged", D3Verdict.AdoptedDeparture, captured.verdict)
        val recomputed = runs.compare()
        assertEquals("a comparison made after the lost replacement fails", D3Verdict.Failed, recomputed.verdict)
    }

    @Test
    fun `the comparison refuses a matched run with a restart, or a kernel reboot`() {
        val restartedMatch = MatchedRuns()
        restartedMatch.inBoth { it.start() }
        restartedMatch.inMatched {
            it.kill()
            it.start()
        }
        // A kernel reboot in both runs keeps the clocks equal, and D5 governs it.
        val rebooted = MatchedRuns()
        rebooted.inBoth { it.reboot(BootId.Known("boot-2")) }
        rebooted.inBoth { it.start() }
        listOf(restartedMatch, rebooted).forEach { runs ->
            assertThrows(IllegalArgumentException::class.java) { runs.compare() }
        }
    }

    @Test
    fun `a schedule refuses clocks that differ after a step, and clocks that start apart`() {
        val diverging = MatchedRuns()
        diverging.inBoth { it.start() }
        assertThrows(IllegalStateException::class.java) { diverging.inMatched { it.advance(31_000L) } }
        val wallJump = MatchedRuns()
        assertThrows(IllegalStateException::class.java) { wallJump.inRestarted { it.adjustWall(60_000L) } }
        val rebootedOnce = MatchedRuns()
        val reboot = { world: ModelWorld -> world.reboot(BootId.Known("boot-2")) }
        assertThrows(IllegalStateException::class.java) { rebootedOnce.inRestarted(reboot) }
        val apart = c2World(clock = ModelClock(ModelClock.W0, 0L))
        assertThrows(IllegalArgumentException::class.java) { MatchedRuns(c2World(), apart) }
    }

    /**
     * In one step, the matched run moves a clock by 10 s before the caller submits a PIN, and the other run moves it
     * after. Both clocks end the step at the same times. Each case moves the elapsed realtime or the wall clock.
     */
    @Test
    fun `a schedule refuses an input that the two runs get at different clock times, even when the step ends alike`() {
        val refusal = "both runs get each external input at the same clock times"
        val shifts = listOf<Pair<String, (ModelWorld) -> Unit>>(
            "elapsed realtime" to { it.advance(10_000L) },
            "wall clock" to { it.adjustWall(10_000L) },
        )
        shifts.forEach { (clock, shift) ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { it.start() }
            val thrown = assertThrows(IllegalStateException::class.java) {
                runs.inBoth { world ->
                    if (world === runs.matched) shift(world)
                    world.live.submitPin()
                    if (world === runs.restarted) shift(world)
                }
            }
            assertEquals("$clock moved past the request in one run: the step is refused", refusal, thrown.message)
        }
    }

    @Test
    fun `a schedule refuses worlds that differ in their record, next read, boot ID, or credential generation`() {
        val others = mapOf(
            "record" to c2World(C4),
            "next read" to c2World().also { it.supplyNextRead(RecordInput.Invalid) },
            "boot ID" to c2World(boot = BootId.Known("boot-2")),
            "credential generation" to c2World().also { world ->
                world.start().replaceCredentials()
                world.kill()
            },
        )
        val refusal = "both worlds start with the same clock times, record, read and provider results, boot, " +
            "and credentials"
        others.forEach { (difference, other) ->
            val thrown = assertThrows(IllegalArgumentException::class.java) { MatchedRuns(c2World(), other) }
            assertEquals("$difference: the start comparison refuses the worlds", refusal, thrown.message)
        }
    }

    @Test
    fun `a schedule refuses a clock change or an event between its steps`() {
        val changes = listOf<(MatchedRuns) -> Unit>(
            { it.matched.advance(5_000L) },
            { runs -> listOf(runs.matched, runs.restarted).forEach { it.advance(31_000L) } },
            { it.restarted.supplyNextRead(RecordInput.Invalid) },
            { it.matched.live.tick() },
        )
        changes.forEach { change ->
            val runs = MatchedRuns()
            runs.inBoth { it.start() }
            change(runs)
            assertThrows(IllegalStateException::class.java) { runs.compare() }
            assertThrows(IllegalStateException::class.java) { D3Comparison.of(runs) }
            assertThrows(IllegalStateException::class.java) { runs.inBoth { it.live.tick() } }
        }
    }

    @Test
    fun `the entries of a ledger refuse changes, and only one schedule marks the cuts of a world`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        val events = listOf<ModelEvent>(ModelEvent.ProcessStarted)
        val laterCut = LedgerEntry(generation = 1, elapsedMs = 0L, event = ModelEvent.ProcessDied, cut = 2)
        val sourceEntries = mutableListOf(laterCut)
        val copied = ModelLedger.copyOf(C0, sourceEntries)
        val ledgers = listOf(runs.restarted.ledger, ModelLedger.recorded(C0, events), copied)
        ledgers.forEach { ledger ->
            val entries = ledger.entries.toList()
            val cast = ledger.entries as MutableList<LedgerEntry>
            assertThrows(UnsupportedOperationException::class.java) { cast.clear() }
            assertEquals("the refused changes leave the entries as they were", entries, ledger.entries)
        }
        sourceEntries.clear()
        assertEquals("a copy keeps each entry with its cut", 2, copied.entries.single().cut)
        val claimed = c2World()
        MatchedRuns(claimed, c2World())
        assertThrows(IllegalStateException::class.java) { MatchedRuns(claimed, c2World()) }
    }

    @Test
    fun `a comparison refuses changes to its lists`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.inBoth { it.live.admitPin() }
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnFalse) }
        runs.inRestarted {
            it.kill()
            it.start()
        }
        val comparison = runs.compare()
        val residuals = comparison.residuals
        val effects = comparison.effects as MutableList<RestartEffect>
        val occurrences = effects.single().occurrences as MutableList<ResidualOccurrence>
        assertThrows(UnsupportedOperationException::class.java) { effects.clear() }
        assertThrows(UnsupportedOperationException::class.java) { occurrences.clear() }
        assertEquals("the comparison keeps its residuals", residuals, comparison.residuals)
        assertEquals("the restart left residuals", setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), residuals)
    }

    @Test
    fun `a supplied input goes to both runs, and a read in one run takes only a result supplied to both`() {
        val supplies = listOf<(ModelWorld) -> Unit>(
            { it.live.supplyRecordInput(RecordInput.Invalid) },
            { it.live.failRecordRead() },
            { it.live.supplyInputs(Compatibility.Compatible, Credentials.CannotComplete) },
            { it.supplyNextRead(RecordInput.Invalid) },
            { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) },
        )
        supplies.forEach { supply ->
            val oneRun = MatchedRuns()
            oneRun.inBoth { it.start() }
            assertThrows(IllegalStateException::class.java) { oneRun.inRestarted(supply) }
        }
        val differing = MatchedRuns()
        differing.inBoth { it.start() }
        val otherInputs = { world: ModelWorld ->
            val input = if (world === differing.matched) RecordInput.Invalid else RecordInput.CannotComplete
            world.live.supplyRecordInput(input)
        }
        assertThrows(IllegalStateException::class.java) { differing.inBoth(otherInputs) }

        val paired = MatchedRuns()
        paired.inBoth { it.start() }
        paired.inBoth { it.supplyNextRead(RecordInput.CannotComplete) }
        paired.inRestarted { world ->
            world.kill()
            world.start()
        }
        val restartedReadiness = paired.restarted.live.readiness()
        assertEquals("the restarted read takes the supplied result", Readiness.Unavailable, restartedReadiness)
        val kept = paired.matched.nextRead
        assertEquals("the matched run keeps the result for its next read", RecordInput.CannotComplete, kept)
        assertEquals(
            "with no count in the restarted process, the comparison is Unmeasured",
            D3Verdict.Unmeasured,
            paired.compare().verdict,
        )
    }

    @Test
    fun `a measure without a value gives Unmeasured, and a measured amount that no residual permits still fails`() {
        val noCapacity = comparison(restoredCapacity = null)
        assertEquals("no capacity at the comparison: Unmeasured", D3Verdict.Unmeasured, noCapacity.verdict)
        val noRestartLock = comparison(effects = listOf(effect(delayMs = null)))
        assertEquals("no lock time at restart 1: Unmeasured", D3Verdict.Unmeasured, noRestartLock.verdict)
        val unknownRestore = comparison(restoredCapacity = 1, effects = listOf(effect(capacity = null)))
        val bound = listOf("capacity 1 differs, and the restarts restored at most 0")
        assertEquals("a restart without a value and without residuals explains 0", bound, unknownRestore.unexplained)
        val restoreMessage = "capacity that no residual of a restart without a value permits: Failed"
        assertEquals(restoreMessage, D3Verdict.Failed, unknownRestore.verdict)
        val lostDebit = ResidualOccurrence(Residual.MemoryOnlyDebit, restart = 1, entries = 1, capacity = 1)
        val explainedRestart = effect(capacity = null, occurrences = listOf(lostDebit))
        val explainedRestore = comparison(restoredCapacity = 1, effects = listOf(explainedRestart))
        val explainedMessage = "capacity that the lost debit of a restart without a value can explain: Unmeasured"
        assertEquals(explainedMessage, D3Verdict.Unmeasured, explainedRestore.verdict)
        val extraEntry = comparison(removedDelayMs = null, effects = listOf(effect(entries = 1)))
        assertEquals("an extra entry that no residual permits: Failed", D3Verdict.Failed, extraEntry.verdict)
        val blockage = ResidualOccurrence(Residual.StorageBlockage, restart = 1, entries = null)
        val unmeasuredRestart = effect(entries = 1, capacity = null, delayMs = null, occurrences = listOf(blockage))
        val permittedEntry = comparison(extraEntries = 1, effects = listOf(unmeasuredRestart))
        val permittedMessage = "an entry that R-007/11 permits, at a restart without capacity or lock time: Unmeasured"
        assertEquals(permittedMessage, D3Verdict.Unmeasured, permittedEntry.verdict)
    }

    @Test
    fun `an earlier cut without a value leaves the verdict to the other measures`() {
        val noValues =
            CutMeasures(cut = 1, restarts = 0, restoredCapacity = null, removedDelayMs = null, extraResets = 0)
        val withoutDeparture = comparison().copy(earlierCuts = listOf(noValues))
        assertEquals("no departure: Passed", D3Verdict.Passed, withoutDeparture.verdict)
        val noCapacity = withoutDeparture.copy(restoredCapacity = null)
        assertEquals("no capacity at the comparison: Unmeasured", D3Verdict.Unmeasured, noCapacity.verdict)
    }

    @Test
    fun `a restart of a process that is Unavailable at its death gives Unmeasured, even after both runs recover`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start(readRecord = false) }
        runs.inBoth { it.live.failRecordRead() }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inMatched { it.live.readRecord() }
        val comparison = runs.compare()
        val restart = comparison.effects.single()
        assertEquals("restart 1 measures no capacity", null, restart.restoredCapacity)
        assertEquals("restart 1 measures no lock time", null, restart.removedDelayMs)
        assertD3(D3Verdict.Unmeasured, setOf(Residual.StorageBlockage), comparison)
    }

    /**
     * Restart 1 kills a process with a provider fault and a held check. The next process starts with the providers
     * still faulty, and both runs recover at the same cut, so no earlier recovery explains an entry. The matched run
     * waits for its held check, and the run with restarts admits two PINs.
     */
    @Test
    fun `a provider fault explains no extra entry when both runs recover at the same cut`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inBoth { it.live.checkProviders() }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inBoth { it.live.checkProviders() }
        repeat(2) {
            runs.inBoth { it.advance(1_000L) }
            val pin = checkNotNull(runs.submitPin().second)
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(pin, correct = false) }
        }
        val comparison = runs.compare()
        val recovery = comparison.effects.single().occurrences.single { it.residual == Residual.ProviderRecovery }
        assertEquals("the provider fault covers 0 entries", 0, recovery.covered)
        val unexplained = listOf("restart 1: ExtraEntries 2, permitted 1")
        assertEquals("only the held check permits an entry", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.ProviderRecovery, Residual.UnfinishedCheck), comparison)
    }

    /**
     * Both runs start with a provider fault, and restart 1 lets the next process recover first. The matched process
     * then recovers, and a later check of the matched process alone cannot complete. The run with restarts admits a
     * PIN after that check.
     */
    @Test
    fun `a provider fault explains no entry after the matched recovery, even when a later matched check fails`() {
        val runs = MatchedRuns(c2World(C4), c2World(C4))
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inBoth { it.start() }
        runs.inRestarted { it.kill() }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inRestarted { it.start() }
        runs.inMatched { it.live.checkProviders() }
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inMatched { it.live.checkProviders() }
        runs.inBoth { it.advance(1_000L) }
        val pin = checkNotNull(runs.submitPin().second)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(pin, correct = false) }
        val comparison = runs.compare()
        val recovery = comparison.effects.single().occurrences.single()
        assertEquals("the provider fault covers 0 entries after the matched recovery", 0, recovery.covered)
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("no residual permits the entry", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.ProviderRecovery), comparison)
    }

    /**
     * Both runs complete their read, and a supplied CannotComplete then makes both Unavailable. No read can follow, so
     * the matched run stays Unavailable, and the next process of the run with restarts reads at once and admits two
     * PINs.
     */
    @Test
    fun `a supplied CannotComplete after a completed read is not a storage blockage at death, so extra entries fail`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.inBoth { it.live.supplyRecordInput(RecordInput.CannotComplete) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        repeat(2) {
            runs.inBoth { it.advance(1_000L) }
            val pin = checkNotNull(runs.submitPin().second)
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(pin, correct = false) }
        }
        val comparison = runs.compare()
        val unexplained = listOf("restart 1: ExtraEntries 2, permitted 0")
        assertEquals("no residual permits the entries", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, emptySet(), comparison)
    }

    /**
     * Restart 1 lets the next process recover first. That process admits R1 and holds the check of R1. The matched
     * process then recovers and admits R2 while the run with restarts waits. After the held check returns, the run
     * with restarts admits R3 while the matched run holds R2. R1 and R3 have no matched entry, so both are extra, and
     * the matched R2 offsets neither. The earlier recovery covers R1 only.
     */
    @Test
    fun `an extra entry after the matched recovery fails, even after a matched entry for another request`() {
        val runs = MatchedRuns()
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inBoth { it.start() }
        runs.inRestarted { it.kill() }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inRestarted { it.start() }
        runs.inBoth { it.advance(1_000L) }
        val recovered = checkNotNull(runs.submitPin().second)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inMatched { it.live.checkProviders() }
        runs.inBoth { it.advance(1_000L) }
        runs.submitPin()
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(recovered, correct = false) }
        runs.inBoth { it.advance(1_000L) }
        val extra = checkNotNull(runs.submitPin().second)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(extra, correct = false) }
        val comparison = runs.compare()
        val restart = comparison.effects.single()
        assertEquals("R1 and R3 are extra", 2, restart.extraEntries)
        assertEquals("ProviderRecovery covers the recovered entry R1", 1, restart.occurrences.single().covered)
        val unexplained = listOf("restart 1: ExtraEntries 2, permitted 1")
        assertEquals("the earlier recovery does not cover R3", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.ProviderRecovery), comparison)
    }

    /** Restart 1 lets the next process recover first, the run with restarts gains R1, and the matched run recovers. */
    private fun MatchedRuns.recoveredEntry() {
        inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        inBoth { it.start() }
        inRestarted { it.kill() }
        inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        inRestarted { it.start() }
        inBoth { it.advance(1_000L) }
        val recovered = checkNotNull(submitPin().second)
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inRestarted { it.live.returnCheck(recovered, correct = false) }
        inMatched { it.live.checkProviders() }
    }

    @Test
    fun `a PIN that both runs check after a recovered entry pairs, at one moment or one cut apart`() {
        listOf(true, false).forEach { oneMoment ->
            val runs = MatchedRuns()
            runs.recoveredEntry()
            runs.inBoth { it.advance(1_000L) }
            val pins = runs.submitPin()
            if (oneMoment) {
                runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            } else {
                runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
                runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            }
            runs.returnChecks(pins, correct = false)
            val comparison = runs.compare()
            val restart = comparison.effects.single()
            assertEquals("one moment $oneMoment: only R1 is extra", 1, restart.extraEntries)
            assertEquals("one moment $oneMoment: the recovery covers R1", 1, restart.occurrences.single().covered)
            val covered = "one moment $oneMoment: every extra entry has a cover"
            assertEquals(covered, emptyList<String>(), comparison.unexplained)
        }
    }

    /**
     * A held check at the restart gives one unfinished check. With [providerFault], both runs then recover their
     * providers at one cut. The run with restarts admits X1 while the matched run waits for its held check. The matched
     * run admits Y while the run with restarts holds X1, and the run with restarts then admits X2 while the matched run
     * holds Y.
     */
    private fun twoExtraEntries(providerFault: Boolean): D3Comparison {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        val held = runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        if (providerFault) {
            runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
            runs.inBoth { it.live.checkProviders() }
        }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        if (providerFault) {
            runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
            runs.inBoth { it.live.checkProviders() }
        }
        runs.inBoth { it.advance(1_000L) }
        val first = checkNotNull(runs.submitPin().second)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inMatched { it.live.returnCheck(checkNotNull(held.first), correct = false) }
        runs.inBoth { it.advance(1_000L) }
        runs.submitPin()
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(first, correct = false) }
        runs.inBoth { it.advance(1_000L) }
        val second = checkNotNull(runs.submitPin().second)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(second, correct = false) }
        return runs.compare()
    }

    @Test
    fun `DA14 - an unfinished check covers one extra entry, and a matched entry between them offsets none`() {
        listOf(false, true).forEach { providerFault ->
            val comparison = twoExtraEntries(providerFault)
            val unexplained = listOf("restart 1: ExtraEntries 2, permitted 1")
            assertEquals("provider fault $providerFault: X2 has no cover", unexplained, comparison.unexplained)
            assertEquals("provider fault $providerFault: X2 fails D3", D3Verdict.Failed, comparison.verdict)
        }
    }

    /**
     * Both runs start with a provider fault, and restart 1 lets the next process recover first. A caller asks both
     * runs for a PIN, and then both check their providers, in one step or in two. The matched process denies the PIN
     * before it recovers.
     */
    @Test
    fun `a PIN that the matched run denies before it recovers is in the provider window, in one step or two`() {
        listOf(true, false).forEach { oneStep ->
            val runs = MatchedRuns()
            runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
            runs.inBoth { it.start() }
            runs.inRestarted { it.kill() }
            runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
            runs.inRestarted { it.start() }
            runs.inBoth { it.advance(1_000L) }
            val pins = if (oneStep) {
                runs.inBoth { world -> world.live.submitPin().also { world.live.checkProviders() } }
            } else {
                runs.submitPin().also { runs.inBoth { it.live.checkProviders() } }
            }
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(checkNotNull(pins.second), correct = false) }
            val comparison = runs.compare()
            val recovery = comparison.effects.single().occurrences.single()
            assertEquals("one step $oneStep: the provider window covers the entry", 1, recovery.covered)
            val covered = "one step $oneStep: every extra entry has a cover"
            assertEquals(covered, emptyList<String>(), comparison.unexplained)
        }
    }

    /**
     * Both runs hold a check when a provider check cannot complete, and restart 1 lets the next process recover first.
     * The run with restarts admits X1 before the matched process recovers, and X2 after it, while the matched check
     * still runs. The provider window covers X1, so the unfinished check stays for X2.
     */
    @Test
    fun `an entry in an unlimited window keeps the counted permit for a later entry that only the permit covers`() {
        val runs = MatchedRuns()
        val (held, _) = runs.inBoth { world -> world.start().startCheck() }
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inBoth { it.live.checkProviders() }
        runs.inRestarted { it.kill() }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inRestarted { it.start() }
        val first = runs.startCheckOnlyIn(runs.restarted)
        runs.inRestarted { it.live.returnCheck(first, correct = false) }
        runs.inMatched { it.live.checkProviders() }
        runs.startCheckOnlyIn(runs.restarted)
        runs.inMatched { it.live.returnCheck(held, correct = false) }
        val comparison = runs.compare()
        val covered = comparison.effects.single().occurrences.associate { it.residual to it.covered }
        val expected = mapOf(Residual.ProviderRecovery to 1, Residual.UnfinishedCheck to 1)
        assertEquals("each window covers one of the two entries", expected, covered)
        assertEquals("every extra entry has a cover", emptyList<String>(), comparison.unexplained)
    }

    /**
     * Long after the restart, both runs admit R1 and start its check. The check of the run with restarts returns
     * first, so only that run admits R2, and its check starts. Then the matched check of R1 returns with the same
     * result.
     */
    private fun MatchedRuns.laterExtraEntry(correct: Boolean = false) {
        inBoth { it.advance(60_000L) }
        val first = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inRestarted { it.live.returnCheck(checkNotNull(first.second), correct) }
        checkNotNull(submitPin().second) { "the run with restarts admits R2" }
        // A correct PIN leaves its reset write before the reservation of R2.
        inRestarted { world -> repeat(if (correct) 2 else 1) { world.live.completeWrite(WriteEnd.ReturnTrue) } }
        inMatched { it.live.returnCheck(checkNotNull(first.first), correct) }
    }

    /** Each run returns [writes] writes, the run with restarts first, so its check of the last request begins first. */
    private fun MatchedRuns.beginInRestartedFirst(writes: Int) {
        listOf(restarted, matched).forEach { world ->
            inOnly(world) { repeat(writes) { _ -> it.live.completeWrite(WriteEnd.ReturnTrue) } }
        }
    }

    /**
     * Both runs accept a correct PIN for one request, so both hold its reset. Then both runs admit R, in the same step
     * when [sameStep], and the check of the run with restarts begins first.
     */
    private fun MatchedRuns.earlyEntryAfterSharedReset(sameStep: Boolean = false) {
        val pins = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        if (sameStep) {
            inBoth { world ->
                world.live.returnCheck(checkNotNull(if (world === matched) pins.first else pins.second), correct = true)
                world.live.submitPin()
            }
        } else {
            returnChecks(pins, correct = true)
            submitPin()
        }
        beginInRestartedFirst(writes = 2)
    }

    /**
     * Both runs admit a PIN at count 4, and its reservation of count 5 returns false, so memory holds the debit and its
     * lock unconfirmed. Restart 1 loses the debit and its lock.
     */
    private fun MatchedRuns.lostDebitOfCount5() {
        inBoth { it.start() }
        submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnFalse) }
        inRestarted { world ->
            world.kill()
            world.start()
        }
        inBoth { it.advance(1_000L) }
    }

    /**
     * After [lostDebitOfCount5], the matched retry succeeds, the matched lock ends, and the matched process writes its
     * expiry.
     */
    private fun MatchedRuns.lostDebitUntilLockEnds() {
        lostDebitOfCount5()
        inMatched { it.live.runRetry() }
        inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inBoth { it.advance(31_000L) }
        inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
    }

    /**
     * Both runs start with the record read pending, and restart 1 lets the next process read at once. Only the run with
     * restarts admits a PIN: while the matched read is still pending, or after it completed ([laterExtraEntry]).
     */
    @Test
    fun `a storage blockage covers an extra entry only while the matched read is still pending`() {
        val (whileBlocked, afterRead) = listOf(true, false).map { readPending ->
            val runs = MatchedRuns()
            runs.inBoth { it.start(readRecord = false) }
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            if (readPending) {
                runs.startCheckOnlyIn(runs.restarted)
            } else {
                runs.inMatched { it.live.readRecord() }
                runs.laterExtraEntry()
            }
            runs.compare()
        }
        val covered = "the blockage covers the entry before the matched read"
        assertEquals(covered, emptyList<String>(), whileBlocked.unexplained)
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("the blockage covers no entry after the matched read", unexplained, afterRead.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage), afterRead)
    }

    /**
     * Both runs admit X, and its reservation write commits in both runs. Restart 1 comes before that write returns.
     * The matched write then returns true, so the matched check of X runs. Only the run with restarts admits a PIN:
     * while that check runs, or after it returned ([laterExtraEntry]).
     */
    @Test
    fun `a debit blockage covers an extra entry until the matched check of the same request returns`() {
        val (whileChecking, afterCheck) = listOf(true, false).map { checking ->
            val runs = MatchedRuns()
            runs.inBoth { it.start() }
            val (matchedPin, _) = runs.submitPin()
            runs.inBoth { it.live.commitWrite() }
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            runs.inMatched { it.live.returnWrite(true) }
            if (checking) {
                runs.startCheckOnlyIn(runs.restarted)
            } else {
                runs.inMatched { it.live.returnCheck(checkNotNull(matchedPin), correct = false) }
                runs.laterExtraEntry()
            }
            runs.compare()
        }
        val covered = "the blockage covers the entry while the matched check runs"
        assertEquals(covered, emptyList<String>(), whileChecking.unexplained)
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("the blockage covers no entry after the matched check", unexplained, afterCheck.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage), afterCheck)
    }

    /**
     * After [lostDebitOfCount5], only the run with restarts admits a PIN: while the matched retry chain still runs, or
     * after the matched retry succeeded, while the matched lock still runs.
     */
    @Test
    fun `a blockage covers an entry during the matched retries, and the lost debit covers an entry after them`() {
        listOf(true, false).forEach { duringRetries ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.lostDebitOfCount5()
            if (duringRetries) runs.startCheckOnlyIn(runs.restarted)
            runs.inMatched { it.live.runRetry() }
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
            if (!duringRetries) runs.startCheckOnlyIn(runs.restarted)
            val comparison = runs.compare()
            val covered = comparison.effects.single().occurrences.associate { it.residual to it.covered }
            val expected = mapOf(
                Residual.StorageBlockage to if (duringRetries) 1 else 0,
                Residual.MemoryOnlyDebit to if (duringRetries) 0 else 1,
            )
            assertEquals("during retries $duringRetries: one occurrence covers the entry", expected, covered)
            val each = "during retries $duringRetries: every extra entry has a cover"
            assertEquals(each, emptyList<String>(), comparison.unexplained)
        }
    }

    /**
     * After [lostDebitUntilLockEnds], the check of the run with restarts begins first for one request: with no reset
     * before it, or after a reset that both runs hold, from an earlier step or from the same step
     * ([earlyEntryAfterSharedReset]).
     */
    @Test
    fun `a lost debit covers no entry after a reset that both runs hold, from an earlier step or the same step`() {
        val cases = listOf(null, false, true).associateWith { sameStep ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.lostDebitUntilLockEnds()
            if (sameStep == null) {
                runs.submitPin()
                runs.beginInRestartedFirst(writes = 1)
            } else {
                runs.earlyEntryAfterSharedReset(sameStep)
            }
            runs.compare()
        }
        val beforeReset = checkNotNull(cases[null])
        assertEquals("the lost debit covers the entry", emptyList<String>(), beforeReset.unexplained)
        listOf(false, true).forEach { sameStep ->
            val comparison = checkNotNull(cases[sameStep])
            val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
            assertEquals("same step $sameStep: the shared reset ends the permit", unexplained, comparison.unexplained)
            assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * After [lostDebitUntilLockEnds], both runs hold a reset, and a D1 replacement removes it in the same step or in
     * later steps ([sharedResetThenReplacement]). After the replacement lock, the check of the run with restarts
     * begins first for one request.
     */
    @Test
    fun `a lost debit covers no entry after a shared reset, even when a D1 replacement follows in the same step`() {
        listOf(false, true).forEach { sameStep ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.lostDebitUntilLockEnds()
            runs.sharedResetThenReplacement(sameStep)
            runs.inBoth { it.advance(Policy.MAX_MS) }
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry writes of the replacement lock
            runs.submitPin()
            runs.beginInRestartedFirst(writes = 1)
            val comparison = runs.compare()
            val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
            assertEquals("same step $sameStep: the shared reset ends the permit", unexplained, comparison.unexplained)
            assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * After [lostDebitUntilLockEnds], one step holds a shared reset, a D1 replacement, the end of the replacement lock,
     * and the next request. In the second case, that request comes in the next step. The check of the run with restarts
     * begins first for the request.
     */
    @Test
    fun `a lost debit covers no entry requested after a shared reset and a D1 replacement inside one step`() {
        listOf(true, false).forEach { requestInStep ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.lostDebitUntilLockEnds()
            val pins = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inBoth { world ->
                val pin = checkNotNull(if (world === runs.matched) pins.first else pins.second)
                world.live.returnCheck(pin, correct = true)
                world.live.completeWrite(WriteEnd.ReturnTrue) // the reset write
                world.live.supplyRecordInput(RecordInput.Invalid)
                world.live.completeWrite(WriteEnd.ReturnTrue) // the D1 replacement
                world.advance(Policy.MAX_MS)
                world.live.completeWrite(WriteEnd.ReturnTrue) // the expiry write of the replacement lock
                if (requestInStep) world.live.submitPin()
            }
            if (!requestInStep) runs.submitPin()
            runs.beginInRestartedFirst(writes = 1)
            val comparison = runs.compare()
            val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
            val message = "request in the step of the reset $requestInStep: the shared reset ends the permit"
            assertEquals(message, unexplained, comparison.unexplained)
            assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * After [lostDebitUntilLockEnds], both runs admit R, and the check of R returns correct in the run with restarts
     * only. Then only that run admits Q, because the matched check of R still runs. The matched check of R returns
     * correct later, so both runs hold the reset of R from that acceptance on. The check of Q begins before or after
     * that acceptance, or in its step with no order between them ([StepOrder]). An entry that does not provably come
     * first counts as later.
     */
    @Test
    fun `a lost debit covers an entry admitted before a shared reset only when the entry provably comes first`() {
        StepOrder.entries.forEach { order ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.lostDebitUntilLockEnds()
            val shared = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(checkNotNull(shared.second), correct = true) }
            assertEquals("$order: the matched run denies Q", null, runs.submitPin().first)
            // The run with restarts writes the reset of R and then the reservation of Q, so the check of Q begins.
            val beginQ = { world: ModelWorld -> repeat(2) { world.live.completeWrite(WriteEnd.ReturnTrue) } }
            val acceptR = { world: ModelWorld -> world.live.returnCheck(checkNotNull(shared.first), correct = true) }
            runs.inOrder(order, matchedAction = acceptR, restartedAction = beginQ)
            val comparison = runs.compare()
            val debit = comparison.effects.single().occurrences.single { it.residual == Residual.MemoryOnlyDebit }
            val coverage = if (order.earlier) "covers the entry" else "covers no entry"
            assertEquals("$order: the lost debit $coverage", if (order.earlier) 1 else 0, debit.covered)
            val verdict = if (order.earlier) D3Verdict.AdoptedDeparture else D3Verdict.Failed
            assertD3(verdict, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * Where an action of the run with restarts comes, against an action of the matched run: in an earlier or a later
     * step, or in one step of both runs, ordered by elapsed time, by an input that both runs get, or not at all.
     * [earlier] holds when the action of the run with restarts provably comes first.
     */
    private enum class StepOrder(val earlier: Boolean) {
        EarlierStep(true),
        EarlierTime(true),
        EarlierInput(true),
        Unordered(false),
        LaterInput(false),
        LaterTime(false),
        LaterStep(false),
    }

    /** Runs [restartedAction] in the run with restarts and [matchedAction] in the matched run, in [order]. */
    private fun MatchedRuns.inOrder(
        order: StepOrder,
        matchedAction: (ModelWorld) -> Unit,
        restartedAction: (ModelWorld) -> Unit,
    ) {
        val separation: (ModelWorld) -> Unit = when (order) {
            StepOrder.EarlierTime, StepOrder.LaterTime -> { world -> world.advance(1_000L) }
            // Provider results equal to the current ones: an external input that changes no state.
            StepOrder.EarlierInput, StepOrder.LaterInput -> { world ->
                world.supplyProviderResults(Compatibility.Compatible, Credentials.Configured)
            }
            else -> { _ -> }
        }
        when (order) {
            StepOrder.EarlierStep -> {
                inRestarted(restartedAction)
                inMatched(matchedAction)
            }
            StepOrder.LaterStep -> {
                inMatched(matchedAction)
                inRestarted(restartedAction)
            }
            else -> inBoth { world ->
                // Both runs take the separating time or input at one point of the step, between the two actions.
                val restartedWorld = world === restarted
                val action = if (restartedWorld) restartedAction else matchedAction
                if (restartedWorld == order.earlier) {
                    action(world)
                    separation(world)
                } else {
                    separation(world)
                    action(world)
                }
            }
        }
    }

    /**
     * After [lostDebitAfterOneSidedReset], both runs admit P, and the check of the run with restarts begins first. The
     * lost debit covers that entry only when both runs already held the reset of R at the restart.
     */
    @Test
    fun `a lost debit covers no entry once both runs hold a reset that the matched run accepted after the restart`() {
        listOf(false, true).forEach { sharedBeforeRestart ->
            val runs = MatchedRuns()
            runs.lostDebitAfterOneSidedReset(sharedBeforeRestart)
            runs.submitPin()
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inMatched { world -> repeat(2) { world.live.completeWrite(WriteEnd.ReturnTrue) } } // R's reset, then P
            val comparison = runs.compare()
            val debit = comparison.effects.single().occurrences.single { it.residual == Residual.MemoryOnlyDebit }
            val coverage = if (sharedBeforeRestart) "covers the entry" else "covers no entry"
            val message = "shared before the restart $sharedBeforeRestart: the lost debit $coverage"
            assertEquals(message, if (sharedBeforeRestart) 1 else 0, debit.covered)
            val verdict = if (sharedBeforeRestart) D3Verdict.AdoptedDeparture else D3Verdict.Failed
            assertD3(verdict, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * After [lostDebitAfterOneSidedReset], the run with restarts debits no PIN from its second process on, and both
     * runs get a wrong PIN. Restart 1 explains that skipped debit only when both runs already held the reset of R at
     * the restart.
     */
    @Test
    fun `a restart explains nothing once both runs hold a reset that the matched run accepted after that restart`() {
        listOf(false, true).forEach { sharedBeforeRestart ->
            var startedProcesses = 0
            val restarted = faultyReservationWorld(C0) {
                if (++startedProcesses < 2) C2Design() else reserveNoDebit()
            }
            val runs = MatchedRuns(restarted = restarted)
            runs.lostDebitAfterOneSidedReset(sharedBeforeRestart)
            val pins = runs.submitPin()
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.returnChecks(pins, correct = false)
            val comparison = runs.compare()
            val cleared = if (sharedBeforeRestart) 0 else 1
            val clearedMessage = "shared before the restart $sharedBeforeRestart: clearedRestarts is $cleared"
            assertEquals(clearedMessage, cleared, comparison.clearedRestarts)
            val defect = "capacity 1 differs, and the restarts after the last reset or idle state that both runs " +
                "held restored 0"
            val reported = if (sharedBeforeRestart) "omit" else "include"
            val defectMessage = "shared before the restart $sharedBeforeRestart: the unexplained differences " +
                "$reported \"$defect\""
            assertEquals(defectMessage, !sharedBeforeRestart, defect in comparison.unexplained)
            val verdict = if (sharedBeforeRestart) D3Verdict.AdoptedDeparture else D3Verdict.Failed
            assertD3(verdict, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * Both runs admit R at count 0, and only the run with restarts accepts it and commits its reset. Only that run then
     * admits Q, whose reservation returns false, and restart 1 loses that debit. The matched run accepts R after the
     * restart, or before it when [sharedBeforeRestart]. Its reset write of R stays queued, so the two runs do not hold
     * the same idle state.
     */
    private fun MatchedRuns.lostDebitAfterOneSidedReset(sharedBeforeRestart: Boolean) {
        inBoth { it.start() }
        val first = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write
        assertEquals("the matched run denies Q", null, submitPin().first)
        inRestarted { it.live.completeWrite(WriteEnd.ReturnFalse) } // the reservation of Q
        val matchedAcceptance = { inMatched { it.live.returnCheck(checkNotNull(first.first), correct = true) } }
        if (sharedBeforeRestart) matchedAcceptance()
        inRestarted { world ->
            world.kill()
            world.start()
        }
        if (!sharedBeforeRestart) matchedAcceptance()
    }

    /**
     * Only the run with restarts accepts R, and restart 1 comes before the matched run accepts R. The run with restarts
     * still holds the reset of R at the matched acceptance only when the reset write of R committed before the restart.
     */
    @Test
    fun `a reset clears a restart only when the run with restarts still holds that reset at the matched acceptance`() {
        listOf(true, false).forEach { resetCommitted ->
            val runs = MatchedRuns()
            runs.inBoth { it.start() }
            val first = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
            if (resetCommitted) runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            runs.inMatched { it.live.returnCheck(checkNotNull(first.first), correct = true) }
            val cleared = if (resetCommitted) 1 else 0
            val message = "reset write committed $resetCommitted: clearedRestarts is $cleared"
            assertEquals(message, cleared, runs.compare().clearedRestarts)
        }
    }

    /**
     * Restart 1 loses a debit. Both runs then admit R, only the run with restarts accepts it, and restart 2 kills that
     * process before the reset write of R commits. The next process starts in a later step: after the matched run
     * accepts R, or before that acceptance ([gap]). The two runs never hold the reset of R at one moment, so that reset
     * clears no restart. From its third process on, the run with restarts debits no PIN, and both runs get two wrong
     * PINs. After the first one, both runs hold the same idle record of count 1, which clears both restarts, so the
     * second skipped debit fails the run.
     */
    @Test
    fun `a dead process holds no reset, so a matched acceptance before the next start clears no restart`() {
        listOf(true, false).forEach { gap ->
            var startedProcesses = 0
            val restarted = faultyReservationWorld(C0) {
                if (++startedProcesses < 3) C2Design() else reserveNoDebit()
            }
            val runs = MatchedRuns(restarted = restarted)
            runs.inBoth { it.start() }
            val lost = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnFalse) }
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            runs.inMatched { it.live.runRetry() }
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inMatched { it.live.returnCheck(checkNotNull(lost.first), correct = false) }
            val first = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
            runs.inRestarted { it.kill() } // the reset write of R does not commit
            val deathCut = runs.restarted.cut - 1
            val matchedAcceptance = {
                runs.inMatched { it.live.returnCheck(checkNotNull(first.first), correct = true) }
                runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write
            }
            if (gap) matchedAcceptance()
            runs.inRestarted { it.start() }
            if (!gap) matchedAcceptance()
            val beforePins = runs.restarted.cut - 1
            repeat(2) { runs.sharedPin(correct = false) }
            val comparison = runs.compare()
            val clearedBefore = comparison.earlierCuts[beforePins].clearedRestarts
            assertEquals("gap $gap: before the wrong PINs, clearedRestarts is 0", 0, clearedBefore)
            assertEquals("gap $gap: the idle state clears both restarts", 2, comparison.clearedRestarts)
            val atDeath = comparison.earlierCuts[deathCut].extraResets
            assertEquals("gap $gap: the dead process holds no extra reset", 0, atDeath)
            assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * Only the run with restarts accepts R and commits its reset. Restart 1 starts a process that reads an invalid
     * record and submits a D1 replacement, so that process never holds the reset of R. The matched run accepts R, and
     * restart 2 loses the replacement, so the next process reloads the reset of R from storage. Both runs first hold
     * that reset at the reload, after both deaths.
     */
    @Test
    fun `a reset reloaded from storage is shared from the reload, so both earlier restarts are cleared`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        val first = runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write
        runs.inBoth { it.supplyNextRead(RecordInput.Invalid) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        val readiness = runs.restarted.live.readiness()
        assertEquals("the second process begins a D1 replacement", Readiness.Replacing, readiness)
        runs.inMatched { it.live.returnCheck(checkNotNull(first.first), correct = true) }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        val comparison = runs.compare()
        assertEquals("both restarts came before both runs held the reset of R", 2, comparison.clearedRestarts)
        assertD3(D3Verdict.Failed, setOf(Residual.LostReplacement), comparison)
    }

    /**
     * After [pendingReadAfterOneSidedReset], the pending read gives an invalid record and begins a D1 replacement.
     * After a read that installs no record, a process holds no stored reset, so the run with restarts never holds the
     * reset of R again, and the lost debit covers the next entry. The matched run accepts R after that read, in the
     * step of the read or in a later step ([StepOrder]), with the same result. The order decides only when a read
     * reloads the reset of R before a D1 replacement, as with [locksStartingLater].
     */
    @Test
    fun `a pending read that begins a D1 replacement shares no reset with a later matched acceptance`() {
        listOf(StepOrder.EarlierTime, StepOrder.EarlierStep).forEach { order ->
            val runs = MatchedRuns()
            val first = runs.pendingReadAfterOneSidedReset()
            runs.inBoth { it.supplyNextRead(RecordInput.Invalid) }
            val read = { world: ModelWorld -> world.live.readRecord() }
            val acceptR = { world: ModelWorld -> world.live.returnCheck(checkNotNull(first.first), correct = true) }
            runs.inOrder(order, matchedAction = acceptR, restartedAction = read)
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            runs.extraEntryAfterReplacement()
            val comparison = runs.compare()
            assertEquals("$order: clearedRestarts is 0", 0, comparison.clearedRestarts)
            val debit = comparison.effects.single().occurrences.single { it.residual == Residual.MemoryOnlyDebit }
            assertEquals("$order: the lost debit covers the entry", 1, debit.covered)
            assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * After [pendingReadAfterOneSidedReset], the matched run accepts R while the record read of the run with restarts
     * is still pending. That read then gives an invalid record, or the stored record that holds the reset of R. Only a
     * read that installs the stored record makes both runs hold that reset, so only then restart 1 is cleared and the
     * lost debit covers no later entry.
     */
    @Test
    fun `a stored reset is held from the record read that installs it, not from the process start`() {
        listOf(false, true).forEach { installs ->
            val runs = MatchedRuns()
            val first = runs.pendingReadAfterOneSidedReset()
            runs.inMatched { it.live.returnCheck(checkNotNull(first.first), correct = true) }
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            if (!installs) runs.inBoth { it.supplyNextRead(RecordInput.Invalid) }
            runs.inRestarted { it.live.readRecord() }
            if (installs) {
                runs.submitPin()
                runs.beginInRestartedFirst(writes = 1)
            } else {
                runs.extraEntryAfterReplacement()
            }
            val comparison = runs.compare()
            val cleared = if (installs) 1 else 0
            assertEquals("read installs $installs: clearedRestarts is $cleared", cleared, comparison.clearedRestarts)
            val verdict = if (installs) D3Verdict.Failed else D3Verdict.AdoptedDeparture
            assertD3(verdict, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * Both runs admit R at count 0, and only the run with restarts accepts it and commits its reset. Only that run then
     * admits Q, whose reservation returns false, and restart 1 loses that debit. The next process starts with its
     * record read pending. Returns the operation IDs of R in the matched run and the other.
     */
    private fun MatchedRuns.pendingReadAfterOneSidedReset(): Pair<Int?, Int?> {
        inBoth { it.start() }
        val first = submitPin()
        inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write
        assertEquals("the matched run denies Q", null, submitPin().first)
        inRestarted { it.live.completeWrite(WriteEnd.ReturnFalse) } // the reservation of Q
        inRestarted { world ->
            world.kill()
            world.start(readRecord = false)
        }
        return first
    }

    /**
     * The D1 replacement of the run with restarts commits, its lock ends, and its expiry write commits. Then both runs
     * admit P, and the check of the run with restarts begins first.
     */
    private fun MatchedRuns.extraEntryAfterReplacement() {
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the D1 replacement
        inBoth { it.advance(Policy.MAX_MS) }
        inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry write of the replacement lock
        submitPin()
        beginInRestartedFirst(writes = 1)
    }

    /**
     * Only the run with restarts accepts R and commits its reset. Only that run then admits Q, and restart 1 loses the
     * debit of Q. The second process admits Z, which the matched run denies, and stores the reservation of Z, whose
     * lock starts later ([locksStartingLater]). Restart 2 comes during the check of Z, and the third process reloads
     * the reset of R while its boot-ID read is pending. The boot-ID result makes the stored record invalid and begins a
     * D1 replacement, which removes the reset of R. The matched run accepts R before or after that result, or in its
     * step with no order between them ([StepOrder]). Both runs hold the reset of R at one moment, so both restarts are
     * cleared, unless the replacement provably comes first. The lost debit covers the check of Z in each order.
     */
    @Test
    fun `a reloaded reset that a D1 replacement removes is shared unless the replacement provably comes first`() {
        StepOrder.entries.forEach { order ->
            var startedProcesses = 0
            val restarted = faultyReservationWorld(C0) {
                if (++startedProcesses == 2) locksStartingLater() else C2Design()
            }
            val runs = MatchedRuns(restarted = restarted)
            runs.inBoth { it.start() }
            val first = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            assertEquals("$order: the matched run denies Q", null, runs.submitPin().first)
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnFalse) } // the reservation of Q
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            assertEquals("$order: the matched run denies Z", null, runs.submitPin().first)
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reservation of Z
            runs.inRestarted { world ->
                world.kill()
                world.start(boot = null)
            }
            val bootResult = { world: ModelWorld -> world.live.bootResult(KNOWN) }
            val acceptR = { world: ModelWorld -> world.live.returnCheck(checkNotNull(first.first), correct = true) }
            runs.inOrder(order, matchedAction = acceptR, restartedAction = bootResult)
            val readiness = runs.restarted.live.readiness()
            assertEquals("$order: the boot-ID result begins a D1 replacement", Readiness.Replacing, readiness)
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            val comparison = runs.compare()
            val cleared = if (order.earlier) 0 else 2
            assertEquals("$order: clearedRestarts is $cleared", cleared, comparison.clearedRestarts)
            val debit = comparison.effects.first().occurrences.single { it.residual == Residual.MemoryOnlyDebit }
            assertEquals("$order: the lost debit covers the check of Z", 1, debit.covered)
            val residuals = setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit, Residual.UnfinishedCheck)
            assertD3(D3Verdict.AdoptedDeparture, residuals, comparison)
        }
    }

    /**
     * Only the run with restarts accepts R and admits Z, whose reservation returns false, and restart 1 loses that
     * debit. Only that run then admits Q, which the lost debit covers, and accepts Q as correct: an extra reset of
     * count 1. The acceptance of Q comes before or after the matched acceptance of R, or in its step with no order
     * between them ([StepOrder]). Once both reset writes return, both runs hold the same idle state, which clears the
     * extra reset whatever its order. Restart 2 starts a process that debits no PIN, and both runs get a wrong PIN.
     */
    @Test
    fun `an extra reset explains nothing unless it is accepted provably after both runs hold a shared reset`() {
        StepOrder.entries.forEach { order ->
            var startedProcesses = 0
            val restarted = faultyReservationWorld(C0) {
                if (++startedProcesses < 3) C2Design() else reserveNoDebit()
            }
            val runs = MatchedRuns(restarted = restarted)
            runs.inBoth { it.start() }
            val first = runs.submitPin()
            runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
            runs.inRestarted { it.live.returnCheck(checkNotNull(first.second), correct = true) }
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            assertEquals("$order: the matched run denies Z", null, runs.submitPin().first)
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnFalse) } // the reservation of Z
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            val extraPin = checkNotNull(runs.submitPin().second) { "the run with restarts admits Q" }
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reservation of Q
            val acceptQ = { world: ModelWorld -> world.live.returnCheck(extraPin, correct = true) }
            val acceptR = { world: ModelWorld -> world.live.returnCheck(checkNotNull(first.first), correct = true) }
            runs.inOrder(order, matchedAction = acceptR, restartedAction = acceptQ)
            runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of Q
            val beforeIdle = runs.restarted.cut - 1
            runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the reset write of R
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            runs.sharedPin(correct = false)
            val comparison = runs.compare()
            val explained = if (order.earlier || order == StepOrder.Unordered) 0 else 1
            val explainedBefore = comparison.earlierCuts[beforeIdle].resetCapacity
            assertEquals("$order: the extra reset explains capacity $explained", explained, explainedBefore)
            assertEquals("$order: after the idle state, the extra reset explains 0", 0, comparison.resetCapacity)
            assertD3(D3Verdict.Failed, setOf(Residual.StorageBlockage, Residual.MemoryOnlyDebit), comparison)
        }
    }

    /**
     * Restart 1 loses a held check, and the matched check then returns. Later the run with restarts gains an extra
     * entry: when the check of a shared PIN returns there first ([laterExtraEntry]), or after a reset that both runs
     * hold ([earlyEntryAfterSharedReset]).
     */
    @Test
    fun `an unfinished check covers no entry after the matched check returns, even after a shared reset`() {
        listOf(false, true).forEach { sharedReset ->
            val runs = MatchedRuns()
            val (held, _) = runs.inBoth { world -> world.start().startCheck() }
            runs.inRestarted { world ->
                world.kill()
                world.start()
            }
            runs.inMatched { it.live.returnCheck(held, correct = false) }
            if (sharedReset) runs.earlyEntryAfterSharedReset() else runs.laterExtraEntry()
            val comparison = runs.compare()
            val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
            assertEquals("shared reset $sharedReset: no residual covers the entry", unexplained, comparison.unexplained)
            assertD3(D3Verdict.Failed, setOf(Residual.UnfinishedCheck), comparison)
        }
    }

    /**
     * Both runs hold the conservative delay of an earlier boot until u = 40 s, and restart 1 learns the known boot ID
     * (R-007/10). After the matched delay ended, the run with restarts gains an extra entry ([laterExtraEntry]).
     */
    @Test
    fun `an earlier admission covers no entry after the matched conservative delay ends`() {
        val earlierBoot = { c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L)) }
        val runs = MatchedRuns(earlierBoot(), earlierBoot())
        runs.inBoth { it.start(boot = BootId.Unknown) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inBoth { it.advance(10_000L) }
        listOf(runs.matched, runs.restarted).forEach { world ->
            runs.inOnly(world) { it.live.completeWrite(WriteEnd.ReturnTrue) }
        }
        runs.laterExtraEntry(correct = true)
        val comparison = runs.compare()
        val unexplained = listOf("restart 1: ExtraEntries 1, permitted 0")
        assertEquals("the earlier admission covers no entry after the delay", unexplained, comparison.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.EarlierAdmission), comparison)
    }

    /**
     * Both runs hold the conservative delay of an earlier boot until u = 60 s, and restart 1 learns the known boot ID
     * at u = 30 s, which removes all 30 s (R-007/10).
     * - With C2 in both runs, the run with restarts uses the entry that the removal permits, so its next lock starts
     *   30 s earlier. The removal still explains the 30 s at the end.
     * - When both runs instead wait until the delay ends, both hold the same idle record of count 5, which clears
     *   restart 1. A design that then ends the next lock 30 s early fails the run.
     */
    @Test
    fun `an earlier admission explains its earlier lock, but nothing after both runs hold the same idle state`() {
        val stored = earlierBootLock(elapsedUntil = 60_000L)
        val clock = ModelClock(ModelClock.W0, 30_000L)
        val earlierLock = MatchedRuns(c2World(stored, clock), c2World(stored, clock))
        earlierLock.inBoth { it.start(boot = BootId.Unknown) }
        earlierLock.inRestarted { world ->
            world.kill()
            world.start()
        }
        earlierLock.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry write
        val (denied, early) = earlierLock.submitPin()
        assertNull("the matched run denies the PIN during the delay", denied)
        earlierLock.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        earlierLock.inRestarted { it.live.returnCheck(checkNotNull(early), correct = false) }
        earlierLock.inBoth { it.advance(30_000L) }
        earlierLock.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry write
        val late = checkNotNull(earlierLock.submitPin().first) { "the matched run admits the next PIN" }
        earlierLock.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        earlierLock.inMatched { it.live.returnCheck(late, correct = false) }
        val explained = earlierLock.compare()
        assertEquals("the next lock of the run with restarts ends 30 s earlier", 30_000L, explained.removedDelayMs)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.EarlierAdmission), explained)

        var startedProcesses = 0
        val faulty = ModelWorld(stored, clock, KNOWN, reservationOf = null) {
            if (++startedProcesses < 2) C2Design() else shortenedLocks()
        }
        val idle = MatchedRuns(c2World(stored, clock), faulty)
        idle.inBoth { it.start(boot = BootId.Unknown) }
        idle.inRestarted { world ->
            world.kill()
            world.start()
        }
        idle.inBoth { it.advance(30_000L) }
        listOf(idle.matched, idle.restarted).forEach { world ->
            idle.inOnly(world) { it.live.completeWrite(WriteEnd.ReturnTrue) } // the expiry writes
        }
        idle.submitPin()
        idle.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        val comparison = idle.compare()
        val defect = "lock time 30000 ms differs, and the restarts after the last reset or idle state that both runs " +
            "held removed 0 ms"
        assertEquals("the idle state clears restart 1", listOf(defect), comparison.unexplained)
        assertD3(D3Verdict.Failed, setOf(Residual.EarlierAdmission), comparison)
    }

    /**
     * Both runs hold the conservative delay of an earlier boot until u = 40 s, and restart 1 learns the known boot ID
     * (R-007/10) at u = 35 s while its provider check cannot complete. The decision permits the 5 s that the known ID
     * removes. The providers recover at once or 3 s later, and the run with restarts then removes what remains of the
     * delay. When the providers fail from the start, process 1 dies Unavailable, so restart 1 has no measure and the
     * verdict is Unmeasured, even after a second restart before the recovery. When they fail from the restart on, the
     * verdict is AdoptedDeparture.
     */
    @Test
    fun `an earlier admission decided while Unavailable explains the delay removed after the recovery`() {
        val earlierBoot = { c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L)) }
        val failing = { world: ModelWorld ->
            world.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured)
        }
        val outages = listOf(
            Triple("an outage from the start", true, false),
            Triple("an outage from the restart", false, false),
            Triple("an outage until a second restart", true, true),
        )
        outages.forEach { (outage, fromTheStart, secondRestart) ->
            listOf(0L, 3_000L).forEach { waitMs ->
                val runs = MatchedRuns(earlierBoot(), earlierBoot())
                if (fromTheStart) runs.inBoth(failing)
                runs.inBoth { it.start(boot = BootId.Unknown) }
                if (!fromTheStart) runs.inBoth(failing)
                runs.inRestarted { world ->
                    world.kill()
                    world.start()
                }
                if (secondRestart) runs.inRestarted { it.kill() }
                if (waitMs > 0L) runs.inBoth { it.advance(waitMs) }
                runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
                if (secondRestart) runs.inRestarted { it.start() }
                runs.inBoth { it.live.checkProviders() }
                val comparison = runs.compare()
                val case = "$outage, recovery after $waitMs ms"
                val permitted = runs.restarted.occurrences
                    .filter { it.residual == Residual.EarlierAdmission }
                    .map { it.delayMs }
                assertEquals("$case: the decision permits the 5 s that rule d kept", listOf(5_000L), permitted)
                val removed = comparison.removedDelayMs
                assertEquals("$case: the delay left at the recovery is removed", 5_000L - waitMs, removed)
                assertEquals("$case: the decision explains the delay", emptyList<String>(), comparison.unexplained)
                val recovery = Residual.ProviderRecovery.takeIf { fromTheStart }
                val verdict = if (fromTheStart) D3Verdict.Unmeasured else D3Verdict.AdoptedDeparture
                assertD3(verdict, setOfNotNull(recovery, Residual.EarlierAdmission), comparison)
            }
        }
    }

    /**
     * Both runs hold the conservative delay of an earlier boot until u = 40 s. A provider fault that neither old
     * process checks leaves the dying process LockedOut. Its successor starts with UNKNOWN, is Unavailable, and learns
     * the known boot ID at a retry before its first trusted step. The restart shows the removed delay, and the
     * residual permits it once.
     */
    @Test
    fun `an earlier admission at a retry before the first trusted step counts the removed delay once`() {
        val earlierBoot = { c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L)) }
        val runs = MatchedRuns(earlierBoot(), earlierBoot())
        runs.inBoth { it.start(boot = BootId.Unknown) }
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inRestarted { world ->
            world.kill()
            world.start(boot = BootId.Unknown)
        }
        runs.inRestarted { it.live.bootResult(it.bootId) }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inRestarted { it.live.checkProviders() }
        val comparison = runs.compare()
        val removed = comparison.effects.single().removedDelayMs
        assertEquals("restart 1 removes the 5 s that rule d kept, once", 5_000L, removed)
        assertD3(D3Verdict.AdoptedDeparture, setOf(Residual.EarlierAdmission), comparison)
    }

    /**
     * Both runs are Unavailable from the start with the conservative delay of an earlier boot until u = 40 s, and
     * restart 1 learns the known boot ID. After the providers recover, the matched process refuses a PIN in that delay,
     * and the run with restarts lets it enter the verifier. The earlier admission covers that entry. Restart 1 has no
     * measure, so the verdict is Unmeasured.
     */
    @Test
    fun `an earlier admission covers an entry that the matched delay refuses after a recovery from Unavailable`() {
        val earlierBoot = { c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L)) }
        val runs = MatchedRuns(earlierBoot(), earlierBoot())
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inBoth { it.start(boot = BootId.Unknown) }
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inBoth { it.live.checkProviders() }
        val (matchedPin, restartedPin) = runs.submitPin()
        assertTrue("the matched delay refuses the PIN", matchedPin == null)
        assertTrue("the run with restarts admits the PIN", restartedPin != null)
        repeat(2) { runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) } } // the expiry write, then the PIN
        val entries = runs.matched.entries() to runs.restarted.entries()
        assertEquals("the PIN enters the verifier only in the run with restarts", 0 to 1, entries)
        val comparison = runs.compare()
        assertEquals("the earlier admission covers the entry", emptyList<String>(), comparison.unexplained)
        assertD3(D3Verdict.Unmeasured, setOf(Residual.ProviderRecovery, Residual.EarlierAdmission), comparison)
    }

    @Test
    fun `an occurrence in a comparison permits only the entries that it covers, within its permit`() {
        val recovery = ResidualOccurrence(Residual.ProviderRecovery, 1, entries = null, covered = 1)
        val effect = RestartEffect(1, 2, 0, 0L, listOf(recovery))
        val failure = listOf("restart 1: ExtraEntries 2, permitted 1")
        assertEquals("the recovery permits only the entry that it covers", failure, effect.unexplained())
        val held = ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1, covered = 1)
        val explained = effect.copy(occurrences = listOf(recovery, held))
        assertEquals("an unfinished check covers the other entry", emptyList<String>(), explained.unexplained())
        assertThrows(IllegalArgumentException::class.java) { held.copy(covered = 2) }
        assertThrows(IllegalArgumentException::class.java) { effect.copy(extraEntries = 0) }
    }

    @Test
    fun `a memory-only debit lost while Unavailable gives Unmeasured, not Failed`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        runs.submitPin()
        runs.inBoth { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) }
        runs.inBoth { it.live.checkProviders() }
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnFalse) } // the reservation installs count 1 in Unavailable
        runs.inRestarted { world ->
            world.kill()
            world.start()
        }
        runs.inMatched { it.live.runRetry() }
        runs.inMatched { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inBoth { it.supplyProviderResults(Compatibility.Compatible, Credentials.Configured) }
        runs.inBoth { it.live.checkProviders() }
        val comparison = runs.compare()
        assertEquals("the matched run is at count 1 and the restarted run at 0", 1, comparison.restoredCapacity)
        assertEquals("restart 1 measures no capacity", null, comparison.effects.single().restoredCapacity)
        val residuals = setOf(Residual.StorageBlockage, Residual.ProviderRecovery, Residual.MemoryOnlyDebit)
        assertD3(D3Verdict.Unmeasured, residuals, comparison)
    }

    @Test
    fun `a cancellation goes to both runs, even one that changes nothing`() {
        val oneRun = MatchedRuns()
        val (matchedPin, _) = oneRun.inBoth { it.start().startCheck() }
        assertThrows(IllegalStateException::class.java) { oneRun.inMatched { it.live.cancel(matchedPin) } }
        val nothingToCancel = MatchedRuns()
        nothingToCancel.inBoth { it.start() }
        assertThrows(IllegalStateException::class.java) { nothingToCancel.inRestarted { it.live.cancel(1) } }
        val paired = MatchedRuns()
        val (first, second) = paired.inBoth { it.start().startCheck() }
        val ids = mapOf(paired.matched to first, paired.restarted to second)
        paired.inBoth { it.live.cancel(ids.getValue(it)) }
        val cancelled = listOf(paired.matched, paired.restarted).map { it.ledger.events<ModelEvent.Cancelled>().size }
        assertEquals("each run cancels its own operation", listOf(1, 1), cancelled)
    }

    @Test
    fun `a shared cancellation refuses operations of other requests, such as a prompt or an earlier PIN`() {
        val promptAndPin = MatchedRuns()
        promptAndPin.inBoth { it.start() }
        val (_, prompt) = promptAndPin.requestFingerprint()
        val (pin, _) = promptAndPin.submitPin()
        val pinOrPrompt = mapOf(promptAndPin.matched to pin, promptAndPin.restarted to prompt)
        val cancelPinOrPrompt = { world: ModelWorld -> world.live.cancel(checkNotNull(pinOrPrompt.getValue(world))) }
        assertThrows(IllegalStateException::class.java) { promptAndPin.inBoth(cancelPinOrPrompt) }

        val repeated = MatchedRuns()
        val (matchedFirst, restartedFirst) = repeated.inBoth { it.start().startCheck() }
        val first = mapOf(repeated.matched to matchedFirst, repeated.restarted to restartedFirst)
        repeated.inBoth { it.live.returnCheck(first.getValue(it), correct = false) }
        val (matchedSecond, _) = repeated.inBoth { it.live.startCheck() }
        val currentOrEarlier = mapOf(repeated.matched to matchedSecond, repeated.restarted to restartedFirst)
        val cancelCurrentOrEarlier = { world: ModelWorld -> world.live.cancel(currentOrEarlier.getValue(world)) }
        assertThrows(IllegalStateException::class.java) { repeated.inBoth(cancelCurrentOrEarlier) }
    }

    @Test
    fun `a shared step refuses requests that differ in kind, caller, or purpose between the two runs`() {
        val otherRequests = listOf<(ModelProcess) -> Int?>(
            { it.requestFingerprint() },
            { it.submitPin(caller = Caller.Overlay) },
            { it.submitPin(purpose = Purpose.PIN_CHANGE) },
        )
        otherRequests.forEach { otherRequest ->
            val runs = MatchedRuns()
            runs.inBoth { it.start() }
            val differing = { world: ModelWorld ->
                if (world === runs.matched) world.live.submitPin() else otherRequest(world.live)
            }
            assertThrows(IllegalStateException::class.java) { runs.inBoth(differing) }
        }
    }

    private fun effect(
        restart: Int = 1,
        entries: Int = 0,
        capacity: Int? = 0,
        delayMs: Long? = 0L,
        occurrences: List<ResidualOccurrence> = emptyList(),
    ) = RestartEffect(restart, entries, capacity, delayMs, occurrences)

    private fun comparison(
        extraEntries: Int = 0,
        restoredCapacity: Int? = 0,
        removedDelayMs: Long? = 0L,
        entriesBeforeRestarts: Int = 0,
        effects: List<RestartEffect> = emptyList(),
    ) = D3Comparison(extraEntries, restoredCapacity, removedDelayMs, entriesBeforeRestarts, effects)

    @Test
    fun `a difference that no restart up to its cut caused fails D3, even after the difference closed`() {
        val capacityOnce =
            CutMeasures(cut = 3, restarts = 1, restoredCapacity = 1, removedDelayMs = 0L, extraResets = 0)
        val closed = comparison(effects = listOf(effect())).copy(earlierCuts = listOf(capacityOnce))
        assertEquals("the closed difference is the largest one", 1, closed.largestRestoredCapacity)
        val unexplainedCut = listOf("cut 3: capacity 1 differs, and the restarts restored 0")
        assertEquals("cut 3 is unexplained", unexplainedCut, closed.unexplained)
        assertEquals("a closed difference fails D3", D3Verdict.Failed, closed.verdict)
        val reset = capacityOnce.copy(extraResets = 1, resetCapacity = 1)
        val explained = comparison(effects = listOf(effect())).copy(earlierCuts = listOf(reset))
        assertEquals("an extra reset explains the difference", D3Verdict.AdoptedDeparture, explained.verdict)
        val beforeRestart = capacityOnce.copy(cut = 0, restarts = 0, removedDelayMs = 2_000L)
        val laterEffect = effect(capacity = 1, delayMs = 2_000L)
        val laterRestart = comparison(effects = listOf(laterEffect)).copy(earlierCuts = listOf(beforeRestart))
        val expected = listOf(
            "restart 1: RestoredCapacity 1, permitted 0",
            "restart 1: RemovedDelay 2000, permitted 0",
            "cut 0: capacity 1 differs, and the restarts restored 0",
            "cut 0: lock time 2000 ms differs, and the restarts removed 0 ms",
        )
        assertEquals("a later restart explains no earlier difference", expected, laterRestart.unexplained)
    }

    @Test
    fun `a comparison keeps the difference measured at each earlier cut of a real run`() {
        val runs = MatchedRuns(c2World(LockoutRecord(1)), c2World(LockoutRecord(1)))
        runs.inBoth { it.start() }
        runs.submitPin()
        runs.inRestarted { it.kill() }
        runs.inRestarted { it.start() }
        val pin = checkNotNull(runs.submitPin().second)
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inRestarted { it.live.returnCheck(pin, correct = true) }
        val atReset = runs.compare()
        runs.inBoth { it.advance(1_000L) }
        val later = runs.compare()
        val kept = later.earlierCuts.last()
        assertEquals("the cut of the reset keeps its capacity", atReset.restoredCapacity, kept.restoredCapacity)
        assertEquals("the cut of the reset keeps its extra reset", atReset.extraResets, kept.extraResets)
        assertEquals("one restart came before that cut", 1, kept.restarts)
    }

    @Test
    fun `a schedule refuses two results for the check of one entered PIN`() {
        val runs = MatchedRuns()
        runs.inBoth { it.start() }
        val (matchedPin, restartedPin) = runs.submitPin()
        runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
        runs.inMatched { it.live.returnCheck(checkNotNull(matchedPin), correct = false) }
        assertThrows(IllegalStateException::class.java) {
            runs.inRestarted { it.live.returnCheck(checkNotNull(restartedPin), correct = true) }
        }
    }
}
