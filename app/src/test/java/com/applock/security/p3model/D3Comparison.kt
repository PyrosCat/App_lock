package com.applock.security.p3model

import java.util.Collections

/** The three results that D3 prohibits in a run with restarts, compared with its matched run (section 3.4). */
enum class D3Measure { ExtraEntries, RestoredCapacity, RemovedDelay }

/** The restart residuals of the R-007 test plan that can explain a departure from D3, and whether each is adopted. */
enum class Residual(val id: String, val adopted: Boolean) {
    /** A process learns a known boot ID, and the dead one had neither a known ID nor earlier-boot proof. */
    EarlierAdmission("R-007/10", adopted = true),

    /**
     * A storage call that kept authentication closed had not returned, or its retries had not succeeded. This includes
     * a pending record read and an unfinished READ chain of B1.
     */
    StorageBlockage("R-007/11", adopted = true),

    /**
     * A compatibility check or a credential classification of the dead process could not complete. A restarted process
     * whose own checks give Compatible and Configured before the matched process recovers can admit more checks. This
     * extension of R-007/11 permits those verifier entries only: no capacity, no lock time, and no admission in
     * CompatibilityBlocked, CredentialInvalid, or SetupRequired.
     */
    ProviderRecovery("R-007/11", adopted = true),

    /** Only memory held a C2 debit or its lock, and storage did not hold them. */
    MemoryOnlyDebit("R-007/11", adopted = true),

    /** A PIN check had not returned, and no storage call was blocked. */
    UnfinishedCheck("R-007/12", adopted = true),

    /** A D1 replacement was pending and none of its writes had committed. The lead has not adopted R-007/13. */
    LostReplacement("R-007/13", adopted = false),
}

/**
 * One residual that one restart caused, with the amount of each measure that it permits under the test plan.
 * - R-007/11 sets no number of verifier entries for a blockage or a provider check that could not complete (cases
 *   DA13, R1.2, and R1.5). Invariant 1 still gives each entry its own confirmed reservation. These two permit no
 *   capacity or lock time.
 * - A lost debit permits its count, its lock time, and one verifier entry.
 * - R-007/12 permits one entry for each unfinished check, and any further entry fails (case DA14).
 * - R-007/10 permits one entry and the excess conservative delay that the known boot ID removes.
 * - R-007/13 is proposed, so a lost replacement permits no entry.
 *
 * Each entry that an occurrence permits covers one extra entry. A null [entries] stands for no fixed number. An
 * occurrence refuses a number of entries that differs from what its residual permits.
 */
data class ResidualOccurrence(
    val residual: Residual,
    val restart: Int,
    val entries: Int? = 0,
    val capacity: Int = 0,
    val delayMs: Long = 0L,
    /**
     * The extra entries that this occurrence covers in a D3 comparison, or null outside one. A comparison counts only
     * the entries inside the window of the occurrence ([EntryCover]).
     */
    val covered: Int? = null,
) {
    init {
        val (fits, permitted) = when (residual) {
            Residual.StorageBlockage, Residual.ProviderRecovery -> (entries == null) to "no fixed number of entries"
            Residual.MemoryOnlyDebit, Residual.EarlierAdmission -> (entries == 1) to "one entry"
            Residual.UnfinishedCheck -> (entries != null && entries >= 1) to "one entry for each unfinished check"
            Residual.LostReplacement -> (entries == 0) to "no entry"
        }
        require(fits) { "a $residual occurrence permits $permitted" }
        require(covered == null || covered in 0..(entries ?: Int.MAX_VALUE)) {
            "an occurrence covers at most the entries that it permits"
        }
    }

    /** The amount of [measure] that this occurrence permits, or null for no fixed number. */
    fun permits(measure: D3Measure): Long? = when (measure) {
        D3Measure.ExtraEntries -> (covered ?: entries)?.toLong()
        D3Measure.RestoredCapacity -> capacity.toLong()
        D3Measure.RemovedDelay -> delayMs
    }
}

/**
 * What restart [restart] caused: the extra verifier entries of the process that it started ([D3Comparison]), the
 * capacity and the lock time that the restart removed, and the residual occurrences of that restart. The capacity and
 * the lock time compare the last step of the process that died with the first step at which the next process enforces
 * a count. They are null when readiness denied for another reason at that last step, or when the next process never
 * enforced a count.
 */
data class RestartEffect(
    val restart: Int,
    val extraEntries: Int,
    val restoredCapacity: Int?,
    val removedDelayMs: Long?,
    val occurrences: List<ResidualOccurrence>,
    /**
     * The process that died held a completed result that blocks authentication: Blocked compatibility, an Unsupported
     * record, or Invalid or ConfirmedEmpty credentials, also where an earlier row of section 1.4 hid it. No residual
     * permits a verifier entry that bypasses such a result.
     */
    val blockingResult: Boolean = false,
) {
    init {
        require(occurrences.sumOf { it.covered ?: 0 } <= extraEntries) {
            "the occurrences of a restart cover at most its extra entries"
        }
    }

    /** The amount of [measure], or null when it has no value. */
    fun amount(measure: D3Measure): Long? = when (measure) {
        D3Measure.ExtraEntries -> extraEntries.toLong()
        D3Measure.RestoredCapacity -> restoredCapacity?.toLong()
        D3Measure.RemovedDelay -> removedDelayMs
    }

    val departs: Boolean get() = D3Measure.entries.any { (amount(it) ?: 0L) > 0L }

    /** Each measure of this restart that has no value. */
    fun unmeasured(): List<String> = D3Measure.entries.filter { amount(it) == null }.map { "restart $restart: $it" }

    /** Each amount of this restart that its adopted occurrences do not permit, or that a proposed one could explain. */
    fun unexplained(): List<String> = D3Measure.entries.mapNotNull { measure ->
        val amount = amount(measure) ?: 0L
        val permitted = permitted(measure)
        when {
            amount <= 0L -> null
            measure == D3Measure.ExtraEntries && blockingResult ->
                "restart $restart: $measure $amount, permitted 0 after a completed blocking result"
            proposed().isNotEmpty() -> "restart $restart: $measure $amount with proposed ${proposed()}"
            permitted != null && amount > permitted -> "restart $restart: $measure $amount, permitted $permitted"
            else -> null
        }
    }

    /**
     * The amount of [measure], or for a measure without a value, the largest amount that [unexplained] accepts. A
     * larger difference fails whatever the missing value is. Null stands for no fixed number.
     */
    fun bound(measure: D3Measure): Long? = amount(measure) ?: when {
        measure == D3Measure.ExtraEntries && blockingResult -> 0L
        proposed().isNotEmpty() -> 0L
        else -> permitted(measure)
    }

    /** The amount of [measure] that the adopted occurrences permit together, or null for no fixed number. */
    private fun permitted(measure: D3Measure): Long? {
        val limits = occurrences.filter { it.residual.adopted }.map { it.permits(measure) }
        return if (null in limits) null else limits.sumOf { checkNotNull(it) }
    }

    private fun proposed(): List<String> = occurrences.filterNot { it.residual.adopted }.map { it.residual.id }
}

/**
 * The measures after one step of a schedule, before the moment of the comparison: the restored capacity and the
 * removed lock time of the run with restarts against the matched run, the share of each that its extra held resets
 * explain, and the number of restarts up to that step. The restored capacity and the removed lock time are null when
 * either process enforces no count at that cut. The first [clearedRestarts] restarts came provably before both runs
 * held a reset or an idle state, up to that cut, so they explain nothing there.
 */
data class CutMeasures(
    val cut: Int,
    val restarts: Int,
    val restoredCapacity: Int?,
    val removedDelayMs: Long?,
    val extraResets: Int,
    val resetCapacity: Int = 0,
    val resetDelayMs: Long = 0L,
    val clearedRestarts: Int = 0,
)

/** The verdict of a D3 comparison (section 3.4 of the step 2 designs). */
enum class D3Verdict {
    /** The run with restarts shows no departure. */
    Passed,

    /** Each departure stays within what the adopted residuals of the restart that caused it permit. */
    AdoptedDeparture,

    /**
     * No amount exceeds what the adopted residuals permit, but a measure has no value, because a process denied for
     * another reason, such as a pending record read, at the comparison or next to a restart.
     */
    Unmeasured,

    /** A departure exceeds what the adopted residuals of its restart permit, or a proposed one could explain it. */
    Failed,
}

/**
 * The D3 comparison of a run with restarts and its matched run without restarts, at matched times. The measures at
 * the moment of the comparison are the extra verifier entries, the restored attempt capacity, and the removed lock
 * time. The comparison fails a run when a difference has no accepted cause:
 * - An extra verifier entry is an entry of the run with restarts whose request ([MatchedRuns.RequestPlace]) has no
 *   verifier entry in the matched run, or one that came provably later ([EventOrder]), even in the same step. An entry
 *   of the matched run for another request offsets none.
 * - What each restart caused ([RestartEffect]) must stay within what the adopted residual occurrences of that
 *   restart permit, even when the departure ended before the comparison. Each extra entry needs its own cover,
 *   inside the window of one of those occurrences ([EntryCover]).
 * - Between restarts, both processes follow the same rules. So at each cut ([CutMeasures]) and at the moment of the
 *   comparison, the restored capacity and the removed lock time must stay within what the restarts up to that point
 *   restored and removed, plus what the extra resets explain ([ResetAttribution]). An extra wrong PIN or an
 *   unfinished check restores neither capacity nor lock time. A reset that both runs hold for the same request clears
 *   both runs from the moment that both hold it, and so does an idle state that both runs hold after a step
 *   ([idleRecordsByCut]). The restarts before that moment explain nothing after it, and their residuals permit no
 *   later verifier entry, even when a later D1 replacement or restart removes that reset or ends that idle state.
 * - A measure without a value shows no departure ([unmeasured]). A restart without a value explains at most what its
 *   occurrences accept, so a larger difference still fails.
 *
 * A comparison built by [of] holds fixed values. Later steps of either world do not change it, and its lists refuse
 * changes.
 */
data class D3Comparison(
    val extraEntries: Int,
    val restoredCapacity: Int?,
    val removedDelayMs: Long?,
    val entriesBeforeRestarts: Int,
    val effects: List<RestartEffect>,
    /**
     * The resets of accepted correct PINs that still hold in the run with restarts and that the matched run does not
     * hold for the same request. A reset holds in the running process. After a restart, a reset holds only when a write
     * submitted after the reset committed before the restart. A later D1 replacement supersedes the reset in memory at
     * once, and in storage once the replacement commits.
     */
    val extraResets: Int = 0,
    /** The measures after each step of the schedule before the moment of the comparison, in cut order. */
    val earlierCuts: List<CutMeasures> = emptyList(),
    /** The capacity that the extra resets explain at the moment of the comparison ([ResetAttribution]). */
    val resetCapacity: Int = 0,
    /** The lock time that the extra resets explain at the moment of the comparison ([ResetAttribution]). */
    val resetDelayMs: Long = 0L,
    /**
     * The first restarts, which came provably before both runs held a reset or an idle state, up to the moment of the
     * comparison.
     */
    val clearedRestarts: Int = 0,
) {
    val residuals: Set<Residual> get() = effects.flatMap { it.occurrences }.map { it.residual }.toSet()

    /** The largest restored capacity of the run with restarts at a matched cut, or null when no cut measured it. */
    val largestRestoredCapacity: Int?
        get() = (earlierCuts.map { it.restoredCapacity } + restoredCapacity).filterNotNull().maxOrNull()

    /** The largest lock time that the run with restarts lacked at a matched cut, or null when no cut measured it. */
    val largestRemovedDelayMs: Long?
        get() = (earlierCuts.map { it.removedDelayMs } + removedDelayMs).filterNotNull().maxOrNull()

    /** The run departs at the moment of the comparison, departed at an earlier cut, or departed at a restart. */
    val departs: Boolean
        get() {
            val now = extraEntries > 0 || (restoredCapacity ?: 0) > 0 || (removedDelayMs ?: 0L) > 0L
            val earlier = (largestRestoredCapacity ?: 0) > 0 || (largestRemovedDelayMs ?: 0L) > 0L
            return now || earlier || entriesBeforeRestarts > 0 || effects.any { it.departs }
        }

    /**
     * Each measure that has no value at the moment of the comparison or at a restart. An earlier cut without a value
     * does not count: the process without a value admits nothing at that cut, the extra entries of each restart still
     * count, and the comparison measures the restored capacity and the removed lock time again.
     */
    val unmeasured: List<String>
        get() = buildList {
            if (restoredCapacity == null) add("restored capacity at the comparison")
            if (removedDelayMs == null) add("removed lock time at the comparison")
            effects.forEach { addAll(it.unmeasured()) }
        }

    /** Each departure that no adopted residual occurrence of its restart permits. */
    val unexplained: List<String>
        get() = buildList {
            if (entriesBeforeRestarts > 0) add("$entriesBeforeRestarts extra entries before the first restart")
            effects.forEach { addAll(it.unexplained()) }
            earlierCuts.forEach { cut ->
                val measured = Measured(cut.restoredCapacity, cut.removedDelayMs, cut.resetCapacity, cut.resetDelayMs)
                addAll(beyondRestarts("cut ${cut.cut}: ", cut.clearedRestarts until cut.restarts, measured))
            }
            val atComparison = Measured(restoredCapacity, removedDelayMs, resetCapacity, resetDelayMs)
            addAll(beyondRestarts("", clearedRestarts until effects.size, atComparison))
        }

    /** The differences at one cut, and what the extra resets explain of them. */
    private data class Measured(val capacity: Int?, val delayMs: Long?, val resetCapacity: Int, val resetDelayMs: Long)

    /**
     * Each difference of [measured] that the restarts with an index in [counted] and the extra resets did not cause.
     * An extra reset explains only its own share of each measure ([ResetAttribution]).
     */
    private fun beyondRestarts(place: String, counted: IntRange, measured: Measured): List<String> =
        buildList {
            val restored = restartsTotal(D3Measure.RestoredCapacity, counted)
            val removed = restartsTotal(D3Measure.RemovedDelay, counted)
            val afterShared = " after the last reset or idle state that both runs held"
                .takeIf { counted.first > 0 }.orEmpty()
            val capacity = measured.capacity
            if (capacity != null && restored != null && capacity > restored + measured.resetCapacity) {
                val resets = measured.resetCapacity.takeIf { it > 0 }?.let { " and the extra resets explain $it" }
                val text = "capacity $capacity differs, and the restarts$afterShared restored " +
                    "${atMost(D3Measure.RestoredCapacity, counted)}$restored"
                add("$place$text${resets.orEmpty()}")
            }
            val delayMs = measured.delayMs
            if (delayMs != null && removed != null && delayMs > removed + measured.resetDelayMs) {
                val resets = measured.resetDelayMs.takeIf { it > 0L }?.let { " and the extra resets explain $it ms" }
                val text = "lock time $delayMs ms differs, and the restarts$afterShared removed " +
                    "${atMost(D3Measure.RemovedDelay, counted)}$removed ms"
                add("$place$text${resets.orEmpty()}")
            }
        }

    /** "at most " when a restart with an index in [counted] has no value of [measure], so its sum is a bound. */
    private fun atMost(measure: D3Measure, counted: IntRange): String =
        "at most ".takeIf { effects.slice(counted).any { it.amount(measure) == null } }.orEmpty()

    /**
     * The sum of [measure] over the restarts with an index in [counted]. A restart without a value counts with the
     * largest amount that it may have ([RestartEffect.bound]), so a measured failure stays a failure (decision record
     * section 11, point 1). Null stands for no fixed number.
     */
    private fun restartsTotal(measure: D3Measure, counted: IntRange): Long? =
        effects.slice(counted).map { it.bound(measure) }.takeIf { null !in it }?.sumOf { checkNotNull(it) }

    val verdict: D3Verdict
        get() = when {
            unexplained.isNotEmpty() -> D3Verdict.Failed
            unmeasured.isNotEmpty() -> D3Verdict.Unmeasured
            departs -> D3Verdict.AdoptedDeparture
            else -> D3Verdict.Passed
        }

    companion object {
        /**
         * Compares the running processes of the two worlds of [runs], which one schedule drove at corresponding cuts
         * with equal clocks. It fails when a world changed outside the steps.
         */
        internal fun of(runs: MatchedRuns): D3Comparison {
            runs.checkStepped()
            val matched = runs.matched
            val restarted = runs.restarted
            check(matched.cut == restarted.cut) { "both runs of a schedule are at the same cut" }
            require(matched.restarts == 0) { "the matched run has no restarts" }
            require(!matched.rebooted && !restarted.rebooted) { "D5 governs kernel reboots, not the D3 comparison" }
            val deaths = restarted.ledger.entries.filter { it.event is ModelEvent.ProcessDied }
            val entries = restarted.ledger.entries
            val deathIndices = entries.indices.filter { entries[it].event is ModelEvent.ProcessDied }
            val extra = extraEntriesByGeneration(runs)
            val matchedProcess = matched.live
            val restartedProcess = restarted.live
            val matchedIdle = idleRecordsByCut(matched)
            val restartedIdle = idleRecordsByCut(restarted)
            val idleCuts = matchedIdle.indices.filter { cut ->
                matchedIdle[cut] != null && matchedIdle[cut] == restartedIdle[cut]
            }
            val resets = ResetAttribution(runs, heldResetsByCut(matched), heldResetsByCut(restarted), idleCuts)
            val cleared = { cut: Int -> resets.clearedRestarts(cut, deathIndices) }
            val matchedSteps = trustedStepsByCut(matched)
            val restartedSteps = trustedStepsByCut(restarted)
            // The last cut is the moment of the comparison, whose measures come from the running processes.
            val earlierCuts = (0 until matched.cut - 1).map { cut ->
                val restartedStep = restartedSteps[cut]
                val explained = resets.explained(cut, restartedStep?.enforcedCount, restartedStep?.lockEnd)
                CutMeasures(
                    cut = cut,
                    restarts = deaths.count { it.cut <= cut },
                    restoredCapacity = drop(matchedSteps[cut]?.enforcedCount, restartedStep?.enforcedCount)?.toInt(),
                    removedDelayMs = drop(matchedSteps[cut]?.lockEnd, restartedStep?.lockEnd),
                    extraResets = resets.extraAt(cut).size,
                    resetCapacity = explained.capacity,
                    resetDelayMs = explained.delayMs,
                    clearedRestarts = cleared(cut),
                )
            }
            val last = matched.cut - 1
            val explained = resets.explained(last, restartedProcess.enforcedCount(), restartedProcess.lockEnd())
            return D3Comparison(
                extraEntries = extra.values.sumOf { it.size },
                restoredCapacity = drop(matchedProcess.enforcedCount(), restartedProcess.enforcedCount())?.toInt(),
                removedDelayMs = drop(matchedProcess.lockEnd(), restartedProcess.lockEnd()),
                entriesBeforeRestarts = extra[FIRST_GENERATION].orEmpty().size,
                effects = Collections.unmodifiableList(effects(runs, deathIndices, extra, resets)),
                extraResets = resets.extraAt(last).size,
                earlierCuts = Collections.unmodifiableList(earlierCuts),
                resetCapacity = explained.capacity,
                resetDelayMs = explained.delayMs,
                clearedRestarts = cleared(last),
            )
        }

        /**
         * The resets of accepted correct PINs that the running process of [world] holds. A fingerprint success leaves
         * PIN accounting unchanged, so it has no reset.
         * - A process holds its own resets from their acceptances, and the resets in storage from the record read that
         *   installs the stored record (R-007/4). A process whose read is pending or returns no record holds none of
         *   them, and a dead process holds none.
         * - Storage holds a reset once a write submitted after the reset commits.
         * - A D1 replacement supersedes every earlier reset: in memory when it is submitted, because Replacing enforces
         *   count 11, and in storage when one of its writes commits.
         *
         * Returns the operations whose resets the process holds after each step of the schedule, in cut order, and
         * every holding of each reset ([HeldByCut]).
         */
        private fun heldResetsByCut(world: ModelWorld): HeldByCut {
            val resets = HeldResets(world)
            val after = ArrayList<Set<Int>>()
            world.ledger.entries.forEachIndexed { index, entry ->
                while (after.size < entry.cut) after += resets.current()
                resets.observe(index, entry.event)
            }
            while (after.size < world.cut) after += resets.current()
            return HeldByCut(after, resets.holdings())
        }

        /**
         * The last Step of the running process of [world] after each step of the schedule, in cut order. It is null
         * while no process runs, and while readiness rests on no record, because the process then enforces no count.
         */
        private fun trustedStepsByCut(world: ModelWorld): List<ModelEvent.Step?> {
            val steps = ArrayList<ModelEvent.Step?>()
            var current: ModelEvent.Step? = null
            world.ledger.entries.forEach { entry ->
                while (steps.size < entry.cut) steps += current
                when (val event = entry.event) {
                    is ModelEvent.ProcessStarted, is ModelEvent.ProcessDied -> current = null
                    is ModelEvent.Step -> current = event
                    else -> Unit
                }
            }
            while (steps.size < world.cut) steps += current
            return steps.map { step -> step?.takeIf { it.lockEnd != null } }
        }

        /**
         * The record of the running process of [world] after each step of the schedule, in cut order, while that
         * process is idle ([IdleTrack]), or else null. After a step at which both runs hold the same idle record, that
         * state clears both runs (decision record section 11, point 3).
         */
        private fun idleRecordsByCut(world: ModelWorld): List<LockoutRecord?> {
            val records = ArrayList<LockoutRecord?>()
            val track = IdleTrack(world.ledger.initialRecord)
            world.ledger.entries.forEach { entry ->
                while (records.size < entry.cut) records += track.idleRecord()
                track.observe(entry.event)
            }
            while (records.size < world.cut) records += track.idleRecord()
            return records
        }

        /** The extra verifier entries of the run with restarts in [runs] ([D3Comparison]), by process generation. */
        private fun extraEntriesByGeneration(runs: MatchedRuns): Map<Int, List<ModelEvent.VerifierEntry>> {
            val order = EventOrder(runs)
            val matchedPlaces = runs.requestPlacesOf(runs.matched)
            val restartedPlaces = runs.requestPlacesOf(runs.restarted)
            val matchedIndices = runs.matched.ledger.entries.withIndex().mapNotNull { (index, entry) ->
                (entry.event as? ModelEvent.VerifierEntry)?.let { matchedPlaces.getValue(it.operation) to index }
            }.toMap()
            return runs.restarted.ledger.entries.withIndex().filter { (index, entry) ->
                val event = entry.event as? ModelEvent.VerifierEntry ?: return@filter false
                val matched = matchedIndices[restartedPlaces.getValue(event.operation)]
                matched == null || order.restartedBefore(index, matched)
            }.groupBy({ it.value.generation }, { it.value.event as ModelEvent.VerifierEntry })
        }

        /**
         * What each restart caused, with the ledger index of each death in [deathIndices]: the extra entries of the
         * process that it started ([extra]), and the extra entries that each of its occurrences covers ([EntryCover]).
         */
        private fun effects(
            runs: MatchedRuns,
            deathIndices: List<Int>,
            extra: Map<Int, List<ModelEvent.VerifierEntry>>,
            resets: ResetAttribution,
        ): List<RestartEffect> {
            val restarted = runs.restarted
            val entries = restarted.ledger.entries
            val trustedSteps = trustedStepsByGeneration(entries)
            val lastSteps = entries.filter { it.event is ModelEvent.Step }
                .associate { it.generation to it.event as ModelEvent.Step }
            val occurrences = restarted.occurrences.groupBy { it.restart }
            val blocked = blockedGenerations(entries)
            val cover = EntryCover(runs, resets)
            return deathIndices.mapIndexed { index, deathIndex ->
                val restart = index + 1
                val death = entries[deathIndex]
                val next = death.generation + 1
                val before = lastSteps[death.generation]
                val after = trustedSteps[next]?.firstOrNull()
                val nextExtra = extra[next].orEmpty()
                val covered = cover.covered(deathIndex, nextExtra, occurrences[restart].orEmpty())
                RestartEffect(
                    restart = restart,
                    extraEntries = nextExtra.size,
                    restoredCapacity = drop(before?.enforcedCount, after?.enforcedCount)?.toInt(),
                    removedDelayMs = drop(before?.lockEnd, after?.lockEnd)?.plus(restarted.delayRemovedAfter(restart)),
                    occurrences = Collections.unmodifiableList(covered),
                    blockingResult = death.generation in blocked,
                )
            }
        }

        /**
         * The process generations whose last compatibility, credential, or record result blocks authentication when
         * it completes: Blocked, Invalid, ConfirmedEmpty, or Unsupported. Each input counts on its own, whatever row
         * of section 1.4 gave the readiness.
         */
        private fun blockedGenerations(entries: List<LedgerEntry>): Set<Int> {
            val compatibility = HashMap<Int, Compatibility>()
            val credentials = HashMap<Int, Credentials>()
            val records = HashMap<Int, RecordInput>()
            entries.forEach { entry ->
                val generation = entry.generation
                when (val event = entry.event) {
                    is ModelEvent.ProvidersChecked -> {
                        compatibility[generation] = event.compatibility
                        credentials[generation] = event.credentials
                    }
                    is ModelEvent.RecordRead -> records[generation] = event.input
                    is ModelEvent.InputSupplied -> when (val input = event.input) {
                        is SuppliedInput.Inputs -> {
                            compatibility[generation] = input.compatibility
                            credentials[generation] = input.credentials
                        }
                        is SuppliedInput.Record -> records[generation] = input.input
                        else -> Unit
                    }
                    else -> Unit
                }
            }
            val blockingCredentials = setOf(Credentials.Invalid, Credentials.ConfirmedEmpty)
            return (compatibility.keys + credentials.keys + records.keys).filterTo(HashSet()) { generation ->
                compatibility[generation] == Compatibility.Blocked || credentials[generation] in blockingCredentials ||
                    records[generation] == RecordInput.Unsupported
            }
        }

        /** The steps of each generation in which readiness rests on the record: Ready, LockedOut, or Replacing. */
        private fun trustedStepsByGeneration(entries: List<LedgerEntry>): Map<Int, List<ModelEvent.Step>> =
            entries.filter { (it.event as? ModelEvent.Step)?.lockEnd != null }
                .groupBy({ it.generation }, { it.event as ModelEvent.Step })

        /** How far [restarted] lies below [reference], or zero. Null when either side has no value. */
        private fun drop(reference: Number?, restarted: Number?): Long? =
            if (reference == null || restarted == null) null else maxOf(0L, reference.toLong() - restarted.toLong())

        /** The generation of the first process of a world, which no restart started. */
        private const val FIRST_GENERATION = 1
    }
}

/**
 * Whether the running process of one world is idle, from the events of its ledger in order. An idle process is Ready,
 * and the record in memory equals the record in storage and the last record that the process read or that storage
 * acknowledged to it. It has no queued write and no unsettled PIN operation.
 */
private class IdleTrack(private var stored: LockoutRecord?) {
    private var step: ModelEvent.Step? = null

    /** The last record that the running process read or that storage acknowledged to it. */
    private var durable: LockoutRecord? = null
    private val payloads = HashMap<Int, LockoutRecord>()
    private val queued = HashSet<Int>()
    private val unsettled = HashSet<Int>()

    /** The record in memory while the process is idle, or else null. */
    fun idleRecord(): LockoutRecord? {
        val last = step ?: return null
        val pending = queued.isNotEmpty() || unsettled.isNotEmpty()
        val memory = last.memory?.takeIf { it == stored && it == durable }
        return memory.takeIf { last.readiness == Readiness.Ready && !pending }
    }

    fun observe(event: ModelEvent) {
        when (event) {
            is ModelEvent.ProcessStarted, is ModelEvent.ProcessDied -> {
                step = null
                durable = null
                queued.clear()
                unsettled.clear()
            }
            is ModelEvent.RecordRead -> durable = event.record
            is ModelEvent.WriteSubmitted -> {
                payloads[event.seq] = event.payload
                queued += event.seq
            }
            is ModelEvent.WriteCommitted -> stored = event.payload
            is ModelEvent.WriteReturned -> {
                queued -= event.seq
                if (event.result == true) durable = payloads[event.seq]
            }
            is ModelEvent.WriteDropped -> queued -= event.seq
            is ModelEvent.Admitted -> if (event.kind == OperationKind.Pin) unsettled += event.operation
            is ModelEvent.Settled -> unsettled -= event.operation
            is ModelEvent.Step -> step = event
            else -> Unit
        }
    }
}

/** The resets that the running process of one world holds, from the events of its ledger in order. */
private class HeldResets(world: ModelWorld) {
    private val pins = world.ledger.events<ModelEvent.Admitted>().filter { it.kind == OperationKind.Pin }
        .map { it.operation }.toSet()
    private val replacementWrites = world.ledger.events<ModelEvent.WriteSubmitted>()
        .filter { it.kind == MutationKind.Replacement }.map { it.seq }.toSet()
    private var stored = emptySet<Int>()

    /** The holding of each reset that the running process holds now, by operation. */
    private val held = LinkedHashMap<Int, Holding>()

    private val holdings = LinkedHashMap<Int, MutableList<Holding>>()

    /** Each reset of the running process that storage does not hold yet. */
    private val waiting = mutableListOf<WaitingReset>()

    /** The operations whose resets the running process holds now. */
    fun current(): Set<Int> = held.keys.toSet()

    /** Every holding of each reset so far, by operation, in ledger order. */
    fun holdings(): Map<Int, List<Holding>> = holdings.mapValues { it.value.toList() }

    fun observe(index: Int, event: ModelEvent) {
        when (event) {
            is ModelEvent.ProcessDied -> {
                endAll(index)
                waiting.clear()
            }
            is ModelEvent.RecordRead -> if (event.record != null) stored.forEach { begin(it, index) }
            is ModelEvent.Accepted -> if (event.correct && event.operation in pins) {
                begin(event.operation, index)
                waiting += WaitingReset(event.operation)
            }
            is ModelEvent.WriteSubmitted -> submitted(index, event.seq)
            is ModelEvent.WriteCommitted -> committed(event.seq)
            else -> Unit
        }
    }

    private fun begin(operation: Int, index: Int) {
        if (operation in held) return
        val holding = Holding(index)
        held[operation] = holding
        holdings.getOrPut(operation) { mutableListOf() } += holding
    }

    /** Ends every holding at the ledger entry at index [index]. */
    private fun endAll(index: Int) {
        held.values.forEach { it.end = index }
        held.clear()
    }

    private fun submitted(index: Int, seq: Int) {
        if (seq in replacementWrites) {
            endAll(index)
        } else {
            waiting.filter { it.firstWrite == null }.forEach { it.firstWrite = seq }
        }
    }

    private fun committed(seq: Int) {
        val carried = waiting.filter { it.firstWrite?.let { first -> first <= seq } == true }
        waiting.removeAll(carried)
        stored = if (seq in replacementWrites) emptySet() else stored + carried.map { it.operation }
    }

    /** A reset that storage does not hold yet, and the first write after it, which carries it once it commits. */
    private class WaitingReset(val operation: Int) {
        var firstWrite: Int? = null
    }
}

/**
 * The resets that the running process of one world holds after each step of the schedule, in cut order ([after]), and
 * every holding of each reset, by operation ([holdings]).
 */
private class HeldByCut(val after: List<Set<Int>>, val holdings: Map<Int, List<Holding>>)

/** A holding of one reset: the ledger index at which it began, and the one at which it ended, or null for none. */
private class Holding(val begin: Int) {
    var end: Int? = null
}

/** The capacity and the lock time that the extra resets explain at one cut. */
private data class Explained(val capacity: Int, val delayMs: Long)

/**
 * The order of the events of the two runs of a schedule. Inside one run, the ledger order decides. Across the runs, an
 * event comes first when its step comes first, then when its elapsed time is earlier, and then when fewer external
 * inputs of its step came before it ([MatchedRuns.inputPhasesOf]). Each external input of a step is one moment of both
 * runs, so an input between two events orders them. Two events of different runs are unordered when none of these
 * orders them: neither came provably first.
 */
private class EventOrder(runs: MatchedRuns) {
    private val matched = momentsOf(runs, runs.matched)
    private val restarted = momentsOf(runs, runs.restarted)

    /** Whether entry [index] of the restarted ledger came provably before entry [other] of the matched ledger. */
    fun restartedBefore(index: Int, other: Int): Boolean = restarted[index] < matched[other]

    /** Whether entry [index] of the restarted ledger came provably after entry [other] of the matched ledger. */
    fun restartedAfter(index: Int, other: Int): Boolean = restarted[index] > matched[other]

    /** The moment of a ledger entry: the cut of its step, its elapsed time, and its input phase. */
    private data class Moment(val cut: Int, val elapsedMs: Long, val phase: Int) : Comparable<Moment> {
        override fun compareTo(other: Moment): Int =
            compareValuesBy(this, other, Moment::cut, Moment::elapsedMs, Moment::phase)
    }

    private companion object {
        fun momentsOf(runs: MatchedRuns, world: ModelWorld): List<Moment> {
            val phases = runs.inputPhasesOf(world)
            return world.ledger.entries.mapIndexed { index, entry -> Moment(entry.cut, entry.elapsedMs, phases[index]) }
        }
    }
}

/**
 * The capacity and the lock time that the extra resets of the run with restarts explain at each cut (section 11 of
 * the decision record). An extra reset is a reset of an accepted correct PIN that the run with restarts holds and that
 * the matched run does not hold for the same request. It explains only what it causes:
 * - the count and the active lock that it cleared, as the last Step before the reset shows them;
 * - the later counts and locks of the ladder that the cleared count would have caused.
 *
 * The ladder bound carries the cleared counts forward through each later debit of the run with restarts, up to the cap.
 * A debit is the reservation that a PIN operation installs at the first return of its write, whatever the write
 * returned. A debit therefore counts before its check returns, even when no check follows. The lock of each debit is
 * the lock of its carried count, starting at the admission of its PIN operation. The bound counts every later debit,
 * even a debit that the higher count would have denied. A higher count never has a shorter lock, so the bound never
 * explains less than the cleared count causes.
 *
 * A later reset that both runs hold for the same request clears both runs from the moment that both hold it, and so
 * does an idle state that both runs hold after one of the steps [idleCuts] ([SharedState]). After that moment, an
 * extra reset explains nothing unless its acceptance came provably later, even when a later D1 replacement or restart
 * removes the state that both runs held.
 */
private class ResetAttribution(
    runs: MatchedRuns,
    private val matchedHeld: HeldByCut,
    private val restartedHeld: HeldByCut,
    idleCuts: List<Int>,
) {
    private val matchedPlaces = runs.requestPlacesOf(runs.matched)
    private val restartedPlaces = runs.requestPlacesOf(runs.restarted)
    private val order = EventOrder(runs)

    /** The record that each reset of the run with restarts cleared, by operation. */
    private val cleared = HashMap<Int, Cleared>()

    /** The debits that the run with restarts installed, in ledger order. */
    private val debits = ArrayList<Debit>()

    init {
        val entries = runs.restarted.ledger.entries
        val admittedAt = HashMap<Int, Long>()
        val pins = HashSet<Int>()
        var lastStep: ModelEvent.Step? = null
        entries.forEachIndexed { index, entry ->
            when (val event = entry.event) {
                is ModelEvent.ProcessStarted -> lastStep = null
                is ModelEvent.Step -> lastStep = event
                is ModelEvent.Admitted -> {
                    admittedAt[event.operation] = entry.elapsedMs
                    if (event.kind == OperationKind.Pin) pins += event.operation
                }
                is ModelEvent.Accepted -> if (event.correct && event.operation in pins) {
                    cleared[event.operation] = Cleared(index, lastStep?.memory?.count ?: 0, lastStep?.lockEnd)
                }
                // A design installs only the reservation of its own PIN operation, so each owned install is a debit.
                is ModelEvent.MemoryInstalled -> event.owner?.let { owner ->
                    debits += Debit(index, entry.cut, admittedAt.getValue(owner), event.record.count)
                }
                else -> Unit
            }
        }
    }

    /**
     * The states that both runs held. Each reset that both runs held at one moment counts from the first pair of its
     * holdings that meet. Two holdings meet unless one of them provably ended before the other began ([EventOrder]),
     * so they also meet when nothing orders that end and that beginning. Each idle state that both runs held counts
     * from the end of its step.
     */
    private val shared: List<SharedState> = run {
        val restartedEntries = runs.restarted.ledger.entries
        val matchedEntries = runs.matched.ledger.entries
        val matchedHoldings = matchedHeld.holdings.entries
            .mapNotNull { (operation, holdings) -> matchedPlaces[operation]?.let { it to holdings } }.toMap()
        val resets = restartedHeld.holdings.mapNotNull { (operation, holdings) ->
            val others = restartedPlaces[operation]?.let { matchedHoldings[it] }.orEmpty()
            holdings.firstNotNullOfOrNull { holding ->
                others.firstOrNull { !disjoint(holding, it) }?.let { other ->
                    val cut = maxOf(restartedEntries[holding.begin].cut, matchedEntries[other.begin].cut)
                    SharedState(cut, holding.begin, other.begin)
                }
            }
        }
        val idleStates = idleCuts.map { cut ->
            val restartedLast = restartedEntries.indexOfLast { it.cut <= cut }
            SharedState(cut, restartedLast, matchedEntries.indexOfLast { it.cut <= cut })
        }
        resets + idleStates
    }

    /**
     * Whether one of [restarted], a holding of the run with restarts, and [matched], a holding of the matched run,
     * provably ended before the other began.
     */
    private fun disjoint(restarted: Holding, matched: Holding): Boolean =
        restarted.end?.let { order.restartedBefore(it, matched.begin) } == true ||
            matched.end?.let { order.restartedAfter(restarted.begin, it) } == true

    /** The states that both runs held in cut [cut] or an earlier cut. */
    private fun sharedBy(cut: Int): List<SharedState> = shared.filter { it.cut <= cut }

    /** Whether entry [index] of the restarted ledger came provably before both runs held [state]. */
    private fun provablyBefore(index: Int, state: SharedState): Boolean =
        index < state.restartedSince || order.restartedBefore(index, state.matchedSince)

    /** Whether entry [index] of the restarted ledger came provably after both runs held [state]. */
    private fun provablyAfter(index: Int, state: SharedState): Boolean =
        index > state.restartedSince && order.restartedAfter(index, state.matchedSince)

    /**
     * How many [deaths], ledger indices in the run with restarts, came provably before both runs held a reset or an
     * idle state in cut [cut] or an earlier cut. That state cleared both runs, so it clears those restarts, even when a
     * later D1 replacement or restart removes it.
     */
    fun clearedRestarts(cut: Int, deaths: List<Int>): Int =
        deaths.count { death -> sharedBy(cut).any { provablyBefore(death, it) } }

    /**
     * Whether both runs held a reset or an idle state after the death at ledger index [death] of the run with restarts
     * and before the event at ledger index [event] of that run (decision record section 11, point 3). An event that
     * did not come provably before both runs held that state counts as later.
     */
    fun sharedBetween(death: Int, event: Int): Boolean =
        shared.any { provablyBefore(death, it) && !provablyBefore(event, it) }

    /**
     * The resets that the run with restarts holds after cut [cut], in ledger order. Each is extra (true) when the
     * matched run does not hold a reset for the same request.
     */
    private fun heldAt(cut: Int): List<Pair<Int, Boolean>> {
        if (cut < 0) return emptyList()
        val matchedRequests = matchedHeld.after[cut].mapNotNullTo(HashSet()) { matchedPlaces[it] }
        return restartedHeld.after[cut].sortedBy { cleared.getValue(it).index }
            .map { it to (restartedPlaces[it] !in matchedRequests) }
    }

    /** The extra resets that the run with restarts holds after cut [cut], in ledger order. */
    fun extraAt(cut: Int): List<Int> = heldAt(cut).filter { it.second }.map { it.first }

    /**
     * What the extra resets explain after cut [cut], where the run with restarts enforces [count] and its lock ends at
     * [lockEnd]. An extra reset explains something only when it came provably after both runs held each state that
     * they held up to that cut. A measure without a value explains nothing.
     */
    fun explained(cut: Int, count: Int?, lockEnd: Long?): Explained {
        val boundaries = sharedBy(cut)
        val resets = heldAt(cut).filter { it.second }.map { cleared.getValue(it.first) }
            .filter { reset -> boundaries.all { provablyAfter(reset.index, it) } }
        if (resets.isEmpty()) return Explained(0, 0L)
        val capacity = count?.let { minOf(it + resets.sumOf { reset -> reset.count }, Policy.CAP) - it } ?: 0
        val laterLocks = debits.filter { it.cut <= cut }.mapNotNull { debit ->
            val carried = resets.filter { it.index < debit.index }.sumOf { it.count }
            val carriedCount = minOf(debit.count + carried, Policy.CAP)
            (debit.admittedAt + Policy.duration(carriedCount))
                .takeIf { carried > 0 && carriedCount >= Policy.THRESHOLD }
        }
        val counterfactualEnd = (resets.mapNotNull { it.lockEnd } + laterLocks).maxOrNull()
        val delayMs = if (lockEnd == null || counterfactualEnd == null) 0L else maxOf(0L, counterfactualEnd - lockEnd)
        return Explained(capacity, delayMs)
    }

    /** A reset: its ledger index, and the count and the lock end of the last Step before it. */
    private data class Cleared(val index: Int, val count: Int, val lockEnd: Long?)

    /**
     * A state that both runs held from one moment, the step [cut] of that moment, and the ledger index of each run
     * from which both runs held it ([EventOrder]):
     * - a reset of one request, from the beginning of each of the two holdings that meet ([Holding]), so from the later
     *   of the two beginnings;
     * - the same idle record after step [cut], from the last entry of each run up to that step.
     */
    private class SharedState(val cut: Int, val restartedSince: Int, val matchedSince: Int)

    /** A debit: the ledger index and cut of its install, the elapsed time of its admission, and its count. */
    private data class Debit(val index: Int, val cut: Int, val admittedAt: Long, val count: Int)
}

/**
 * The extra entries that the adopted residual occurrences of each restart cover (section 2.3 of the step 2 designs).
 * An occurrence covers an extra entry of the process that its restart started only inside its window. The window opens
 * at the restart and closes when the matched process ends the counterpart of the cause that the restart removed:
 * - A storage blockage covers every entry while a storage chain that blocked the dead process still denies
 *   authentication in the matched process: the record read and its READ chain, the debit of the same request and then
 *   its check, or a D1 replacement until its acknowledgement. A write that returns false or throws keeps its chain
 *   open through its retries.
 * - An unfinished check covers one entry until the check of the same request returns in the matched process.
 * - A provider recovery covers every entry that the next process admits after its own checks give Compatible and
 *   Configured, until the matched process recovers.
 * - An earlier admission covers one entry while the matched process shows remaining lock time without a known boot ID,
 *   even while readiness denies for another reason.
 * - A lost debit covers one entry, until a reset or an idle state that both runs hold.
 *
 * The matched ledger decides each end at the matched event of the same request, so the order holds inside one step.
 * A restart is a step of the run with restarts only ([MatchedRuns]), so its cut orders it against each event of the
 * matched run. A reset or an idle state that both runs held after a restart also ends every window of that restart,
 * at the verifier entry itself: an entry that did not come provably before both runs held that state gets no cover
 * (decision record section 11, point 3; [ResetAttribution.sharedBetween]).
 *
 * An entry inside a window without a fixed number takes no counted permit. Each other entry takes a permit of the
 * counted window that holds it and closes first.
 */
private class EntryCover(runs: MatchedRuns, private val resets: ResetAttribution) {
    private val matched = runs.matched.ledger.entries
    private val restarted = runs.restarted.ledger.entries
    private val restartedPlaces = runs.requestPlacesOf(runs.restarted)

    /** The ledger index of each request event of the matched run: an admission or a denial. */
    private val matchedRequests = runs.requestIndicesOf(runs.matched)

    /** The state of the matched process before each of its ledger entries, and after the last one. */
    private val matchedStates = ProcessChains(runs.requestPlacesOf(runs.matched)).statesOf(matched)

    /** The state of the running process of the run with restarts before each of its ledger entries. */
    private val restartedStates = ProcessChains(restartedPlaces).statesOf(restarted)

    /** The ledger index of the verifier entry of each operation of the run with restarts. */
    private val entryIndices = restarted.indices.filter { restarted[it].event is ModelEvent.VerifierEntry }
        .associateBy { (restarted[it].event as ModelEvent.VerifierEntry).operation }

    /**
     * [occurrences] of the restart whose process died at ledger index [death], each with the number of the extra
     * entries [extra] that it covers.
     */
    fun covered(
        death: Int,
        extra: List<ModelEvent.VerifierEntry>,
        occurrences: List<ResidualOccurrence>,
    ): List<ResidualOccurrence> {
        val opens = firstMatchedAfter(restarted[death].cut)
        val windows = occurrences.withIndex().filter { it.value.residual.adopted }.flatMap { (index, occurrence) ->
            when (occurrence.residual) {
                Residual.StorageBlockage -> listOf(Window(index, null, blockageEnd(death, opens)))
                Residual.UnfinishedCheck -> restartedStates[death].unfinishedChecks.map { request ->
                    Window(index, 1, firstFrom(opens) { request !in it.openChecks })
                }
                Residual.ProviderRecovery -> listOf(recoveryWindow(index, restarted[death].generation + 1))
                Residual.EarlierAdmission -> listOf(
                    Window(index, occurrence.entries, firstFrom(opens) { !it.conservativeDelay }),
                )
                Residual.MemoryOnlyDebit -> listOf(Window(index, occurrence.entries, Int.MAX_VALUE))
                Residual.LostReplacement -> emptyList()
            }
        }
        val used = IntArray(windows.size)
        val covered = IntArray(occurrences.size)
        extra.forEach { entry ->
            if (resets.sharedBetween(death, entryIndices.getValue(entry.operation))) return@forEach
            val open = windows.indices.filter { windows[it].covers(entry.operation) && windows[it].hasPermit(used[it]) }
            val chosen = open.firstOrNull { windows[it].permits == null } ?: open.minByOrNull { windows[it].end }
            if (chosen != null) {
                used[chosen]++
                covered[windows[chosen].occurrence]++
            }
        }
        return occurrences.mapIndexed { index, occurrence -> occurrence.copy(covered = covered[index]) }
    }

    /**
     * The window of occurrence number [occurrence] of a restart: [permits] entries, or no fixed number for null. It
     * holds each operation of the run with restarts that [admits] and whose request came before the matched ledger
     * index [end].
     */
    private inner class Window(
        val occurrence: Int,
        val permits: Int?,
        val end: Int,
        private val admits: (Int) -> Boolean = { true },
    ) {
        fun covers(operation: Int): Boolean =
            matchedRequests.getValue(restartedPlaces.getValue(operation)) < end && admits(operation)

        fun hasPermit(used: Int): Boolean = permits == null || used < permits
    }

    /**
     * The first matched ledger index from [opens] on at which no storage chain that blocked the process dying at ledger
     * index [death] still denies authentication in the matched process.
     */
    private fun blockageEnd(death: Int, opens: Int): Int {
        val chains = restartedStates[death].blocking
        return firstFrom(opens) { state -> state.denying.none { it in chains } }
    }

    /**
     * The provider window of process generation [generation]: the operations that it admitted while its own last
     * provider check gave Compatible and Configured, requested before the matched process recovers. The matched
     * process recovers at the start of the generation when its inputs already are Compatible and Configured, else at
     * the first matched check or supplied classification that gives them. That end stays, even when a later check of
     * the matched process cannot complete. A supplied classification in the generation is not a provider recovery.
     */
    private fun recoveryWindow(occurrence: Int, generation: Int): Window {
        val start = restarted.indexOfFirst { it.generation == generation && it.event is ModelEvent.ProcessStarted }
        if (start < 0) return Window(occurrence, null, 0)
        val admitted = HashSet<Int>()
        var recovered = false
        restarted.filter { it.generation == generation }.forEach { entry ->
            when (val event = entry.event) {
                is ModelEvent.ProvidersChecked -> recovered = configuredBy(event) == true
                is ModelEvent.InputSupplied -> if (event.input is SuppliedInput.Inputs) recovered = false
                is ModelEvent.Admitted -> if (recovered) admitted += event.operation
                else -> Unit
            }
        }
        val opens = firstMatchedAfter(restarted[start].cut)
        val atStart = matched.take(opens).mapNotNull { configuredBy(it.event) }.lastOrNull() == true
        val recovery = (opens until matched.size).firstOrNull { configuredBy(matched[it].event) == true }
        val end = if (atStart) opens else recovery ?: Int.MAX_VALUE
        return Window(occurrence, null, end) { it in admitted }
    }

    /** The first matched ledger index from [start] on whose state before it meets [predicate], or Int.MAX_VALUE. */
    private fun firstFrom(start: Int, predicate: (ProcessChains.State) -> Boolean): Int =
        (start..matched.size).firstOrNull { predicate(matchedStates[it]) } ?: Int.MAX_VALUE

    /** The ledger index of the first matched entry after the step [cut], or the size of the matched ledger. */
    private fun firstMatchedAfter(cut: Int): Int =
        matched.indexOfFirst { it.cut > cut }.takeIf { it >= 0 } ?: matched.size

    /** Whether [event] gives Compatible and Configured, or null when it gives no compatibility or credentials. */
    private fun configuredBy(event: ModelEvent): Boolean? = when (event) {
        is ModelEvent.ProvidersChecked -> configured(event.compatibility, event.credentials)
        is ModelEvent.InputSupplied -> (event.input as? SuppliedInput.Inputs)?.let {
            configured(it.compatibility, it.credentials)
        }
        else -> null
    }

    private fun configured(compatibility: Compatibility, credentials: Credentials): Boolean =
        compatibility == Compatibility.Compatible && credentials == Credentials.Configured
}

/** A storage chain that keeps authentication closed, by a name that both runs of a schedule share. */
private sealed interface Chain {
    /** The lockout input has not completed: the record read is pending, or the READ chain of B1 runs. */
    data object Read : Chain

    /** The PIN operation of [request] waits for its debit, and then for its check. */
    data class Debit(val request: MatchedRuns.RequestPlace) : Chain

    /** A D1 replacement waits for its acknowledgement. */
    data object Replacement : Chain
}

/** The storage chains, the checks, and the lock of the running process of one ledger, from its events in order. */
private class ProcessChains(private val places: Map<Int, MatchedRuns.RequestPlace>) {
    /**
     * The state of the process before one ledger entry.
     * - [blocking]: the chains that keep storage blocked, as a death leaves them (StorageBlockage). Under C2, a check
     *   starts only after storage acknowledged its debit, so a debit blocks until its check starts or its operation
     *   settles.
     * - [denying]: the chains that deny authentication, a debit also while its check runs.
     * - [unfinishedChecks]: the requests whose checks started and have not returned.
     * - [openChecks]: the requests whose PIN operations have neither a returned check nor a settlement.
     * - [conservativeDelay]: the last step of the process shows remaining lock time without a known boot ID, even
     *   while readiness denies for another reason.
     */
    data class State(
        val blocking: Set<Chain>,
        val denying: Set<Chain>,
        val unfinishedChecks: List<MatchedRuns.RequestPlace>,
        val openChecks: Set<MatchedRuns.RequestPlace>,
        val conservativeDelay: Boolean,
    )

    private var readOpen = false
    private val pins = LinkedHashMap<Int, Pin>()
    private val mutations = HashMap<Int, Int>()
    private var replacement: Int? = null
    private var replacementCommitted = false
    private var bootKnown = false

    /** The last step showed remaining lock time, even while readiness denied for another reason. */
    private var lockHeld = false

    /** The state before each entry of [entries], and after the last one. */
    fun statesOf(entries: List<LedgerEntry>): List<State> = buildList {
        entries.forEach { entry ->
            add(state())
            observe(entry.event)
        }
        add(state())
    }

    private fun state(): State {
        val open = pins.filterValues { !it.settled && !it.suppressed }
        return State(
            blocking = buildSet {
                if (readOpen) add(Chain.Read)
                open.filterValues { it.reserved && !it.entered }.keys.forEach { add(Chain.Debit(places.getValue(it))) }
                if (replacement != null && replacementCommitted) add(Chain.Replacement)
            },
            denying = buildSet {
                if (readOpen) add(Chain.Read)
                open.filterValues { it.reserved && !it.returned }.keys.forEach { add(Chain.Debit(places.getValue(it))) }
                if (replacement != null) add(Chain.Replacement)
            },
            unfinishedChecks = pins.filterValues { it.entered && !it.returned }.keys.map { places.getValue(it) },
            openChecks = open.filterValues { !it.returned }.keys.mapTo(HashSet()) { places.getValue(it) },
            conservativeDelay = lockHeld && !bootKnown,
        )
    }

    private fun observe(event: ModelEvent) {
        if (event is ModelEvent.ProcessStarted || event is ModelEvent.ProcessDied) {
            readOpen = event is ModelEvent.ProcessStarted
            pins.clear()
            replacement = null
            bootKnown = false
            lockHeld = false
        }
        observeStorage(event)
        observeOperations(event)
    }

    /** The lockout input, the writes, and the boot ID of the process. */
    private fun observeStorage(event: ModelEvent) {
        when (event) {
            is ModelEvent.RecordRead -> lockoutInput(event.input)
            is ModelEvent.InputSupplied -> (event.input as? SuppliedInput.Record)?.let { lockoutInput(it.input) }
            is ModelEvent.WriteSubmitted -> submitted(event)
            is ModelEvent.WriteCommitted -> if (mutations[event.seq] == replacement) replacementCommitted = true
            is ModelEvent.WriteReturned -> if (event.result == true && mutations[event.seq] == replacement) {
                replacement = null
            }
            is ModelEvent.BootIdRead -> if (event.result is BootId.Known) bootKnown = true
            else -> Unit
        }
    }

    /**
     * The PIN operations, the readiness, and the remaining lock time of the process. Replacing suppresses every
     * unsettled operation.
     */
    private fun observeOperations(event: ModelEvent) {
        when (event) {
            is ModelEvent.Admitted -> if (event.kind == OperationKind.Pin) pins[event.operation] = Pin()
            is ModelEvent.VerifierEntry -> pins[event.operation]?.entered = true
            is ModelEvent.CheckReturned -> pins[event.operation]?.returned = true
            is ModelEvent.Settled -> pins[event.operation]?.settled = true
            is ModelEvent.Step -> {
                lockHeld = event.remainingMs > 0L
                if (event.readiness == Readiness.Replacing) {
                    pins.values.filterNot { it.settled }.forEach { it.suppressed = true }
                }
            }
            else -> Unit
        }
    }

    /** A lockout input outside [READ_INPUTS] completes the read, and a later CannotComplete reopens nothing. */
    private fun lockoutInput(input: RecordInput) {
        if (input !in READ_INPUTS) readOpen = false
    }

    private fun submitted(event: ModelEvent.WriteSubmitted) {
        mutations[event.seq] = event.mutation
        when (event.kind) {
            MutationKind.Reservation -> event.operation?.let { pins[it]?.reserved = true }
            MutationKind.Replacement -> if (replacement != event.mutation) {
                replacement = event.mutation
                replacementCommitted = false
            }
            else -> Unit
        }
    }

    /** What the ledger shows of one PIN operation. */
    private class Pin {
        var reserved = false
        var entered = false
        var returned = false
        var settled = false
        var suppressed = false
    }
}
