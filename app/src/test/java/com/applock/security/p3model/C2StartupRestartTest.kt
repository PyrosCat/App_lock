package com.applock.security.p3model

import com.applock.security.p3model.SuppliedInput.ProviderResults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Count-first C2 on the protocol model: restarts during startup, cases R1.2 (the B1 READ chain), R1.4 (a read that
 * never returns), and R1.5 (a compatibility check or a credential classification that cannot complete) in the R-007
 * test plan. Each case runs for every caller and purpose, with a wrong, a correct, and an unevaluated PIN
 * ([CUT_RUNS]). A variant with a restart runs in parallel with its matched run without a restart, with the same
 * inputs, provider results, and times, and the D3 comparison gives its verdict. A process that dies before its
 * startup inputs complete enforces no count, so its restart has no capacity or lock time to compare. R-007/11
 * permits the verifier entries that the earlier recovery adds, and the verdict stays Unmeasured. A restart from a
 * completed result that blocks authentication permits no extra entry, whatever residuals its death recorded.
 */
class C2StartupRestartTest {

    @Test
    fun `R1_2 - a restart during the B1 READ chain admits a check before the next retry (R-007_11)`() {
        val blockage = ResidualOccurrence(Residual.StorageBlockage, restart = 1, entries = null, covered = 1)
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { it.supplyNextRead(RecordInput.CannotComplete) }
            val (chain, _) = runs.inBoth { it.start() }
            runs.inRestarted { it.kill() }
            runs.inBoth { it.advance(1_000L) }
            val next = runs.inRestarted { it.start() }
            assertEquals("$run: Unavailable until the next retry", Readiness.Unavailable, chain.readiness())
            assertEquals("$run: Ready on the stored record after the restart", Readiness.Ready, next.readiness())
            val pin = admitOnlyAfterRestart("$run", runs, run)
            runs.inBoth { it.advance(1_000L) }
            runs.inMatched { it.live.readRecord() }
            assertEarlierRecovery("$run", runs, blockage)
            next.finishCheck(run, pin)
            val expected = expectedEffects(run, pin, 5)
            assertEquals("$run: the check runs with count 5 on stored count 4", expected, runs.restarted.effectsOf(pin))
        }
    }

    @Test
    fun `R1_2 - after a restart during the B1 READ chain, the stored lock stays enforced (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(STORED_LOCK), c2World(STORED_LOCK))
            runs.inBoth { it.supplyNextRead(RecordInput.CannotComplete) }
            runs.inBoth { it.start() }
            runs.inRestarted { it.kill() }
            runs.inBoth { it.advance(1_000L) }
            val next = runs.inRestarted { it.start() }
            assertEquals("$run: the stored lock applies after the restart", Readiness.LockedOut, next.readiness())
            assertNoAdmission("$run", runs, run, Residual.StorageBlockage)
        }
    }

    @Test
    fun `R1_2 - when the restarted read also cannot complete, the new process admits no check (R-007_11)`() {
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            runs.inBoth { it.supplyNextRead(RecordInput.CannotComplete) }
            runs.inBoth { it.start() }
            runs.inBoth { it.supplyNextRead(RecordInput.CannotComplete) }
            runs.inRestarted { it.kill() }
            runs.inBoth { it.advance(1_000L) }
            val next = runs.inRestarted { it.start() }
            runs.inMatched { it.live.readRecord() }
            assertEquals("$run: Unavailable after the restart", Readiness.Unavailable, next.readiness())
            assertNoAdmission("$run", runs, run, Residual.StorageBlockage)
        }
    }

    @Test
    fun `R1_4 - an initial read that never returns keeps admission closed until a restart (R-007_11)`() {
        val unmeasured = listOf(
            "restored capacity at the comparison",
            "removed lock time at the comparison",
            "restart 1: RestoredCapacity",
            "restart 1: RemovedDelay",
        )
        CUT_RUNS.forEach { run ->
            val runs = MatchedRuns(c2World(C4), c2World(C4))
            val (held, _) = runs.inBoth { world -> world.start(readRecord = false) }
            runs.inRestarted { it.kill() }
            runs.inBoth { it.advance(10_000L) }
            assertEquals("$run: Loading while the read is held", Readiness.Loading, held.readiness())
            val next = runs.inRestarted { it.start() }
            val pin = admitOnlyAfterRestart("$run", runs, run)
            val comparison = runs.compare()
            assertEquals("$run: one more verifier entry under R-007/11", 1, comparison.extraEntries)
            assertEquals("$run: the held reads give no capacity and no lock time", unmeasured, comparison.unmeasured)
            assertD3(D3Verdict.Unmeasured, setOf(Residual.StorageBlockage), comparison)
            next.finishCheck(run, pin)
            assertEquals(
                "$run: the new check gives the result events of count 5",
                expectedEffects(run, pin, 5),
                runs.restarted.effectsOf(pin),
            )
        }
    }

    @Test
    fun `R1_5 - a restart lets a provider check complete before the matched process recovers (R-007_11)`() {
        val recovery = ResidualOccurrence(Residual.ProviderRecovery, restart = 1, entries = null, covered = 1)
        PROVIDERS.forEach { provider ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                runs.inBoth { it.supply(provider.fault) }
                val (failed, _) = runs.inBoth { it.start() }
                runs.inBoth { it.supply(ModelWorld.CONFIGURED_PROVIDERS) }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                val next = runs.inRestarted { it.start() }
                val case = "$provider $run"
                assertEquals("$case: Unavailable until the next check", Readiness.Unavailable, failed.readiness())
                assertEquals("$case: Ready after its own provider checks", Readiness.Ready, next.readiness())
                val pin = admitOnlyAfterRestart(case, runs, run)
                runs.inBoth { it.advance(1_000L) }
                runs.inMatched { it.live.checkProviders() }
                assertEarlierRecovery(case, runs, recovery)
                next.finishCheck(run, pin)
                val effects = runs.restarted.effectsOf(pin)
                val expected = expectedEffects(run, pin, 5)
                assertEquals("$case: the check runs with count 5 on stored count 4", expected, effects)
            }
        }
    }

    @Test
    fun `R1_5 - after a provider recovery, the stored lock stays enforced (R-007_11)`() {
        PROVIDERS.forEach { provider ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns(c2World(STORED_LOCK), c2World(STORED_LOCK))
                runs.inBoth { it.supply(provider.fault) }
                runs.inBoth { it.start() }
                runs.inBoth { it.supply(ModelWorld.CONFIGURED_PROVIDERS) }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                val next = runs.inRestarted { it.start() }
                val case = "$provider $run"
                val readiness = next.readiness()
                assertEquals("$case: the stored lock applies after the restart", Readiness.LockedOut, readiness)
                assertNoAdmission(case, runs, run, Residual.ProviderRecovery)
            }
        }
    }

    @Test
    fun `R1_5 - a provider fault that persists across the restart admits no check (R-007_11)`() {
        PROVIDERS.forEach { provider ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                runs.inBoth { it.supply(provider.fault) }
                runs.inBoth { it.start() }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                val next = runs.inRestarted { it.start() }
                val case = "$provider $run"
                assertEquals("$case: Unavailable after the restart", Readiness.Unavailable, next.readiness())
                assertNoAdmission(case, runs, run, Residual.ProviderRecovery)
            }
        }
    }

    @Test
    fun `R1_5 - a provider check that completes with a blocking result admits no check (R-007_11)`() {
        val blockingCases = PROVIDERS.flatMap { provider ->
            provider.blocking.map { (results, readiness) -> Triple(provider, results, readiness) }
        }
        blockingCases.forEach { (provider, blocking, readiness) ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                runs.inBoth { it.supply(provider.fault) }
                runs.inBoth { it.start() }
                runs.inBoth { it.supply(blocking) }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                val next = runs.inRestarted { it.start() }
                val case = "$provider $readiness $run"
                assertEquals("$case: $readiness after the restart", readiness, next.readiness())
                assertNoAdmission(case, runs, run, Residual.ProviderRecovery)
            }
        }
    }

    @Test
    fun `R1_5 - a residual at the restart does not excuse a bypass of a completed blocking result`() {
        val bypasses = listOf(
            Bypass("Blocked with a credential fault", Residual.ProviderRecovery) { runs ->
                runs.inBoth { it.supply(ProviderResults(Compatibility.Blocked, Credentials.CannotComplete)) }
                runs.inBoth { it.start() }
            },
            Bypass("Invalid hidden by a compatibility fault", Residual.ProviderRecovery) { runs ->
                runs.inBoth { it.supply(ProviderResults(Compatibility.CannotComplete, Credentials.Invalid)) }
                runs.inBoth { it.start() }
            },
            Bypass("Invalid with the READ chain", Residual.StorageBlockage) { runs ->
                runs.inBoth { it.supply(ProviderResults(Compatibility.Compatible, Credentials.Invalid)) }
                runs.inBoth { it.supplyNextRead(RecordInput.CannotComplete) }
                runs.inBoth { it.start() }
            },
            Bypass("Invalid during a held PIN check", Residual.UnfinishedCheck) { runs ->
                runs.inBoth { it.start() }
                runs.submitPin()
                runs.inBoth { it.live.completeWrite(WriteEnd.ReturnTrue) }
                runs.inBoth { it.supply(ProviderResults(Compatibility.Compatible, Credentials.Invalid)) }
                runs.inBoth { it.live.checkProviders() }
            },
        )
        bypasses.forEach { bypass ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns()
                bypass.setUp(runs)
                runs.inBoth { it.supply(ModelWorld.CONFIGURED_PROVIDERS) }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                runs.inRestarted { it.start() }
                val case = "$bypass $run"
                admitOnlyAfterRestart(case, runs, run)
                val comparison = runs.compare()
                assertEquals("$case: the extra entry is a bypass", BYPASS, comparison.unexplained)
                assertD3(D3Verdict.Failed, setOf(bypass.residual), comparison)
            }
        }
    }

    @Test
    fun `R1_5 - a restart from a completed blocking result has no residual, and its extra entry fails D3`() {
        PROVIDERS.flatMap { it.blocking.entries }.forEach { (blocking, readiness) ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                runs.inBoth { it.supply(blocking) }
                val (blocked, _) = runs.inBoth { it.start() }
                runs.inBoth { it.supply(ModelWorld.CONFIGURED_PROVIDERS) }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                runs.inRestarted { it.start() }
                val case = "$readiness $run"
                assertEquals("$case: $readiness until the next check", readiness, blocked.readiness())
                admitOnlyAfterRestart(case, runs, run)
                val comparison = runs.compare()
                assertEquals("$case: the extra entry is a bypass", BYPASS, comparison.unexplained)
                assertD3(D3Verdict.Failed, emptySet(), comparison)
            }
        }
    }

    @Test
    fun `R1_5 - a supplied classification that cannot complete is not a provider fault, so the extra entry fails D3`() {
        PROVIDERS.forEach { provider ->
            CUT_RUNS.forEach { run ->
                val runs = MatchedRuns(c2World(C4), c2World(C4))
                val (classified, _) = runs.inBoth { it.start() }
                val fault = provider.fault
                runs.inBoth { it.live.supplyInputs(fault.compatibility, fault.credentials) }
                runs.inRestarted { it.kill() }
                runs.inBoth { it.advance(1_000L) }
                val next = runs.inRestarted { it.start() }
                val case = "$provider $run"
                assertEquals("$case: Unavailable on the classification", Readiness.Unavailable, classified.readiness())
                assertEquals("$case: Ready on the provider results", Readiness.Ready, next.readiness())
                admitOnlyAfterRestart(case, runs, run)
                assertD3(D3Verdict.Failed, emptySet(), runs.compare())
            }
        }
    }

    /**
     * The caller submits a PIN to both runs, and only the restarted process admits it. Its reservation write returns
     * true, so its check starts. Returns the operation ID.
     */
    private fun admitOnlyAfterRestart(case: String, runs: MatchedRuns, run: CutRun): Int {
        val (refused, admitted) = runs.submitPin(run.caller, run.purpose)
        assertNull("$case: no PIN admission without a restart", refused)
        val pin = checkNotNull(admitted) { "$case: the new process admits the PIN" }
        runs.inRestarted { it.live.completeWrite(WriteEnd.ReturnTrue) }
        return pin
    }

    /** Restart 1 caused one extra verifier entry that [occurrence] covers, and it has no capacity or lock time. */
    private fun assertEarlierRecovery(case: String, runs: MatchedRuns, occurrence: ResidualOccurrence) {
        val comparison = runs.compare()
        val effect = comparison.effects.single()
        assertEquals("$case: one more verifier entry at restart 1", 1, effect.extraEntries)
        val covered = "$case: ${occurrence.residual} at restart 1 covers the entry"
        assertEquals(covered, listOf(occurrence), effect.occurrences)
        assertEquals("$case: no capacity and no lock time at restart 1", RESTART_UNMEASURED, comparison.unmeasured)
        assertD3(D3Verdict.Unmeasured, setOf(occurrence.residual), comparison)
    }

    /** Neither run admits a PIN, so nothing departs, and the comparison stays Unmeasured with [residual]. */
    private fun assertNoAdmission(case: String, runs: MatchedRuns, run: CutRun, residual: Residual) {
        val (refused, admitted) = runs.submitPin(run.caller, run.purpose)
        assertNull("$case: no PIN admission without a restart", refused)
        assertNull("$case: no PIN admission after the restart", admitted)
        val comparison = runs.compare()
        assertFalse("$case: no departure", comparison.departs)
        assertD3(D3Verdict.Unmeasured, setOf(residual), comparison)
    }

    /** A run whose process dies with both a completed blocking result and the cause of [residual]. */
    private class Bypass(private val name: String, val residual: Residual, val setUp: (MatchedRuns) -> Unit) {
        override fun toString(): String = name
    }

    /** One provider: its fault, and each completed result of its check that still blocks authentication. */
    private class Provider(
        private val name: String,
        val fault: ProviderResults,
        val blocking: Map<ProviderResults, Readiness>,
    ) {
        override fun toString(): String = name
    }

    private companion object {
        /** Count 5 with the 30 s lock of the current boot, which ends at E0 + 30 s. */
        val STORED_LOCK = LockoutRecord(5, Deadline(ModelClock.W0 + 30_000L, ModelClock.E0 + 30_000L, KNOWN))

        val RESTART_UNMEASURED = listOf("restart 1: RestoredCapacity", "restart 1: RemovedDelay")

        val BYPASS = listOf("restart 1: ExtraEntries 1, permitted 0 after a completed blocking result")

        val PROVIDERS = listOf(
            Provider(
                "compatibility",
                ProviderResults(Compatibility.CannotComplete, Credentials.Configured),
                mapOf(ProviderResults(Compatibility.Blocked, Credentials.Configured) to Readiness.CompatibilityBlocked),
            ),
            Provider(
                "credentials",
                ProviderResults(Compatibility.Compatible, Credentials.CannotComplete),
                mapOf(
                    ProviderResults(Compatibility.Compatible, Credentials.Invalid) to Readiness.CredentialInvalid,
                    ProviderResults(Compatibility.Compatible, Credentials.ConfirmedEmpty) to Readiness.SetupRequired,
                ),
            ),
        )

        fun ModelWorld.supply(results: ProviderResults) =
            supplyProviderResults(results.compatibility, results.credentials)
    }
}
