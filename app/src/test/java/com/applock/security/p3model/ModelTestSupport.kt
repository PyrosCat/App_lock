package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

internal val C0 = LockoutRecord(0)
internal val C4 = LockoutRecord(4)
internal val C11 = LockoutRecord(11)
internal val KNOWN = ModelWorld.KNOWN_BOOT

/** The boot ID of an earlier kernel boot, which a stored deadline carries in the D5 cases. */
internal val EARLIER_BOOT = BootId.Known("boot-x")

/** Count 5 with the 30 s lock of [EARLIER_BOOT], which ends at the elapsed time [elapsedUntil] of that boot. */
internal fun earlierBootLock(elapsedUntil: Long) =
    LockoutRecord(Policy.THRESHOLD, Deadline(ModelClock.W0, elapsedUntil, EARLIER_BOOT))

internal fun c2World(
    stored: LockoutRecord? = C0,
    clock: ModelClock = ModelClock(),
    boot: BootId.Known = KNOWN,
): ModelWorld = ModelWorld(stored, clock, boot) { C2Design() }

/** Admits a PIN operation, and fails the case when section 2.3 denies it. */
internal fun ModelProcess.admitPin(): Int = checkNotNull(submitPin()) { "PIN admission denied in ${readiness()}" }

/** The number of verifier entries, as D3 counts them. */
internal fun ModelWorld.entries(): Int = ledger.verifierEntries().size

/** The session, reset, result, and security events of [operation]. */
internal fun ModelWorld.effectsOf(operation: Int): List<ModelEvent> =
    ledger.entries.map { it.event }.filter { it.resultOperation() == operation }

/** Asserts that the run holds neither a wrong-PIN event nor a LOCKOUT_TRIGGERED event. */
internal fun ModelWorld.assertNoSecurityEvents(message: String) {
    val events = ledger.events<ModelEvent.WrongPinEvent>() + ledger.events<ModelEvent.LockoutTriggered>()
    assertEquals("$message: no wrong-PIN event and no LOCKOUT_TRIGGERED", emptyList<ModelEvent>(), events)
}

/** The ledger index of the first event that matches [predicate], or -1. */
internal fun ModelWorld.indexOf(predicate: (ModelEvent) -> Boolean): Int =
    ledger.entries.indexOfFirst { predicate(it.event) }

internal fun assertD3(expected: D3Verdict, residuals: Set<Residual>, comparison: D3Comparison) {
    assertEquals("the restarts have exactly the expected residuals in $comparison", residuals, comparison.residuals)
    assertEquals("the D3 verdict is $expected in $comparison", expected, comparison.verdict)
}

/**
 * A run with restarts and its matched run, driven through one schedule of steps. The D3 comparison accepts only runs
 * of one schedule. A step runs in both worlds, or only in one of them, and then both worlds start the next logical
 * cut. The order of the steps is the logical order of the schedule, so each step holds what happens at one
 * corresponding point of both runs. Every change of both worlds comes from a step: an event or a clock change outside
 * the steps fails the next step or the comparison. A case reads state outside the steps. Only the schedule marks the
 * cuts of its worlds. The stored record, the next read result, the provider results, and the credential generation
 * follow from the ledger, so only model events change them.
 *
 * Both worlds start in the same state: the same clock times, stored record, next read result, provider results, kernel
 * boot, and credential generation. Both clocks show the same times after every step and at each external input.
 *
 * External inputs are admission requests, cancellations, credential replacements, and the inputs that storage or the
 * platform supplies. A step gives the same ones to both runs, and each run answers on its own. The caller enters one
 * PIN for a request, so a check of that PIN returns the same result in both runs. A request matches by
 * its kind, caller, and purpose. A cancellation matches by the request of the operation that it cancels, because the
 * runs number their operations separately. A step of one run holds only what belongs to that run: a restart, or a
 * record read, write, check, or boot-ID read of its own process. A record read takes only a result that a step
 * supplied to both runs.
 *
 * Each death and each later process start of the run with restarts is a step of that run only, so the cut of a
 * restart orders it against each event of the matched run. Both runs have the same storage faults: corresponding
 * write calls commit alike and return the same result, in any steps and at any times ([writeMatches]). Write calls
 * correspond by their cause, the order of their mutation, and their attempt ([WritePlace]).
 */
internal class MatchedRuns(val matched: ModelWorld = c2World(), val restarted: ModelWorld = c2World()) {
    /** The ledger sizes and cuts, and the state outside the ledgers, of both worlds after the last step. */
    private var stepped = snapshot()

    /** The rights to start the next cut of each world, which only this schedule holds. */
    private val cutMarkers: List<() -> Unit>

    /** The result of each PIN check that a run returned, by the place of its request. */
    private val checkResults = HashMap<RequestPlace, Boolean>()

    init {
        require(matched !== restarted) { "a schedule drives two worlds" }
        val sameStart = outside(matched) == outside(restarted)
        require(sameStart) {
            "both worlds start with the same clock times, record, read and provider results, boot, and credentials"
        }
        val unused = stepped.ledgers == (0 to 0) && stepped.cuts == (0 to 0)
        require(unused) { "a schedule starts with two worlds without events or cuts" }
        cutMarkers = listOf(matched.claimCuts(), restarted.claimCuts())
    }

    /** A step with equivalent inputs in both runs. Returns the results of [action] in the matched run and the other. */
    fun <T> inBoth(action: (ModelWorld) -> T): Pair<T, T> =
        step(only = null) { action(matched) to action(restarted) }

    /** A step of the matched run only. */
    fun <T> inMatched(action: (ModelWorld) -> T): T = inOnly(matched, action)

    /** A step of the run with restarts only, such as a restart. */
    fun <T> inRestarted(action: (ModelWorld) -> T): T = inOnly(restarted, action)

    /** A step of [world] only, which is one of the two worlds. The other world does not change in it. */
    fun <T> inOnly(world: ModelWorld, action: (ModelWorld) -> T): T {
        require(world === matched || world === restarted) { "a step runs in a world of the schedule" }
        return step(only = world) { action(world) }
    }

    /** A caller submits a PIN to both runs. Returns the operation IDs that the matched run and the other admit. */
    fun submitPin(caller: Caller = Caller.SelfGate, purpose: Purpose = Purpose.SELF): Pair<Int?, Int?> =
        inBoth { it.live.submitPin(caller, purpose) }

    /** A caller asks both runs for a fingerprint prompt. Returns the IDs of the prompts that the runs admit. */
    fun requestFingerprint(caller: Caller = Caller.SelfGate, purpose: Purpose = Purpose.SELF): Pair<Int?, Int?> =
        inBoth { it.live.requestFingerprint(caller, purpose) }

    fun compare(): D3Comparison = D3Comparison.of(this)

    /** The request place of each operation that [world], one of the two worlds, admitted. */
    internal fun requestPlacesOf(world: ModelWorld): Map<Int, RequestPlace> = requestPlaces(world)

    /** The ledger index of each request event of [world], one of the two worlds: an admission or a denial. */
    internal fun requestIndicesOf(world: ModelWorld): Map<RequestPlace, Int> =
        requests(world).associate { it.place to it.index }

    /**
     * The input phase of each ledger entry of [world], one of the two worlds: the number of external inputs of its step
     * that come before the entry in the ledger. A step gives both runs the same external inputs in the same order and
     * at the same clock times, so each input of a step is one moment of both runs.
     */
    internal fun inputPhasesOf(world: ModelWorld): List<Int> {
        val places = requestPlaces(world)
        val inputsByCut = HashMap<Int, Int>()
        return world.ledger.entries.map { entry ->
            val phase = inputsByCut.getOrDefault(entry.cut, 0)
            if (externalInput(entry.event, places) != null) inputsByCut[entry.cut] = phase + 1
            phase
        }
    }

    /**
     * How each write call of [world], one of the two worlds, pairs with the corresponding call of the other run, by
     * sequence number ([WriteMatch]).
     */
    internal fun writeMatches(world: ModelWorld): Map<Int, WriteMatch> {
        val others = writeCalls(if (world === matched) restarted else matched).values.placed()
        return writeCalls(world).mapValues { (_, call) -> call.match(call.place?.let { others[it] }) }
    }

    /** Fails when a world changed outside the steps of this schedule. */
    internal fun checkStepped() = check(snapshot() == stepped) { "every change of a compared world comes from a step" }

    /** A step of both worlds, or of the world [only]. */
    private fun <T> step(only: ModelWorld?, action: () -> T): T {
        checkStepped()
        val before = stepped
        val other = only?.let { if (it === matched) restarted else matched }
        val otherBefore = other?.let { worldState(it) }
        val result = action()
        val matchedInputs = externalInputsSince(matched, before.ledgers.first)
        val restartedInputs = externalInputsSince(restarted, before.ledgers.second)
        if (other == null) {
            check(matchedInputs.map { it.input } == restartedInputs.map { it.input }) {
                "a step gives the same external inputs to both runs"
            }
            check(matchedInputs == restartedInputs) { "both runs get each external input at the same clock times" }
            val restart = restarted.ledger.entries.drop(before.ledgers.second).any {
                it.event is ModelEvent.ProcessDied || (it.event is ModelEvent.ProcessStarted && it.generation > 1)
            }
            check(!restart) { "each restart and each later process start are steps of the run with restarts only" }
        } else {
            check(matchedInputs.isEmpty() && restartedInputs.isEmpty()) { "an external input goes to both runs" }
            check(worldState(other) == otherBefore) { "a step of one run leaves the other run unchanged" }
        }
        val clocksMatch = matched.clock.elapsedMs == restarted.clock.elapsedMs &&
            matched.clock.wallMs == restarted.clock.wallMs
        check(clocksMatch) { "both clocks show the same times after each step" }
        recordCheckResults(matched, before.ledgers.first)
        recordCheckResults(restarted, before.ledgers.second)
        checkWriteOutcomes()
        cutMarkers.forEach { it() }
        stepped = snapshot()
        return result
    }

    /** A check of one run only, such as one that only the restarted process admitted, compares with nothing. */
    private fun recordCheckResults(world: ModelWorld, from: Int) {
        val places = requestPlaces(world)
        world.ledger.entries.drop(from).map { it.event }.filterIsInstance<ModelEvent.CheckReturned>().forEach {
            val place = checkNotNull(places[it.operation]) { "a check returns for an admitted operation" }
            val earlier = checkResults.putIfAbsent(place, it.correct)
            check(earlier == null || earlier == it.correct) { "both runs check one entered PIN with one result" }
        }
    }

    private fun snapshot() = Snapshot(
        ledgers = matched.ledger.entries.size to restarted.ledger.entries.size,
        cuts = matched.cut to restarted.cut,
        outside = outside(matched) to outside(restarted),
    )

    private fun outside(world: ModelWorld) = Outside(
        elapsedMs = world.clock.elapsedMs,
        wallMs = world.clock.wallMs,
        record = world.storedRecord,
        nextRead = world.nextRead,
        providerResults = world.providerResults,
        bootId = world.bootId,
        credentialGeneration = world.credentialGeneration,
    )

    /** The ledger size, the cut, and the state outside the ledger of [world]. */
    private fun worldState(world: ModelWorld) = Triple(world.ledger.entries.size, world.cut, outside(world))

    /** The external inputs of [world] from its ledger entry [from] on, in order, each with its clock times. */
    private fun externalInputsSince(world: ModelWorld, from: Int): List<TimedInput> {
        val places = requestPlaces(world)
        return world.ledger.entries.drop(from).mapNotNull { entry ->
            externalInput(entry.event, places)?.let { TimedInput(it, entry.elapsedMs, entry.wallMs) }
        }
    }

    /** The external input that [event] records, with the request places [places] of its run, or null for none. */
    private fun externalInput(event: ModelEvent, places: Map<Int, RequestPlace>): ExternalInput? = when (event) {
        is ModelEvent.Admitted -> ExternalInput(event.kind.name, event.caller, event.purpose)
        is ModelEvent.Denied -> ExternalInput(event.kind.name, event.caller, event.purpose)
        is ModelEvent.CancelRequested -> ExternalInput(CANCEL, cancelled = places[event.operation])
        is ModelEvent.CredentialsReplaced -> ExternalInput(CREDENTIALS_REPLACED)
        is ModelEvent.InputSupplied -> ExternalInput(SUPPLIED, supplied = event.input)
        else -> null
    }

    /** The place of the request of each operation that [world] admitted ([requests]). */
    private fun requestPlaces(world: ModelWorld): Map<Int, RequestPlace> =
        requests(world).mapNotNull { request -> request.operation?.let { it to request.place } }.toMap()

    /**
     * The request events of [world] in ledger order. The place of a request is the kind of its operation, the cut of
     * its step, and its position among the requests of that cut. Both runs get the same requests in the same order, so
     * an operation and the corresponding operation of the other run have the same place.
     */
    private fun requests(world: ModelWorld): List<Request> {
        require(world === matched || world === restarted) { "a request place belongs to a world of the schedule" }
        val requestsByCut = HashMap<Int, Int>()
        return world.ledger.entries.withIndex().mapNotNull { (index, entry) ->
            val (kind, operation) = when (val event = entry.event) {
                is ModelEvent.Admitted -> event.kind to event.operation
                is ModelEvent.Denied -> event.kind to null
                else -> return@mapNotNull null
            }
            val position = requestsByCut.getOrDefault(entry.cut, 0)
            requestsByCut[entry.cut] = position + 1
            Request(index, RequestPlace(kind, entry.cut, position), operation)
        }
    }

    /** Fails when corresponding write calls of both runs have ended differently. */
    private fun checkWriteOutcomes() {
        val restartedCalls = writeCalls(restarted).values.placed()
        writeCalls(matched).values.forEach { call ->
            val other = call.place?.let { restartedCalls[it] }?.outcome
            val ended = call.outcome != null && other != null
            check(!ended || call.outcome == other) {
                "corresponding writes of both runs commit alike and return the same result"
            }
        }
    }

    /**
     * The write calls of [world] ([recordedCalls]) with their places. A call of a PIN operation takes the request of
     * that operation, which has one mutation of each kind. A call of no operation takes the order of its mutation among
     * the mutations of the same kind and cause whose first call returned, so a mutation whose first call never
     * returned moves no later one.
     */
    private fun writeCalls(world: ModelWorld): Map<Int, WriteRecord> {
        val calls = recordedCalls(world)
        val orders = HashMap<Pair<MutationKind, WriteCause>, Int>()
        val mutationOrders = HashMap<Int, Int>()
        calls.values.filter { it.cause !is WriteCause.Request && it.attempt == 0 && it.outcome != null }.forEach {
            val key = it.kind to it.cause
            val order = orders.getOrDefault(key, 0)
            orders[key] = order + 1
            mutationOrders[it.mutation] = order
        }
        calls.values.forEach { call ->
            val order = if (call.cause is WriteCause.Request) 0 else mutationOrders[call.mutation]
            call.place = order?.let { WritePlace(call.kind, call.cause, it, call.attempt) }
        }
        return calls
    }

    /** The write calls of [world] by sequence number, with their causes ([WriteCauses]), and how each ended so far. */
    private fun recordedCalls(world: ModelWorld): Map<Int, WriteRecord> {
        val causes = WriteCauses(world.ledger.initialRecord, requestPlaces(world))
        val calls = LinkedHashMap<Int, WriteRecord>()
        val attempts = HashMap<Int, Int>()
        world.ledger.entries.forEach { entry ->
            when (val event = entry.event) {
                is ModelEvent.WriteSubmitted -> {
                    val attempt = attempts.getOrDefault(event.mutation, 0)
                    attempts[event.mutation] = attempt + 1
                    val cause = causes.of(event)
                    calls[event.seq] = WriteRecord(event.kind, cause, event.mutation, attempt, entry.generation)
                }
                is ModelEvent.WriteCommitted -> calls.getValue(event.seq).committed = true
                is ModelEvent.WriteReturned -> calls.getValue(event.seq).returned(event.result)
                is ModelEvent.WriteDropped -> calls.getValue(event.seq).dropped = true
                is ModelEvent.ProcessDied -> calls.values.filter { it.generation == entry.generation }
                    .forEach { it.died() }
                else -> Unit
            }
            causes.observe(entry)
        }
        return calls
    }

    private fun Collection<WriteRecord>.placed(): Map<WritePlace, WriteRecord> =
        mapNotNull { call -> call.place?.let { it to call } }.toMap()

    /** The ledger sizes and cuts of both worlds and their state outside the ledgers. */
    private data class Snapshot(
        val ledgers: Pair<Int, Int>,
        val cuts: Pair<Int, Int>,
        val outside: Pair<Outside, Outside>,
    )

    /** What a world holds outside its ledger. */
    private data class Outside(
        val elapsedMs: Long,
        val wallMs: Long,
        val record: LockoutRecord?,
        val nextRead: RecordInput?,
        val providerResults: SuppliedInput.ProviderResults,
        val bootId: BootId,
        val credentialGeneration: Int,
    )

    /**
     * One external input: its kind, the caller and purpose of a request, the request place of the operation that a
     * cancellation cancels, or a supplied input. A cancellation of an ID that the run did not issue has no place.
     */
    private data class ExternalInput(
        val kind: String,
        val caller: Caller? = null,
        val purpose: Purpose? = null,
        val cancelled: RequestPlace? = null,
        val supplied: SuppliedInput? = null,
    )

    /** An external input of a run, and the elapsed and wall times at which the run got it. */
    private data class TimedInput(val input: ExternalInput, val elapsedMs: Long, val wallMs: Long)

    /** Where the request of an operation came in the schedule ([requests]). */
    internal data class RequestPlace(val kind: OperationKind, val cut: Int, val position: Int)

    /** A request event: its ledger index, its place, and the operation that it admitted, or null for a denial. */
    private data class Request(val index: Int, val place: RequestPlace, val operation: Int?)

    /**
     * Where a write call came in its run, so that both runs share it: its mutation kind, its cause, the order of its
     * mutation ([writeCalls]), and its attempt within that mutation.
     */
    private data class WritePlace(val kind: MutationKind, val cause: WriteCause, val order: Int, val attempt: Int)

    /** What a write mutation is for, by names that both runs share ([WriteCauses]). */
    private sealed interface WriteCause {
        /** A write of the PIN operation of [request]: its reservation or its reset. */
        data class Request(val request: RequestPlace) : WriteCause

        /** An expiry write that ends the lock whose deadline came from [lock]. */
        data class Expiry(val lock: LockOrigin) : WriteCause

        /** A D1 replacement of the record that [invalid] made invalid. */
        data class Replacement(val invalid: InvalidRecord) : WriteCause
    }

    /** Where the deadline of a record came from. */
    private sealed interface LockOrigin {
        /** The initial record, which both worlds start with. */
        data object Initial : LockOrigin

        /** The reservation of the PIN operation of [request]. */
        data class Reservation(val request: RequestPlace) : LockOrigin

        /** The D1 replacement of the record that [invalid] made invalid. */
        data class Replacement(val invalid: InvalidRecord) : LockOrigin
    }

    /** What made the record invalid, so that the process began a D1 replacement. */
    private sealed interface InvalidRecord {
        /** Storage held no record: the initial record is absent, and no write has committed. */
        data object NoRecord : InvalidRecord

        /**
         * A supplied record input, or a supplied next read that a record read took: input number [position] among the
         * supplied inputs of cut [cut].
         */
        data class Supplied(val cut: Int, val position: Int) : InvalidRecord

        /** The boot-ID check of D5 point 8 found the record in memory invalid. Its deadline came from [lock]. */
        data class BootCheck(val lock: LockOrigin?) : InvalidRecord
    }

    /**
     * The cause of each write mutation of one world, from the events of its ledger in order: [of] gives the cause of a
     * submitted write before [observe] takes its entry. Both runs name a lock and an invalid record alike: by the
     * request of a reservation, by a supplied input, or by the initial record. A process that starts holds no lock and
     * no invalid record until its record read.
     */
    private class WriteCauses(initialRecord: LockoutRecord?, private val places: Map<Int, RequestPlace>) {
        private val causes = HashMap<Int, WriteCause>()

        /**
         * Where the deadline of the payload of each mutation came from, or null for a payload without one: the request
         * of a reservation, or the record that a replacement replaces.
         */
        private val payloadLocks = HashMap<Int, LockOrigin?>()
        private val mutations = HashMap<Int, Int>()
        private var storedLock: LockOrigin? = LockOrigin.Initial.takeIf { initialRecord?.deadline != null }
        private var memoryLock: LockOrigin? = null
        private var invalid: InvalidRecord? = null
        private var nextRead: InvalidRecord.Supplied? = null
        private val suppliedByCut = HashMap<Int, Int>()
        private var previous: ModelEvent? = null

        /** The cause of the mutation of [event], which the next entry of the ledger submits. */
        fun of(event: ModelEvent.WriteSubmitted): WriteCause = causes.getOrPut(event.mutation) {
            val cause = event.operation?.let { WriteCause.Request(places.getValue(it)) } ?: when (event.kind) {
                MutationKind.Expiry -> WriteCause.Expiry(checkNotNull(memoryLock) { "an expiry write ends a lock" })
                MutationKind.Replacement -> WriteCause.Replacement(invalid ?: InvalidRecord.BootCheck(memoryLock))
                else -> error("a ${event.kind} write names its PIN operation")
            }
            payloadLocks[event.mutation] = event.payload.deadline?.let {
                when (cause) {
                    is WriteCause.Request -> LockOrigin.Reservation(cause.request)
                    is WriteCause.Replacement -> LockOrigin.Replacement(cause.invalid)
                    is WriteCause.Expiry -> null // an expiry write clears the deadline
                }
            }
            cause
        }

        fun observe(entry: LedgerEntry) {
            when (val event = entry.event) {
                is ModelEvent.ProcessStarted -> {
                    memoryLock = null
                    invalid = null
                }
                is ModelEvent.InputSupplied -> supplied(entry.cut, event.input)
                is ModelEvent.RecordRead -> {
                    invalid = (nextRead ?: InvalidRecord.NoRecord).takeIf { event.input in INVALID_INPUTS }
                    nextRead = null
                }
                is ModelEvent.WriteSubmitted -> mutations[event.seq] = event.mutation
                is ModelEvent.WriteCommitted -> storedLock = payloadLocks[mutations.getValue(event.seq)]
                is ModelEvent.WriteReturned -> {
                    val replaced = event.result == true && causeOf(event.seq) is WriteCause.Replacement
                    if (replaced) invalid = null
                }
                is ModelEvent.MemoryInstalled -> installed(event)
                else -> Unit
            }
            previous = entry.event
        }

        private fun causeOf(seq: Int): WriteCause? = mutations[seq]?.let { causes[it] }

        /**
         * A supplied input takes its position among the supplied inputs of its cut. That position names the same input
         * in both runs, because a step gives both runs the same inputs.
         */
        private fun supplied(cut: Int, input: SuppliedInput) {
            val position = suppliedByCut.getOrDefault(cut, 0)
            suppliedByCut[cut] = position + 1
            val place = InvalidRecord.Supplied(cut, position)
            when (input) {
                is SuppliedInput.Record -> invalid = place.takeIf { input.input in INVALID_INPUTS }
                is SuppliedInput.NextRead -> nextRead = place
                else -> Unit
            }
        }

        /**
         * The lock of the record that memory installs, from the cause of the install: the stored lock at a record read,
         * the request of the PIN operation whose reservation memory installs, or the replacement whose write returned.
         * An expiry or a reset installs no deadline. Equal deadlines never name a lock, because two locks can end at
         * the same moment.
         */
        private fun installed(event: ModelEvent.MemoryInstalled) {
            val owner = event.owner
            val last = previous
            memoryLock = when {
                event.record.deadline == null -> null
                last is ModelEvent.RecordRead -> storedLock
                owner != null -> LockOrigin.Reservation(places.getValue(owner))
                last is ModelEvent.WriteReturned -> payloadLocks[mutations.getValue(last.seq)]
                else -> null
            }
        }
    }

    /** How a write call ended: whether it committed, and the result that it returned (null for a throw). */
    private data class WriteOutcome(val committed: Boolean, val result: Boolean?)

    /** One write call of a run, and how it ended so far. */
    private class WriteRecord(
        val kind: MutationKind,
        val cause: WriteCause,
        val mutation: Int,
        val attempt: Int,
        val generation: Int,
    ) {
        var place: WritePlace? = null
        var committed = false
        var outcome: WriteOutcome? = null
            private set
        var dropped = false
        var killed = false
            private set

        fun returned(result: Boolean?) {
            outcome = WriteOutcome(committed, result)
        }

        /** The process of the call died: a call that neither returned nor was dropped never returns. */
        fun died() {
            if (outcome == null && !dropped) killed = true
        }

        /** How this call pairs with [other], the corresponding call of the other run, which is null for none. */
        fun match(other: WriteRecord?): WriteMatch = when {
            killed -> WriteMatch.KilledBeforeReturn
            dropped -> WriteMatch.NotStarted
            outcome == null -> WriteMatch.Pending
            other == null -> WriteMatch.OneRunOnly
            other.killed -> WriteMatch.KilledBeforeReturn
            other.dropped -> WriteMatch.NotStarted
            other.outcome == null -> WriteMatch.Pending
            else -> WriteMatch.Matched
        }
    }

    private companion object {
        const val CANCEL = "Cancel"
        const val CREDENTIALS_REPLACED = "CredentialsReplaced"
        const val SUPPLIED = "Supplied"

        /** The lockout inputs that make the record invalid, so that the process begins a D1 replacement. */
        val INVALID_INPUTS = setOf(RecordInput.Absent, RecordInput.Invalid)
    }
}

/** How a write call of one run of a [MatchedRuns] schedule pairs with the corresponding call of the other run. */
internal enum class WriteMatch {
    /** Both calls returned, with the same commit and the same result. */
    Matched,

    /** The call or its counterpart has not returned yet, and the process of that call still runs. */
    Pending,

    /** The process of the call or of its counterpart died before that call returned. */
    KilledBeforeReturn,

    /** The writer dropped the call or its counterpart before that call started. */
    NotStarted,

    /** The other run made no corresponding call. */
    OneRunOnly,
}

/**
 * The caller submits a PIN to both runs, and only [admitting] admits it. Its reservation write returns true, so its
 * check starts and is held. Returns the operation ID.
 */
internal fun MatchedRuns.startCheckOnlyIn(admitting: ModelWorld): Int {
    val (matchedPin, restartedPin) = submitPin()
    val admitsMatched = admitting === matched
    assertNull("the other run denies the PIN", if (admitsMatched) restartedPin else matchedPin)
    val pin = checkNotNull(if (admitsMatched) matchedPin else restartedPin) { "the named run admits the PIN" }
    inOnly(admitting) { it.live.completeWrite(WriteEnd.ReturnTrue) }
    return pin
}

/** Admits a PIN operation whose reservation write returns true, so its check starts and is held. Returns its ID. */
internal fun ModelProcess.startCheck(): Int {
    val pin = admitPin()
    completeWrite(WriteEnd.ReturnTrue)
    return pin
}

/**
 * One instance of a caller of section 1.9, such as one screen. Every caller of a world asks the same admission owner,
 * the running process. Each instance sees only the results of the operations that it started, so two instances of
 * the same caller kind, such as a screen and its recreated copy, see different results.
 */
internal class ModelCaller(private val world: ModelWorld, private val caller: Caller) {
    private val own = mutableSetOf<Int>()

    fun submitPin(purpose: Purpose): Int? = world.live.submitPin(caller, purpose)?.also { own += it }

    fun requestFingerprint(purpose: Purpose): Int? = world.live.requestFingerprint(caller, purpose)?.also { own += it }

    /** The purposes of the sessions of the operations that this instance started. */
    fun sessions(): List<Purpose> =
        world.ledger.events<ModelEvent.Session>().filter { it.operation in own }.map { it.purpose }

    /** The counts of the wrong-PIN results of the operations that this instance started. */
    fun wrongPinCounts(): List<Int> =
        world.ledger.events<ModelEvent.WrongPinEvent>().filter { it.operation in own }.map { it.count }
}

/** The PIN of a cut run: wrong, correct, or never evaluated, because its check does not return. */
internal enum class PinVariant { Wrong, Correct, Unevaluated }

/**
 * One run of a shared cut (section 10.1 of the R-007 test plan): a caller, the purpose of its operation, and the PIN
 * variant. Where a cut ends before the check returns, the variant has nothing to act on, and the run expects the same
 * result for all three variants.
 */
internal data class CutRun(val caller: Caller, val purpose: Purpose, val pin: PinVariant) {
    override fun toString(): String = "$caller ${purpose.kind} $pin"
}

/** Each caller of section 1.9 with each purpose that it asks for, crossed with each PIN variant. */
internal val CUT_RUNS: List<CutRun> = listOf(
    Caller.SelfGate to Purpose.SELF,
    Caller.SelfGate to Purpose.PIN_CHANGE,
    Caller.LegacyLockScreen to Purpose.protectedApp("com.example.mail"),
    Caller.Overlay to Purpose.protectedApp("com.example.bank"),
).flatMap { (caller, purpose) -> PinVariant.entries.map { pin -> CutRun(caller, purpose, pin) } }

/** Admits the PIN operation of [run], and fails the case when section 2.3 denies it. */
internal fun ModelProcess.admit(run: CutRun): Int =
    checkNotNull(submitPin(run.caller, run.purpose)) { "$run: PIN admission denied in ${readiness()}" }

/** The check of operation [pin] returns as [run] states. The check of an unevaluated PIN does not return. */
internal fun ModelProcess.finishCheck(run: CutRun, pin: Int) {
    when (run.pin) {
        PinVariant.Wrong -> returnCheck(pin, correct = false)
        PinVariant.Correct -> returnCheck(pin, correct = true)
        PinVariant.Unevaluated -> Unit
    }
}

/** The effects that [run] expects for an active operation [pin] whose check ran on a reservation with [count]. */
internal fun expectedEffects(run: CutRun, pin: Int, count: Int): List<ModelEvent> = when (run.pin) {
    PinVariant.Wrong -> listOfNotNull(
        ModelEvent.Accepted(pin, correct = false),
        ModelEvent.WrongPinEvent(pin, count),
        ModelEvent.LockoutTriggered(pin).takeIf { count >= Policy.THRESHOLD },
    )
    PinVariant.Correct -> listOf(
        ModelEvent.Accepted(pin, correct = true),
        ModelEvent.Session(pin, run.caller, run.purpose),
        ModelEvent.ResetInMemory(pin),
    )
    PinVariant.Unevaluated -> emptyList()
}
