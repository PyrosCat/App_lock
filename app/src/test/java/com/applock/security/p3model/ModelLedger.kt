package com.applock.security.p3model

import java.util.Collections

/** How the storage call of a write ends: whether it commits, and what it returns. A null result is a throw. */
enum class WriteEnd(val commits: Boolean, val result: Boolean?) {
    ReturnTrue(true, true),
    ReturnFalse(false, false),
    Throw(false, null),
    CommitThenFalse(true, false),
    CommitThenThrow(true, null),
}

enum class MutationKind { Reservation, Reset, Expiry, Replacement }

/** The kind of an admitted operation (section 2.2). */
enum class OperationKind { Pin, Fingerprint }

/**
 * A result that storage or the platform supplies, outside any request of the process (sections 1.3 and 1.6).
 *
 * Pending is the state of an input before its first result. A supplied record input, a next read result, and provider
 * results are completed results, so none of them is Pending. A Valid record input comes only from a record read of the
 * stored record, so no supply gives it. A supplied C1 classification ([Inputs]) is a state, not a result: it can be
 * Pending, to test how C1 handles an input that has not completed.
 */
sealed interface SuppliedInput {
    /**
     * A lockout-record result for the running process: a record read that cannot complete, or Invalid, as case DA14c
     * supplies it. The storage boundary gives the other results only at a record read.
     */
    data class Record(val input: RecordInput) : SuppliedInput {
        init {
            val inProcess = input == RecordInput.CannotComplete || input == RecordInput.Invalid
            require(inProcess) { "a supplied result for a running process is CannotComplete or Invalid" }
        }
    }

    /** The C1 compatibility and credential inputs for the running process. */
    data class Inputs(val compatibility: Compatibility, val credentials: Credentials) : SuppliedInput

    /** The result that the next record read returns. */
    data class NextRead(val input: RecordInput) : SuppliedInput {
        init {
            requireSuppliedRecordInput(input)
        }
    }

    /**
     * The results that every later compatibility check and credential classification return, until the next supply:
     * the underlying format, policy, and credentials, or a fault.
     */
    data class ProviderResults(val compatibility: Compatibility, val credentials: Credentials) : SuppliedInput {
        init {
            val completed = compatibility != Compatibility.Pending && credentials != Credentials.Pending
            require(completed) { "a provider check returns a completed result, not Pending" }
        }
    }
}

private fun requireSuppliedRecordInput(input: RecordInput) =
    require(input != RecordInput.Pending && input != RecordInput.Valid) {
        "a supplied record input is neither Pending nor Valid"
    }

/** One record mutation. Its payload never changes, so every write of it carries that payload (constraint I8). */
class Mutation(
    val id: Int,
    val kind: MutationKind,
    val payload: LockoutRecord,
    val operation: Int?,
    val baseRevision: Int,
)

/** One storage call on the ordered writer. A retry is a new call that carries the same mutation. */
class WriteCall(val seq: Int, val mutation: Mutation, val retry: Boolean)

/** The observable events of the model, which [InvariantChecker] reads from the ledger. */
sealed interface ModelEvent {
    data object ProcessStarted : ModelEvent

    /**
     * A process action begins: a call, a storage or platform result, or a tick. The [Step] at its end closes it. Its
     * other events come between the two, and actions never overlap.
     */
    data object ActionStarted : ModelEvent

    data object ProcessDied : ModelEvent

    /** A kernel reboot to [bootId]. It follows the death of the running process, if one runs. */
    data class KernelRebooted(val bootId: BootId.Known) : ModelEvent

    /**
     * A record read completed (section 1.3). It returns the supplied result [input] that storage held for it, or the
     * stored [record] as Valid, or Absent when storage holds no record.
     */
    data class RecordRead(val input: RecordInput, val record: LockoutRecord? = null) : ModelEvent {
        init {
            require(input != RecordInput.Pending) { "a completed record read is never Pending" }
            val withRecord = record != null
            require((input == RecordInput.Valid) == withRecord) { "a record read returns a record exactly when Valid" }
        }
    }

    /** A boot-ID read of the running process returned [result] (D5 points 4 and 8). */
    data class BootIdRead(val result: BootId) : ModelEvent

    /**
     * The compatibility check and the credential classification of the running process completed with the results
     * that the providers held (section 1.3). A process starts with both inputs Pending, and only this event or a
     * supplied input sets them.
     */
    data class ProvidersChecked(val compatibility: Compatibility, val credentials: Credentials) : ModelEvent

    /**
     * [record] becomes the record in memory, as the reservation of operation [owner] or of no operation. Each install
     * clears the earlier-boot proof and the observed expiry of the record before it.
     */
    data class MemoryInstalled(val record: LockoutRecord, val owner: Int?) : ModelEvent

    /** An admission, with the caller, the purpose, and the credential generation that the operation keeps. */
    data class Admitted(
        val operation: Int,
        val kind: OperationKind,
        val caller: Caller = Caller.SelfGate,
        val purpose: Purpose = Purpose.SELF,
        val credentialGeneration: Int = FIRST_CREDENTIAL_GENERATION,
    ) : ModelEvent

    /** A credential replacement: the credentials of [credentialGeneration] replace the earlier ones. */
    data class CredentialsReplaced(val credentialGeneration: Int) : ModelEvent

    /** A denied admission, with the caller and the purpose of the request. */
    data class Denied(
        val kind: OperationKind,
        val readiness: Readiness,
        val caller: Caller = Caller.SelfGate,
        val purpose: Purpose = Purpose.SELF,
    ) : ModelEvent

    data class WriteSubmitted(
        val seq: Int,
        val mutation: Int,
        val kind: MutationKind,
        val payload: LockoutRecord,
        val operation: Int?,
        val retry: Boolean,
    ) : ModelEvent

    /** A queued write that never started, because it no longer applied when it reached the head of the writer. */
    data class WriteDropped(val seq: Int) : ModelEvent

    data class WriteCommitted(val seq: Int, val payload: LockoutRecord) : ModelEvent

    data class WriteReturned(val seq: Int, val result: Boolean?, val current: Boolean) : ModelEvent

    data class VerifierEntry(val operation: Int) : ModelEvent

    data class CheckReturned(val operation: Int, val correct: Boolean) : ModelEvent

    data class Accepted(val operation: Int, val correct: Boolean) : ModelEvent

    data class Discarded(val operation: Int) : ModelEvent

    /**
     * A result that changes nothing (section 2.2): a fingerprint success that is not accepted, or a PIN result that is
     * a duplicate, comes late, or names an ID that this process did not issue.
     */
    data class ResultRejected(val operation: Int) : ModelEvent

    /** The session of an accepted result. It goes to the caller of the operation and unlocks only its purpose. */
    data class Session(
        val operation: Int,
        val caller: Caller = Caller.SelfGate,
        val purpose: Purpose = Purpose.SELF,
    ) : ModelEvent

    data class ResetInMemory(val operation: Int) : ModelEvent

    data class WrongPinEvent(val operation: Int, val count: Int) : ModelEvent

    data class LockoutTriggered(val operation: Int) : ModelEvent

    data class StorageUnavailable(val operation: Int) : ModelEvent

    /** A caller asks to cancel [operation]. Every request is logged, even a request that changes nothing. */
    data class CancelRequested(val operation: Int) : ModelEvent

    data class Cancelled(val operation: Int) : ModelEvent

    data class Invalidated(val operation: Int) : ModelEvent

    data class Settled(val operation: Int) : ModelEvent

    /**
     * A residual occurrence that a restart caused (section 2.3). [insideGeneration] marks lock time that the process
     * started by the restart removed after its first step with a lock end, at a boot-ID retry after UNKNOWN (R-007/10).
     */
    data class ResidualRecorded(val occurrence: ResidualOccurrence, val insideGeneration: Boolean = false) : ModelEvent

    /** Storage or the platform supplies [input]. A D3 schedule gives each supplied input to both runs. */
    data class InputSupplied(val input: SuppliedInput) : ModelEvent

    /**
     * The public state after a step: readiness, the record in memory, and its remaining time. [lockEnd] and
     * [enforcedCount] are the lock end and the count that readiness rests on, and null while readiness denies for
     * another reason, such as a pending read.
     */
    data class Step(
        val readiness: Readiness,
        val memory: LockoutRecord?,
        val remainingMs: Long,
        val lockEnd: Long? = null,
        val enforcedCount: Int? = null,
    ) : ModelEvent
}

/**
 * The operation whose result this event belongs to: an acceptance, a session, a reset in memory, a wrong-PIN event,
 * LOCKOUT_TRIGGERED, or the result "storage unavailable". Null for every other event.
 */
fun ModelEvent.resultOperation(): Int? = when (this) {
    is ModelEvent.Accepted -> operation
    is ModelEvent.Session -> operation
    is ModelEvent.ResetInMemory -> operation
    is ModelEvent.WrongPinEvent -> operation
    is ModelEvent.LockoutTriggered -> operation
    is ModelEvent.StorageUnavailable -> operation
    else -> null
}

/** The credential generation of the configured PIN when a world starts. */
const val FIRST_CREDENTIAL_GENERATION = 1

/**
 * One ledger entry: the event, the process generation that produced it, the elapsed time, the logical cut, and the
 * wall time.
 */
data class LedgerEntry(
    val generation: Int,
    val elapsedMs: Long,
    val event: ModelEvent,
    val cut: Int,
    val wallMs: Long = 0L,
)

/**
 * The ordered record of every model event across process generations, as a read-only view. Storage holds
 * [initialRecord] until the first commit, so the ledger alone defines the durable state. Only a [ModelWorld] and its
 * processes append to the ledger of the world. [recorded] and [copyOf] build fixed ledgers that nothing can extend.
 */
interface ModelLedger {
    val initialRecord: LockoutRecord?

    val entries: List<LedgerEntry>

    companion object {
        /**
         * A fixed ledger that holds [events] at elapsed time 0, in cut 0. Each ProcessStarted starts the next
         * generation, as in a world, so the entries before the first one have generation 0.
         */
        fun recorded(initialRecord: LockoutRecord?, events: List<ModelEvent>): ModelLedger {
            var generation = 0
            val entries = events.map { event ->
                if (event is ModelEvent.ProcessStarted) generation++
                LedgerEntry(generation, elapsedMs = 0L, event = event, cut = 0)
            }
            return copyOf(initialRecord, entries)
        }

        /** A fixed ledger that holds [entries] as they are. */
        fun copyOf(initialRecord: LockoutRecord?, entries: List<LedgerEntry>): ModelLedger =
            FixedLedger(initialRecord, entries)
    }
}

inline fun <reified T : ModelEvent> ModelLedger.events(): List<T> = entries.map { it.event }.filterIsInstance<T>()

/** The verifier entries, as D3 counts them: each start of a PIN check. */
fun ModelLedger.verifierEntries(): List<LedgerEntry> = entries.filter { it.event is ModelEvent.VerifierEntry }

fun ModelLedger.writesOf(operation: Int): List<ModelEvent.WriteSubmitted> =
    events<ModelEvent.WriteSubmitted>().filter { it.operation == operation }

private class FixedLedger(override val initialRecord: LockoutRecord?, entries: List<LedgerEntry>) : ModelLedger {
    override val entries: List<LedgerEntry> = Collections.unmodifiableList(entries.toList())
}
