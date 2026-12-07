package com.applock.security.p3model

import com.applock.security.p3model.ModelEvent.Accepted
import com.applock.security.p3model.ModelEvent.ActionStarted
import com.applock.security.p3model.ModelEvent.Admitted
import com.applock.security.p3model.ModelEvent.BootIdRead
import com.applock.security.p3model.ModelEvent.CancelRequested
import com.applock.security.p3model.ModelEvent.Cancelled
import com.applock.security.p3model.ModelEvent.CheckReturned
import com.applock.security.p3model.ModelEvent.CredentialsReplaced
import com.applock.security.p3model.ModelEvent.Denied
import com.applock.security.p3model.ModelEvent.Discarded
import com.applock.security.p3model.ModelEvent.InputSupplied
import com.applock.security.p3model.ModelEvent.Invalidated
import com.applock.security.p3model.ModelEvent.LockoutTriggered
import com.applock.security.p3model.ModelEvent.MemoryInstalled
import com.applock.security.p3model.ModelEvent.ProvidersChecked
import com.applock.security.p3model.ModelEvent.RecordRead
import com.applock.security.p3model.ModelEvent.ResetInMemory
import com.applock.security.p3model.ModelEvent.ResidualRecorded
import com.applock.security.p3model.ModelEvent.ResultRejected
import com.applock.security.p3model.ModelEvent.Session
import com.applock.security.p3model.ModelEvent.Settled
import com.applock.security.p3model.ModelEvent.Step
import com.applock.security.p3model.ModelEvent.StorageUnavailable
import com.applock.security.p3model.ModelEvent.VerifierEntry
import com.applock.security.p3model.ModelEvent.WriteCommitted
import com.applock.security.p3model.ModelEvent.WriteDropped
import com.applock.security.p3model.ModelEvent.WriteReturned
import com.applock.security.p3model.ModelEvent.WriteSubmitted
import com.applock.security.p3model.ModelEvent.WrongPinEvent
import java.util.Collections

/**
 * A PIN operation as a design or a case reads it (section 2.2): a copy of its state at the moment of the read. It keeps
 * the caller, the purpose, and the credential generation of its admission. An operation is active while it is neither
 * cancelled nor invalidated, and ended once the caller got its final result or the result was discarded.
 */
data class PinOperation(
    val id: Int,
    val caller: Caller,
    val purpose: Purpose,
    val credentialGeneration: Int,
    val active: Boolean,
    val ended: Boolean,
    /** The record became invalid during the operation, so section 2.5 suppresses its later steps. */
    val replaced: Boolean,
    val reservation: LockoutRecord?,
    val firstWriteSeq: Int,
    val checkStarted: Boolean,
    val checkReturned: Boolean,
    val confirmed: Boolean,
    val settled: Boolean,
) {
    companion object {
        const val NO_WRITE = -1
    }
}

/** What a process keeps of one PIN operation or fingerprint prompt. Only the process changes it. */
private open class OperationState(
    val id: Int,
    val caller: Caller,
    val purpose: Purpose,
    val credentialGeneration: Int,
) {
    var active = true
    var ended = false
}

/** What a process keeps of one PIN operation. The admission design reads its stage from a copy ([read]). */
private class PinState(id: Int, caller: Caller, purpose: Purpose, credentialGeneration: Int) :
    OperationState(id, caller, purpose, credentialGeneration) {
    var replaced = false
    var reservation: LockoutRecord? = null
    var firstWriteSeq = PinOperation.NO_WRITE
    var checkStarted = false
    var checkReturned = false
    var confirmed = false
    var settled = false

    fun read() = PinOperation(
        id, caller, purpose, credentialGeneration, active, ended, replaced, reservation, firstWriteSeq,
        checkStarted, checkReturned, confirmed, settled,
    )
}

/** The rules of one admission design: sections 3 and 4 of the step 2 designs. */
interface AdmissionDesign {
    /** Row 1: builds and submits the reservation of an admitted PIN operation. */
    fun admit(context: DesignContext, operation: PinOperation)

    /** A write of [operation] returned. Not called once the record became invalid during it (section 2.5). */
    fun onWriteReturned(context: DesignContext, operation: PinOperation, call: WriteCall, result: Boolean?)

    /** The check of [operation] returned. Not called once the record became invalid during the operation. */
    fun onCheckReturned(context: DesignContext, operation: PinOperation, correct: Boolean)

    /** Whether the acknowledgement of [call] confirms the accounting of [operation] (section 2.3). */
    fun confirms(context: DesignContext, operation: PinOperation, call: WriteCall): Boolean

    /** Whether the lock in memory is the lock that the reservation of [operation] caused (D2 refinement 2). */
    fun ownsLock(context: DesignContext, operation: PinOperation): Boolean
}

/**
 * The lockout inputs that leave the record read open: Pending at startup, and CannotComplete in the READ chain of B1
 * (section 1.6). Any other input completes the read for the rest of the process.
 */
internal val READ_INPUTS: Set<RecordInput> = setOf(RecordInput.Pending, RecordInput.CannotComplete)

/** The proof of origin that only this file holds, so only [ModelProcess] can create a [DesignContext]. */
private val CONTEXT_ORIGIN = Any()

/**
 * What an admission design may read and do in its process (sections 2 and 3). The process passes a new context to each
 * hook call for one operation. The context refuses every read and command once that call returns or the process dies,
 * and each command acts only on the operation of that call. The context of a predicate ([AdmissionDesign.confirms],
 * [AdmissionDesign.ownsLock]) refuses every command. A context gives no access to the process, the world, or the
 * ledger. Code outside this file cannot create a context, because the constructor needs [CONTEXT_ORIGIN].
 */
abstract class DesignContext(origin: Any) {
    init {
        require(origin === CONTEXT_ORIGIN) { "only a model process creates a design context" }
    }

    /** The record in memory, or null before the first install of the process. */
    abstract val memory: LockoutRecord?

    /** The boot ID of the process, or null while the first boot-ID read is pending. */
    abstract val bootId: BootId?
    abstract val wallMs: Long
    abstract val elapsedMs: Long

    /** Whether the record in memory is the reservation of [operation]. */
    abstract fun ownsMemory(operation: PinOperation): Boolean

    /**
     * Keeps [reservation] as the debit of [operation] and submits it as the first write of the operation. An operation
     * has one reservation.
     */
    abstract fun reserve(operation: PinOperation, reservation: LockoutRecord)

    /**
     * [record], the reservation of [operation], becomes the record in memory. Only the hook at the first return of the
     * reservation write installs it, and only once (rows 2 to 4).
     */
    abstract fun install(record: LockoutRecord, operation: PinOperation)

    /**
     * Arms the WRITE chain to retry [mutation], a mutation of the operation of this hook, after its latest write
     * returned false or threw. A newer mutation cancels the chain of an older one, so a call for an older mutation of
     * the operation changes nothing.
     */
    abstract fun armRetry(mutation: Mutation)

    /** The check of [operation] starts, which is a verifier entry. */
    abstract fun claimCheck(operation: PinOperation)

    abstract fun acceptWrong(operation: PinOperation, count: Int, triggered: Boolean)

    abstract fun acceptCorrect(operation: PinOperation)

    /** The result of the check of an inactive operation is discarded. */
    abstract fun discard(operation: PinOperation)

    abstract fun reportStorageUnavailable(operation: PinOperation)

    /** An inactive operation ends without a result for its caller. */
    abstract fun endWithoutResult(operation: PinOperation)
}

/** Operation IDs, mutation IDs, and write sequence numbers, unique across the process generations of one world. */
class IdSource {
    private var operations = 0
    private var mutations = 0
    private var writes = 0

    fun nextOperation(): Int = ++operations

    fun nextMutation(): Int = ++mutations

    fun nextWrite(): Int = ++writes
}

/**
 * One process of the protocol model: C1 readiness (section 1), the shared D2 protocol (section 2), and the hooks of
 * one admission design. The model is single-threaded. Each public action is one step under the common lock, and the
 * test decides when each storage call, check, and boot-ID read returns. At the end of each step, the process
 * re-evaluates readiness, observes expiry, starts a D1 replacement, invalidates operations, and settles operations. The
 * ledger shows each step from its [ActionStarted] to its [Step], and the world then runs the invariant checker. Steps
 * never overlap: a design hook cannot start one.
 */
class ModelProcess internal constructor(
    val generation: Int,
    private val world: ModelWorld,
    private val design: AdmissionDesign,
    /** The earlier process died with neither a known boot ID nor earlier-boot proof (R-007/10). */
    private val inheritsUnknownBoot: Boolean,
    private val idSource: IdSource,
    /** Appends an event of this process to the ledger of its world. Only the world creates it. */
    private val append: (ModelEvent) -> Unit,
) {
    /** The ID source of the world. Only the running process takes IDs from it. */
    private val ids: IdSource
        get() = idSource.also { checkRunning() }

    /** Pending until a provider check ([checkProviders]) or a supplied input completes it. */
    var compatibility = Compatibility.Pending
        private set

    /** Pending until a provider check ([checkProviders]) or a supplied input completes it. */
    var credentials = Credentials.Pending
        private set

    /** Whether [compatibility] and [credentials] are the results of a provider check, not a supplied classification. */
    private var inputsChecked = false
    var recordInput = RecordInput.Pending
        private set(value) {
            field = value
            if (value !in READ_INPUTS) recordCompleted = true
        }

    /** A lockout input outside [READ_INPUTS] arrived in this process, so no record read runs again (section 1.6). */
    private var recordCompleted = false
    var bootId: BootId? = null
        private set

    /** The record in memory. An observed expiry clears its deadline (section 1.8). */
    val memory: LockoutRecord?
        get() = installed?.let { if (expiryObserved) it.copy(deadline = null) else it }

    /**
     * The record that the last read or write installed. After its expiry is observed, it keeps its deadline until
     * storage acknowledges the record without it. A later known boot ID can still make that record invalid
     * (D5 point 8).
     */
    private var installed: LockoutRecord? = null

    internal val clock: ModelClock get() = world.clock
    private var revision = 0
    private var memoryOwner: Int? = null
    private var foundInvalid = false

    /** The process holds earlier-boot proof for the installed record (D5 point 4). */
    private var proofHeld = false

    /** The process observed the expiry of the installed record (section 1.8). */
    private var expiryObserved = false

    /** R-007/10 was decided for this process ([decideEarlierAdmission]). */
    private var earlierAdmissionDecided = false

    /** The process showed a step with a lock end: the first trusted step, up to which D3 measures a restart. */
    private var trustedStepShown = false

    private var replacement: Mutation? = null
    private var latestMutation = 0
    private var retryTarget: Mutation? = null
    private val writer = ArrayDeque<WriteCall>()
    private val pins = LinkedHashMap<Int, PinState>()
    private val fingerprints = LinkedHashMap<Int, OperationState>()
    private val sessions = HashMap<Int, OperationState>()

    /** The mutations that this process created, by ID. A design can arm a retry only for one of them. */
    private val mutations = HashMap<Int, Mutation>()

    /**
     * The latest write of the latest mutation returned false or threw, and no write of that mutation was submitted
     * since. Only then can the latest mutation become the target of a WRITE chain (section 2.5).
     */
    private var latestFailed = false

    /** An action of this process runs ([act]). Neither the process nor the world starts another one meanwhile. */
    internal var inAction = false
        private set

    /** The running action has logged nothing yet, so its first event comes after [ActionStarted]. */
    private var startPending = false

    /**
     * Runs one action: [ActionStarted] before its first event, [body], and the end of the step, whose [Step] closes the
     * action. A design hook cannot start an action, so actions never overlap. A precondition of [body] that fails
     * before the first event leaves no trace: the ledger and the state of the process stay unchanged. The world checks
     * the ledger once the action has closed.
     */
    private fun <T> act(body: () -> T): T {
        check(!inAction) { "a process action is running, so a design hook cannot start another one" }
        inAction = true
        startPending = true
        val result = try {
            body().also { finishStep() }
        } finally {
            inAction = false
            startPending = false
        }
        world.afterStep()
        return result
    }

    // ---- C1 inputs (sections 1.3 and 1.6) ----

    /**
     * The compatibility check and the credential classification complete with the results that the providers hold
     * ([ModelWorld.providerResults]). A process runs them when it starts, and again only when a case calls this.
     */
    fun checkProviders() = act {
        val results = world.providerResults
        log(ProvidersChecked(results.compatibility, results.credentials))
        compatibility = results.compatibility
        credentials = results.credentials
        inputsChecked = true
    }

    /** The startup read, or a B1 retry, completes with the supplied read result, or else with the stored record. */
    fun readRecord() = act {
        checkReadRuns()
        val stored = world.storedRecord
        val input = world.nextRead ?: if (stored == null) RecordInput.Absent else RecordInput.Valid
        val record = stored.takeIf { input == RecordInput.Valid }
        log(RecordRead(input, record))
        recordInput = input
        if (record != null) {
            install(record, owner = null)
            validateAgainstBoot()
            (bootId as? BootId.Known)?.let { decideEarlierAdmission(it, endBefore = null) }
        }
    }

    /** A record read that cannot complete. A later [readRecord] is the B1 retry. */
    fun failRecordRead() = act {
        checkReadRuns()
        log(InputSupplied(SuppliedInput.Record(RecordInput.CannotComplete)))
        recordInput = RecordInput.CannotComplete
    }

    /**
     * Refuses a read once a lockout input outside [READ_INPUTS] arrived, even after a supplied CannotComplete. Such a
     * read could install the stored record over a debit in memory.
     */
    private fun checkReadRuns() = check(!recordCompleted) {
        "a record read runs only at startup or in the READ chain of B1, before a lockout input completes"
    }

    /** A supplied lockout-record result while the process runs, as case DA14c uses it. */
    fun supplyRecordInput(input: RecordInput) = act {
        log(InputSupplied(SuppliedInput.Record(input)))
        recordInput = input
    }

    /** A supplied classification. It tests only how C1 handles the inputs, and it is not a result of the providers. */
    fun supplyInputs(compatibility: Compatibility, credentials: Credentials) = act {
        log(InputSupplied(SuppliedInput.Inputs(compatibility, credentials)))
        this.compatibility = compatibility
        this.credentials = credentials
        inputsChecked = false
    }

    /** A boot-ID read returns: the first read or a retry (D5 points 4 and 8). */
    fun bootResult(result: BootId) = act {
        check(bootId !is BootId.Known) { "a known boot ID stays fixed for the rest of the process" }
        require(result !is BootId.Known || result == world.bootId) { "a known boot ID is that of the current boot" }
        log(BootIdRead(result))
        val endBefore = if (bootId == null) null else recordLockEnd()
        bootId = result
        validateAgainstBoot()
        // A known result is the first one, after a pending read or after UNKNOWN, because a known ID never changes.
        if (result is BootId.Known) decideEarlierAdmission(result, endBefore)
    }

    /**
     * Decides R-007/10 once, at the first moment that the process holds both a known boot ID and an installed record:
     * at the known boot-ID result, or at the record read that follows it.
     */
    private fun decideEarlierAdmission(known: BootId.Known, endBefore: Long?) {
        if (!inheritsUnknownBoot || earlierAdmissionDecided || installed == null) return
        earlierAdmissionDecided = true
        recordEarlierAdmission(known, endBefore)
    }

    /**
     * R-007/10: the first known boot ID after a restart, where the dead process had neither a known ID nor proof. When
     * the ID differs from the stored B and removes conservative delay, it permits that delay and one verifier entry.
     * - At the first boot-ID result of this process, or at the record read after it, the delay removed is measured
     *   against rule d for the stored record, the rule of the dead process. Its retained proof died with it, so only
     *   u < S gives proof.
     * - At a retry after UNKNOWN, it is measured against the lock end that the record gave this process before the
     *   retry, which already includes any earlier-boot proof or observed expiry. When the process already showed a
     *   step with a lock end, the event marks that lock time as removed inside the generation. Before such a step,
     *   the restart shows the removal, because D3 measures a restart up to the first one.
     *
     * Both lock ends come from the installed record ([recordLockEnd]), even while an input denies. A decision taken
     * while Unavailable thus permits the delay that the process removes once the input completes. A known ID that
     * removes nothing records no residual.
     */
    private fun recordEarlierAdmission(known: BootId.Known, endBefore: Long?) {
        val record = installed ?: return
        val deadline = record.deadline?.takeIf { it.bootId != known } ?: return
        val now = clock.elapsedMs
        val endAfter = recordLockEnd() ?: return
        val ruleD = Policy.remaining(record.count, deadline, BootId.Unknown, now, proof = false)
        val baseline = endBefore ?: (now + ruleD)
        val excess = maxOf(0L, baseline - endAfter)
        if (excess > 0L) {
            val restart = world.restarts
            val occurrence = ResidualOccurrence(Residual.EarlierAdmission, restart, entries = 1, delayMs = excess)
            log(ResidualRecorded(occurrence, insideGeneration = endBefore != null && trustedStepShown))
        }
    }

    /** Time passes. A scheduled expiry check runs if a lock has ended. */
    fun tick() = act {}

    // ---- callers (sections 2.2 to 2.4) ----

    /**
     * [caller] submits a PIN for [purpose]. Returns the operation ID, or null when section 2.3 denies the admission.
     * The admission submits the reservation of the operation (row 1), which may queue behind another write.
     */
    fun submitPin(caller: Caller = Caller.SelfGate, purpose: Purpose = Purpose.SELF): Int? = act {
        if (admits()) {
            val operation = PinState(ids.nextOperation(), caller, purpose, world.credentialGeneration)
            pins[operation.id] = operation
            log(Admitted(operation.id, OperationKind.Pin, caller, purpose, operation.credentialGeneration))
            invalidateOpenPrompts()
            withDesign(operation.id, HookKind.Command) { design.admit(it, operation.read()) }
            val reserved = operation.firstWriteSeq != PinOperation.NO_WRITE
            check(reserved) { "the admission of a PIN operation submits its reservation (row 1)" }
            operation.id
        } else {
            deny(OperationKind.Pin, caller, purpose)
        }
    }

    /**
     * [caller] asks to open the fingerprint prompt for [purpose]. Returns the ID, or null when admission is denied. A
     * prompt for a PIN-change confirmation is always denied, because the fingerprint is not eligible for that purpose
     * (D2 point 7).
     */
    fun requestFingerprint(caller: Caller = Caller.SelfGate, purpose: Purpose = Purpose.SELF): Int? = act {
        if (purpose.kind != PurposeKind.PinChange && admits()) {
            val operation = OperationState(ids.nextOperation(), caller, purpose, world.credentialGeneration)
            log(Admitted(operation.id, OperationKind.Fingerprint, caller, purpose, operation.credentialGeneration))
            invalidateOpenPrompts() // only the earlier prompts: the new prompt is registered after this
            fingerprints[operation.id] = operation
            operation.id
        } else {
            deny(OperationKind.Fingerprint, caller, purpose)
        }
    }

    /** Section 2.3: an admission needs Ready and no unsettled PIN operation. */
    private fun admits(): Boolean = readiness() == Readiness.Ready && pins.values.all { it.settled }

    /** Records the denial of a request of [kind] by [caller] for [purpose]. Returns no operation ID. */
    private fun deny(kind: OperationKind, caller: Caller, purpose: Purpose): Int? {
        log(Denied(kind, readiness(), caller, purpose))
        return null
    }

    /** Invalidates the open fingerprint prompt: a new admission replaces it, and a move from Ready ends it. */
    private fun invalidateOpenPrompts() {
        fingerprints.values.filter { it.active && !it.ended }.forEach { invalidate(it) }
    }

    /** A fingerprint success arrives for the prompt [id] (D2 refinement 1). */
    fun fingerprintSuccess(id: Int) = act {
        val operation = fingerprints[id]?.takeIf { it.active && !it.ended }
        if (operation != null && readiness() == Readiness.Ready) {
            operation.ended = true
            log(Accepted(id, correct = true))
            grantSession(operation)
        } else {
            log(ResultRejected(id))
        }
    }

    /** A PIN change replaces the credentials. Every pending operation is invalidated (section 2.4). */
    fun replaceCredentials() = act {
        log(CredentialsReplaced(world.credentialGeneration + 1))
        (pins.values + fingerprints.values).filter { it.active && !it.ended }.forEach { invalidate(it) }
    }

    fun cancel(id: Int) = act {
        log(CancelRequested(id))
        val operation = pins[id] ?: fingerprints[id]
        if (operation != null && operation.active && !operation.ended) {
            operation.active = false
            log(Cancelled(id))
        }
    }

    /**
     * The PIN check of operation [id] returns. A duplicate or late result, or a result for an ID that this process did
     * not issue, changes nothing (section 2.2).
     */
    fun returnCheck(id: Int, correct: Boolean) = act {
        val operation = pins[id]?.takeIf { it.checkStarted && !it.checkReturned }
        if (operation == null) {
            log(ResultRejected(id))
        } else {
            operation.checkReturned = true
            log(CheckReturned(id, correct))
            if (operation.replaced) {
                discard(operation)
            } else {
                withDesign(operation.id, HookKind.Command) { design.onCheckReturned(it, operation.read(), correct) }
            }
        }
    }

    // ---- the ordered writer (section 2.5) ----

    /** The running write commits or not, and returns as [end] states. */
    fun completeWrite(end: WriteEnd) = act {
        if (end.commits) commitHead()
        returnHead(end.result)
    }

    /** The running write commits and holds after its commit. */
    fun commitWrite() = act { commitHead() }

    /** The running write returns [result], or throws for null, with or without an earlier [commitWrite]. */
    fun returnWrite(result: Boolean?) = act { returnHead(result) }

    /** The delay of the WRITE chain ends, and the retry is submitted if its target is still the latest mutation. */
    fun runRetry() = act {
        val target = checkNotNull(retryTarget) { "no WRITE chain is armed" }
        retryTarget = null
        if (target.id == latestMutation) enqueue(target, retry = true)
    }

    /** The payloads of the writes on the ordered writer. The first one is running. */
    val queuedWrites: List<LockoutRecord> get() = writer.map { it.mutation.payload }

    // ---- queries ----

    /** A copy of the state of PIN operation [id]. */
    fun operation(id: Int): PinOperation = pins.getValue(id).read()

    /**
     * Whether the accepted result of operation [id] authorizes [purpose] for [caller]. Only the caller and the purpose
     * of its admission qualify, and only in this process (section 2.2).
     */
    fun authorizes(id: Int, caller: Caller, purpose: Purpose): Boolean =
        sessions[id]?.let { it.caller == caller && it.purpose == purpose } == true

    /** The readiness of section 1.4: the first row that matches. */
    fun readiness(): Readiness = inputReadiness() ?: recordReadiness()

    /** The remaining time of the lock in memory under D5 point 4. Querying it can record earlier-boot proof. */
    fun remainingMs(): Long {
        val record = installed
        val deadline = record?.deadline?.takeUnless { expiryObserved || recordInvalid() }
        val current = bootId
        return if (record == null || deadline == null || current == null) 0L else underD5(record, deadline, current)
    }

    // ---- the commands behind the design context ----

    private enum class HookKind {
        /** [AdmissionDesign.confirms] and [AdmissionDesign.ownsLock] only read. */
        Predicate,

        /** A hook gives commands, and installs nothing. */
        Command,

        /** The hook at the first return of the reservation write also installs the reservation once (rows 2 to 4). */
        ReservationReturn,
    }

    /**
     * Runs one design hook for operation [operationId] with a [DesignContext] that works only until the hook returns,
     * only for that operation, and only as [kind] permits.
     */
    private fun <T> withDesign(operationId: Int, kind: HookKind, hook: (DesignContext) -> T): T {
        val context = Context(operationId, kind)
        try {
            return hook(context)
        } finally {
            context.open = false
        }
    }

    /** The [DesignContext] of one hook call of [kind] for operation [operationId]. */
    private inner class Context(private val operationId: Int, private val kind: HookKind) :
        DesignContext(CONTEXT_ORIGIN) {
        var open = true

        /** The hook installed the reservation. */
        private var installed = false

        override val memory: LockoutRecord? get() = opened { this@ModelProcess.memory }
        override val bootId: BootId? get() = opened { this@ModelProcess.bootId }
        override val wallMs: Long get() = opened { clock.wallMs }
        override val elapsedMs: Long get() = opened { clock.elapsedMs }

        override fun ownsMemory(operation: PinOperation): Boolean = memoryOwner == state(operation).id

        override fun reserve(operation: PinOperation, reservation: LockoutRecord) {
            val state = commanded(operation)
            require(state.reservation == null) { "an operation has one reservation" }
            state.reservation = reservation
            state.firstWriteSeq = submit(MutationKind.Reservation, reservation, state).seq
        }

        override fun install(record: LockoutRecord, operation: PinOperation) {
            val state = commanded(operation)
            require(record == state.reservation) { "a design installs only the reservation of its operation" }
            val first = kind == HookKind.ReservationReturn && !installed
            check(first) { "a design installs the reservation once, at the first return of its write" }
            installed = true
            this@ModelProcess.install(record, state)
        }

        override fun armRetry(mutation: Mutation) = opened {
            checkCommands()
            require(mutations[mutation.id] === mutation) { "a design arms a retry only for a mutation of its process" }
            require(mutation.operation == operationId) { "a design context acts only on the operation of its hook" }
            require(mutation.id != latestMutation || latestFailed) {
                "a design arms a retry only after the latest write of the mutation returned false or threw"
            }
            this@ModelProcess.armRetry(mutation)
        }

        override fun claimCheck(operation: PinOperation) = this@ModelProcess.claimCheck(commanded(operation))

        override fun acceptWrong(operation: PinOperation, count: Int, triggered: Boolean) =
            this@ModelProcess.acceptWrong(commanded(operation), count, triggered)

        override fun acceptCorrect(operation: PinOperation) = this@ModelProcess.acceptCorrect(commanded(operation))

        override fun discard(operation: PinOperation) = this@ModelProcess.discard(inactiveState(operation))

        override fun reportStorageUnavailable(operation: PinOperation) =
            this@ModelProcess.reportStorageUnavailable(commanded(operation))

        override fun endWithoutResult(operation: PinOperation) {
            inactiveState(operation).ended = true
        }

        private fun state(operation: PinOperation): PinState = opened {
            require(operation.id == operationId) { "a design context acts only on the operation of its hook" }
            pins.getValue(operation.id)
        }

        /** The state of [operation] for a command, which a predicate cannot give. */
        private fun commanded(operation: PinOperation): PinState = state(operation).also { checkCommands() }

        private fun checkCommands() = check(kind != HookKind.Predicate) { "a design predicate gives no commands" }

        /** The state of [operation], which a cancellation or an invalidation made inactive (rows 3, 4, and 10). */
        private fun inactiveState(operation: PinOperation): PinState =
            commanded(operation).also { require(!it.active) { "only an inactive operation ends without a result" } }

        private fun <T> opened(use: () -> T): T {
            check(open) { "a design context works only while its hook runs" }
            checkRunning()
            return use()
        }
    }

    private fun submit(kind: MutationKind, payload: LockoutRecord, operation: PinState?): WriteCall {
        val mutation = Mutation(ids.nextMutation(), kind, payload, operation?.id, revision)
        mutations[mutation.id] = mutation
        latestMutation = mutation.id
        retryTarget = null // a newer mutation cancels the WRITE chain
        return enqueue(mutation, retry = false)
    }

    /** A record becomes the record in memory. [owner] is the operation whose reservation it is. */
    private fun install(record: LockoutRecord, owner: PinState?) {
        log(MemoryInstalled(record, owner?.id))
        installed = record
        revision++
        proofHeld = false
        expiryObserved = false
        memoryOwner = owner?.id
    }

    private fun armRetry(mutation: Mutation) {
        if (mutation.id == latestMutation) retryTarget = mutation
    }

    private fun claimCheck(operation: PinState) {
        operation.checkStarted = true
        log(VerifierEntry(operation.id))
    }

    private fun acceptWrong(operation: PinState, count: Int, triggered: Boolean) {
        operation.ended = true
        log(Accepted(operation.id, correct = false))
        log(WrongPinEvent(operation.id, count))
        if (triggered) log(LockoutTriggered(operation.id))
    }

    /** Constraint I6: the session and the reset in memory come in the acceptance step. The reset write follows. */
    private fun acceptCorrect(operation: PinState) {
        operation.ended = true
        log(Accepted(operation.id, correct = true))
        grantSession(operation)
        install(LockoutRecord(0), owner = null)
        log(ResetInMemory(operation.id))
        submit(MutationKind.Reset, LockoutRecord(0), operation)
    }

    private fun grantSession(operation: OperationState) {
        sessions[operation.id] = operation
        log(Session(operation.id, operation.caller, operation.purpose))
    }

    private fun discard(operation: PinState) {
        operation.ended = true
        log(Discarded(operation.id))
    }

    private fun reportStorageUnavailable(operation: PinState) {
        operation.ended = true
        log(StorageUnavailable(operation.id))
    }

    /**
     * The residual occurrences of the in-process state that dies with this process at [restart] (section 2.3).
     * - A replacement that has not committed is a lost replacement.
     * - A storage call that keeps authentication closed and has not succeeded is a storage blockage. It sets no
     *   number of verifier entries (R-007/11).
     * - A compatibility check or a credential classification of the providers that could not complete permits no
     *   capacity and no lock time (the provider extension of R-007/11). The D3 comparison counts the verifier entries
     *   that this residual permits: those that the restarted process admits after its own provider checks give
     *   Compatible and Configured, before the matched process recovers. A supplied classification that cannot complete
     *   is not a provider fault, so it leaves no residual.
     * - An unconfirmed debit permits the count and the lock time that storage does not hold, and one verifier entry
     *   (R-007/11). Only the operation that owns the record in memory can have such a debit.
     * - Without a storage blockage, each check that has not returned permits one verifier entry (R-007/12).
     */
    internal fun lossesAtDeath(restart: Int): List<ResidualOccurrence> = buildList {
        val pending = replacement
        if (pending != null && !isCommitted(pending)) add(ResidualOccurrence(Residual.LostReplacement, restart))
        val blocked = storageBlocked()
        if (blocked) add(ResidualOccurrence(Residual.StorageBlockage, restart, entries = null))
        val incomplete = compatibility == Compatibility.CannotComplete || credentials == Credentials.CannotComplete
        if (inputsChecked && incomplete) add(ResidualOccurrence(Residual.ProviderRecovery, restart, entries = null))
        lostDebit(restart)?.let(::add)
        val unfinished = pins.values.count { it.checkStarted && !it.checkReturned }
        if (unfinished > 0 && !blocked) add(ResidualOccurrence(Residual.UnfinishedCheck, restart, entries = unfinished))
    }

    /**
     * Storage keeps authentication closed: the record read is unfinished, a PIN operation waits for storage to confirm
     * the debit that it submitted, or Replacing waits for the acknowledgement of a committed replacement. The record
     * read is unfinished while it is pending, and while the READ chain of B1 runs after a read that cannot complete,
     * also between its retries. A supplied CannotComplete after a completed lockout input starts no READ chain, so it
     * blocks nothing. An operation that submitted no write waits for no storage call. Authentication does not wait for
     * an expiry write (section 1.8) or a reset write, so those writes block nothing. The debit of a suppressed
     * operation blocks nothing, even while an earlier row of section 1.4 delays the replacement (decision record
     * section 11, point 5). A replacement that has not committed is the lost replacement of R-007/13.
     */
    private fun storageBlocked(): Boolean {
        val unfinishedRead = !recordCompleted
        val unconfirmedDebit = pins.values.any {
            !it.settled && !it.confirmed && !it.replaced && it.firstWriteSeq != PinOperation.NO_WRITE
        }
        val committedReplacement = replacement?.let(::isCommitted) == true
        return unfinishedRead || unconfirmedDebit || committedReplacement
    }

    /**
     * The debit and the lock that only memory holds: the count above the stored count, and the lock time of the record
     * in memory beyond the stored lock. In Replacing, the record in memory is invalid and enforces no lock, and the
     * lock of a lost replacement is R-007/13. The stored lock follows D5 point 4 with the boot ID of this process.
     * Retained proof does not count, because the next process starts without it. What a known boot ID in the next
     * process removes beyond this, after a death without a known ID, is R-007/10.
     */
    private fun lostDebit(restart: Int): ResidualOccurrence? {
        val debit = memoryOwner?.let { pins[it] }?.takeUnless { it.confirmed }?.reservation ?: return null
        val stored = world.storedRecord
        val now = clock.elapsedMs
        val capacity = maxOf(0, debit.count - (stored?.count ?: 0))
        val current = bootId ?: BootId.Unknown
        val storedRemaining = stored?.let { record ->
            record.deadline?.let { Policy.remaining(record.count, it, current, now, proof = false) }
        } ?: 0L
        val delay = maxOf(0L, remainingMs() - storedRemaining)
        if (capacity == 0 && delay == 0L) return null
        return ResidualOccurrence(
            residual = Residual.MemoryOnlyDebit,
            restart = restart,
            entries = 1,
            capacity = capacity,
            delayMs = delay,
        )
    }

    /** The end of the lock that readiness rests on, or null while readiness denies for another reason. */
    internal fun lockEnd(): Long? = when (readiness()) {
        Readiness.Ready -> clock.elapsedMs
        Readiness.LockedOut -> clock.elapsedMs + remainingMs()
        Readiness.Replacing -> pendingReplacementEnd()
        else -> null
    }

    /**
     * The lock end that the valid installed record gives under D5 point 4, even while an input denies. Ready and
     * LockedOut show it once every input completes. Null without a valid installed record or a boot-ID result.
     */
    private fun recordLockEnd(): Long? =
        if (installed == null || bootId == null || recordInvalid()) null else clock.elapsedMs + remainingMs()

    /** The count that readiness rests on, with the cap in Replacing. Null while readiness denies for another reason. */
    internal fun enforcedCount(): Int? = when (readiness()) {
        Readiness.Replacing -> Policy.CAP
        Readiness.Ready, Readiness.LockedOut -> memory?.count
        else -> null
    }

    /** The elapsed end of the replacement lock that Replacing waits for, or null before its payload exists. */
    internal fun pendingReplacementEnd(): Long? = replacement?.payload?.deadline?.elapsedUntil

    /** Whether a write of [mutation] committed. The ledger alone records commits. */
    private fun isCommitted(mutation: Mutation): Boolean =
        world.ledger.events<WriteSubmitted>().any { it.mutation == mutation.id && isCommitted(it.seq) }

    private fun isCommitted(seq: Int): Boolean = world.ledger.events<WriteCommitted>().any { it.seq == seq }

    /** The process holds neither a known boot ID nor earlier-boot proof for the current record. */
    internal fun unknownBootWithoutProof(): Boolean = bootId !is BootId.Known && !proofHeld

    // ---- internals ----

    private fun inputReadiness(): Readiness? = when {
        compatibility == Compatibility.Blocked -> Readiness.CompatibilityBlocked
        recordInput == RecordInput.Unsupported -> Readiness.CompatibilityBlocked
        compatibility == Compatibility.Pending -> Readiness.Loading
        compatibility == Compatibility.CannotComplete -> Readiness.Unavailable
        credentials == Credentials.Invalid -> Readiness.CredentialInvalid
        credentials == Credentials.ConfirmedEmpty -> Readiness.SetupRequired
        credentials == Credentials.Pending -> Readiness.Loading
        credentials == Credentials.CannotComplete -> Readiness.Unavailable
        else -> null
    }

    private fun recordReadiness(): Readiness = when {
        recordInput == RecordInput.Pending -> Readiness.Loading
        recordInput == RecordInput.CannotComplete -> Readiness.Unavailable
        bootId == null -> Readiness.Loading
        recordInvalid() -> Readiness.Replacing
        remainingMs() > 0L -> Readiness.LockedOut
        else -> Readiness.Ready
    }

    private fun recordInvalid(): Boolean =
        recordInput == RecordInput.Absent || recordInput == RecordInput.Invalid || foundInvalid

    /** Trust needs rows 1 to 10 of section 1.4 to pass, so no expiry write runs while one of them matches. */
    private fun trusted(): Boolean =
        inputReadiness() == null && recordInput == RecordInput.Valid && bootId != null && !foundInvalid

    /** Rules b to d of D5 point 4 for the installed record. Under rule d, u < S records earlier-boot proof. */
    private fun underD5(record: LockoutRecord, deadline: Deadline, current: BootId): Long {
        val now = clock.elapsedMs
        val ruleD = deadline.bootId !is BootId.Known || current !is BootId.Known
        if (ruleD && Policy.startsAfter(record.count, deadline, now)) proofHeld = true
        return Policy.remaining(record.count, deadline, current, now, proofHeld)
    }

    /** D5 point 8: a matching known ID with u < S, or one that contradicts earlier-boot proof, invalidates it. */
    private fun validateAgainstBoot() {
        val record = installed?.takeIf { recordInput == RecordInput.Valid } ?: return
        val deadline = record.deadline?.takeIf { it.bootId is BootId.Known && it.bootId == bootId } ?: return
        if (Policy.startsAfter(record.count, deadline, clock.elapsedMs) || proofHeld) foundInvalid = true
    }

    private fun finishStep() {
        if (recordInvalid()) suppressOperations()
        if (readiness() == Readiness.Replacing) beginReplacement()
        observeExpiry()
        invalidateOperations(readiness())
        settleOperations()
        val step = Step(readiness(), memory, remainingMs(), lockEnd(), enforcedCount())
        log(step)
        if (step.lockEnd != null) trustedStepShown = true
    }

    /**
     * The replaced-record rule of section 2.5: from the action in which the record becomes invalid, no later step of an
     * unsettled operation changes memory or submits a write. This holds even while an earlier row of section 1.4 hides
     * Replacing, before the replacement write exists.
     */
    private fun suppressOperations() = pins.values.filterNot { it.settled }.forEach { it.replaced = true }

    /** Section 1.7: Replacing builds the replacement payload and submits its first write, unless one is pending. */
    private fun beginReplacement() {
        if (replacement != null) return
        val boot = checkNotNull(bootId) { "no replacement payload while the first boot-ID read is pending" }
        val payload = LockoutRecord(Policy.CAP, Policy.deadline(Policy.CAP, clock.wallMs, clock.elapsedMs, boot))
        replacement = submit(MutationKind.Replacement, payload, operation = null).mutation
    }

    /** Section 1.8: an observed expiry clears the deadline in memory and submits the expiry write. */
    private fun observeExpiry() {
        val record = installed?.takeIf { it.deadline != null && !expiryObserved } ?: return
        if (trusted() && remainingMs() == 0L) {
            expiryObserved = true
            submit(MutationKind.Expiry, record.copy(deadline = null), operation = null)
        }
    }

    private fun invalidateOperations(state: Readiness) {
        pins.values.filter { it.active && !it.ended }.forEach { operation ->
            val ownLock = state == Readiness.LockedOut &&
                withDesign(operation.id, HookKind.Predicate) { design.ownsLock(it, operation.read()) }
            if (state != Readiness.Ready && !ownLock) invalidate(operation)
        }
        if (state != Readiness.Ready) invalidateOpenPrompts()
    }

    private fun invalidate(operation: OperationState) {
        operation.active = false
        log(Invalidated(operation.id))
    }

    private fun settleOperations() {
        pins.values
            .filter { !it.settled && it.confirmed && (!it.checkStarted || it.checkReturned) }
            .forEach {
                it.settled = true
                log(Settled(it.id))
            }
    }

    private fun enqueue(mutation: Mutation, retry: Boolean): WriteCall {
        val call = WriteCall(ids.nextWrite(), mutation, retry)
        writer.addLast(call)
        latestFailed = false // only the latest mutation gets a write
        log(WriteSubmitted(call.seq, mutation.id, mutation.kind, mutation.payload, mutation.operation, retry))
        return call
    }

    /** The running write commits. Storage then holds its payload, which the ledger records. */
    private fun commitHead() {
        val call = checkNotNull(writer.firstOrNull()) { "no write is running" }
        check(!isCommitted(call.seq)) { "write ${call.seq} has already committed" }
        log(WriteCommitted(call.seq, call.mutation.payload))
    }

    private fun returnHead(result: Boolean?) {
        val call = checkNotNull(writer.firstOrNull()) { "no write is running" }
        check(result != true || isCommitted(call.seq)) { "write ${call.seq} returns true only after its commit" }
        writer.removeFirst()
        val current = call.mutation.id == latestMutation
        log(WriteReturned(call.seq, result, current))
        if (current) latestFailed = result != true
        if (result == true) {
            pins.values.filter { pin -> !pin.confirmed && confirms(pin, call) }.forEach { it.confirmed = true }
        }
        val owner = call.mutation.operation?.let { pins[it] }
        when {
            owner != null -> if (!owner.replaced) {
                val kind = if (call.seq == owner.firstWriteSeq) HookKind.ReservationReturn else HookKind.Command
                withDesign(owner.id, kind) { design.onWriteReturned(it, owner.read(), call, result) }
            }
            call.mutation.kind == MutationKind.Expiry -> expiryReturned(call, result, current)
            call.mutation.kind == MutationKind.Replacement -> replacementReturned(call, result)
            else -> Unit
        }
        dropStaleHead()
    }

    private fun confirms(pin: PinState, call: WriteCall): Boolean =
        withDesign(pin.id, HookKind.Predicate) { design.confirms(it, pin.read(), call) }

    /**
     * Section 1.8. A current acknowledgement of the expiry of the installed record installs the record without its
     * deadline. One that is no longer current changes neither memory nor readiness (section 2.5), but it still shows
     * that storage holds the record without the deadline. So, unless a D1 replacement is pending, the installed record
     * drops the deadline and the proof, and a later known boot ID no longer makes it invalid (D5 point 8).
     */
    private fun expiryReturned(call: WriteCall, result: Boolean?, current: Boolean) {
        when {
            result != true -> armRetry(call.mutation)
            call.mutation.baseRevision != revision || replacement != null -> Unit
            current -> install(call.mutation.payload, null)
            else -> {
                installed = installed?.copy(deadline = null)
                proofHeld = false
            }
        }
    }

    private fun replacementReturned(call: WriteCall, result: Boolean?) {
        when (result) {
            true -> {
                recordInput = RecordInput.Valid
                foundInvalid = false
                replacement = null
                install(call.mutation.payload, owner = null)
            }
            else -> armRetry(call.mutation)
        }
    }

    /** A queued write starts when it reaches the head. A stale retry or a stale expiry write never starts. */
    private fun dropStaleHead() {
        var head = writer.firstOrNull()
        while (head != null && isStale(head)) {
            writer.removeFirst()
            log(WriteDropped(head.seq))
            head = writer.firstOrNull()
        }
    }

    /**
     * A retry is stale once its mutation is no longer the latest. An expiry write is stale after an install. It is also
     * stale while a D1 replacement is pending, because the record whose lock it clears is then invalid (D5 point 5).
     */
    private fun isStale(call: WriteCall): Boolean = when {
        call.retry && call.mutation.id != latestMutation -> true
        call.mutation.kind != MutationKind.Expiry -> false
        else -> call.mutation.baseRevision != revision || replacement != null
    }

    /** Only the running process of the world logs, so a process that died adds nothing to the ledger. */
    private fun log(event: ModelEvent) {
        checkRunning()
        if (startPending) {
            startPending = false
            append(ActionStarted)
        }
        append(event)
    }

    private fun checkRunning() = check(world.process === this) { "process $generation is not the running process" }
}

/**
 * The world of one model run: the clocks, the kernel boot, the ledger, and the running process. The durable state
 * follows from the ledger alone: the stored record, the next read result, and the credential generation. Process
 * death discards the process and every write that has not committed. A kernel reboot also kills the process, starts
 * the elapsed realtime again, and gives a new boot ID. The invariant checker runs after every step.
 */
class ModelWorld(
    stored: LockoutRecord?,
    clock: ModelClock = ModelClock(),
    bootId: BootId.Known = KNOWN_BOOT,
    /** The reservation rule that the world's checker applies ([InvariantChecker]). */
    reservationOf: ReservationRule? = ::c2Reservation,
    private val designFactory: () -> AdmissionDesign,
) {
    /** The current reading of the clocks. Only [advance], [adjustWall], and [reboot] move it. */
    var clock: ModelClock = clock
        private set

    private val writer = WorldLedger(stored)

    /**
     * The events of this world, as a read-only view. Only the world and the processes that it starts append to it,
     * because no class outside the world can name the type that appends ([WorldLedger]).
     */
    val ledger: ModelLedger = writer

    /** The logical cut of the next entry of [ledger]. */
    val cut: Int get() = writer.cut
    private val ids = IdSource()
    private val checker = InvariantChecker(ledger, reservationOf = reservationOf)
    private var generations = 0
    private var unknownBootAtDeath = false
    private var cutsClaimed = false

    /**
     * The boot ID of the current kernel boot. The first boot-ID read of a process returns it by default, and a known
     * result can only be this ID. Only [reboot] changes it.
     */
    var bootId: BootId.Known = bootId
        private set

    /** The record that storage holds: the payload of the last commit, or the initial record before any commit. */
    val storedRecord: LockoutRecord?
        get() = ledger.events<ModelEvent.WriteCommitted>().lastOrNull()?.payload ?: ledger.initialRecord

    /**
     * The result that storage returns at the next record read instead of the stored record: the latest supplied one,
     * until a record read takes it.
     */
    val nextRead: RecordInput?
        get() = ledger.entries.fold(null as RecordInput?) { pending, entry ->
            when (val event = entry.event) {
                is ModelEvent.InputSupplied -> (event.input as? SuppliedInput.NextRead)?.input ?: pending
                is ModelEvent.RecordRead -> null
                else -> pending
            }
        }

    /**
     * The results that the compatibility check and the credential classification return: the latest supplied ones,
     * or else a compatible format and configured credentials.
     */
    val providerResults: SuppliedInput.ProviderResults
        get() = ledger.events<ModelEvent.InputSupplied>().mapNotNull { it.input as? SuppliedInput.ProviderResults }
            .lastOrNull() ?: CONFIGURED_PROVIDERS

    /** The credential generation of the configured PIN: the first one, or the one of the last replacement. */
    val credentialGeneration: Int
        get() = ledger.events<ModelEvent.CredentialsReplaced>().lastOrNull()?.credentialGeneration
            ?: FIRST_CREDENTIAL_GENERATION

    /** The number of process deaths, kernel reboots included. Restart n is the death of process generation n. */
    var restarts = 0
        private set

    /** Whether a kernel reboot happened. D5, not the D3 comparison, governs a run with one. */
    var rebooted = false
        private set

    /** The residual occurrences that the restarts of this world caused (section 2.3), as the ledger records them. */
    val occurrences: List<ResidualOccurrence>
        get() = ledger.events<ModelEvent.ResidualRecorded>().map { it.occurrence }

    /** The kinds of residual among [occurrences]. */
    val restartResiduals: Set<Residual> get() = occurrences.map { it.residual }.toSet()

    var process: ModelProcess? = null
        private set

    val live: ModelProcess get() = checkNotNull(process) { "no process is running" }

    /**
     * Starts a process. Its provider checks complete with [providerResults], and its record read completes unless
     * [readRecord] is false. A null [boot] stays pending.
     */
    fun start(boot: BootId? = bootId, readRecord: Boolean = true): ModelProcess {
        checkNoAction()
        check(process == null) { "a process is already running" }
        val generation = ++generations
        val started = ModelProcess(generation, this, designFactory(), unknownBootAtDeath, ids) { event ->
            writer.add(generation, clock, event)
        }
        unknownBootAtDeath = false
        process = started
        writer.add(started.generation, clock, ModelEvent.ProcessStarted)
        started.checkProviders()
        if (readRecord) started.readRecord()
        if (boot != null) started.bootResult(boot)
        return started
    }

    fun kill() {
        checkNoAction()
        val dying = live
        restarts++
        dying.lossesAtDeath(restarts).forEach {
            writer.add(dying.generation, clock, ModelEvent.ResidualRecorded(it))
        }
        unknownBootAtDeath = dying.unknownBootWithoutProof()
        writer.add(dying.generation, clock, ModelEvent.ProcessDied)
        process = null
        checker.check()
    }

    /** A kernel reboot to [next] that takes [downtimeMs]. Storage keeps the last committed record. */
    fun reboot(next: BootId.Known, downtimeMs: Long = 0L) {
        checkNoAction()
        require(next != bootId) { "a kernel reboot gives a new boot ID" }
        val rebootedClock = clock.rebooted(downtimeMs) // refuses a negative downtime before anything changes
        if (process != null) kill()
        unknownBootAtDeath = false
        rebooted = true
        clock = rebootedClock
        bootId = next
        writer.add(generations, clock, ModelEvent.KernelRebooted(next))
        checker.check()
    }

    fun advance(ms: Long) {
        checkNoAction()
        clock = clock.advanced(ms)
        process?.tick()
    }

    /** The wall clock jumps by [deltaMs]. The elapsed realtime does not change. */
    fun adjustWall(deltaMs: Long) {
        checkNoAction()
        clock = clock.adjusted(deltaMs)
        process?.tick()
    }

    /** Storage returns [input] at the next record read, and the ledger records it as a supplied input. */
    fun supplyNextRead(input: RecordInput) {
        checkNoAction()
        val generation = process?.generation ?: generations
        writer.add(generation, clock, ModelEvent.InputSupplied(SuppliedInput.NextRead(input)))
        checker.check()
    }

    /**
     * The providers return [compatibility] and [credentials] at every later check, until the next supply. A running
     * process keeps its inputs until it checks again.
     */
    fun supplyProviderResults(compatibility: Compatibility, credentials: Credentials) {
        checkNoAction()
        val generation = process?.generation ?: generations
        val supplied = SuppliedInput.ProviderResults(compatibility, credentials)
        writer.add(generation, clock, ModelEvent.InputSupplied(supplied))
        checker.check()
    }

    /**
     * The right to start the next cut of the ledger of this world, between process actions. One schedule claims it
     * ([MatchedRuns]). The claim and each use refuse while a process action runs, so a design hook can neither take
     * nor use it.
     */
    internal fun claimCuts(): () -> Unit {
        checkNoAction()
        check(!cutsClaimed) { "one schedule marks the cuts of a world" }
        cutsClaimed = true
        return {
            checkNoAction()
            writer.markCut()
        }
    }

    /** The lock time that the process started by [restart] removed inside its generation. */
    internal fun delayRemovedAfter(restart: Int): Long = ledger.events<ModelEvent.ResidualRecorded>()
        .filter { it.insideGeneration && it.occurrence.restart == restart }
        .sumOf { it.occurrence.delayMs }

    /** Checks the ledger after a process action. A design hook cannot call it, because the action still runs then. */
    internal fun afterStep() {
        checkNoAction()
        checker.check()
    }

    /** Refuses a world change while a process action runs, such as a change from inside a design hook. */
    private fun checkNoAction() = check(process?.inAction != true) { "a process action is running" }

    /**
     * The ledger of one world, with the commands that append to it. It is private to [ModelWorld], so without
     * reflection no other class, in Kotlin or in Java, can name it, cast the ledger to it, or call its commands.
     */
    private class WorldLedger(override val initialRecord: LockoutRecord?) : ModelLedger {
        private val list = mutableListOf<LedgerEntry>()

        override val entries: List<LedgerEntry> = Collections.unmodifiableList(list)

        /** The logical cut of the next entry. */
        var cut = 0
            private set

        /** Adds [event] at the times that [clock] shows. */
        fun add(generation: Int, clock: ModelClock, event: ModelEvent) {
            list += LedgerEntry(generation, clock.elapsedMs, event, cut, clock.wallMs)
        }

        /**
         * Starts the next logical cut. [MatchedRuns] marks the same cut in both worlds of a D3 comparison after each
         * step of its schedule, and it refuses a step that gives an external input to the two worlds at different clock
         * times. Inside one cut, only elapsed time and external inputs order the entries of the two worlds, so the
         * order in which a step drives the worlds does not change the comparison.
         */
        fun markCut() {
            cut++
        }
    }

    companion object {
        val KNOWN_BOOT = BootId.Known("boot-1")

        /** The provider results of a world before any supply: a compatible format and configured credentials. */
        val CONFIGURED_PROVIDERS = SuppliedInput.ProviderResults(Compatibility.Compatible, Credentials.Configured)
    }
}
