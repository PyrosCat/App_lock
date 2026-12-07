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
import com.applock.security.p3model.ModelEvent.KernelRebooted
import com.applock.security.p3model.ModelEvent.LockoutTriggered
import com.applock.security.p3model.ModelEvent.MemoryInstalled
import com.applock.security.p3model.ModelEvent.ProcessDied
import com.applock.security.p3model.ModelEvent.ProcessStarted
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * The nine invariants of section 3.4 of the step 2 designs, with the operation identity of section 2.2, the admission
 * rule of D2, and constraints I5 and I6, checked after every step. The checker reads only the ledger, so it does not
 * depend on the transition implementation that it checks. It derives from the ledger which write is current, when an
 * operation may settle, and which result each PIN check returned. [holdsDebit] states whether an acknowledged write
 * holds the debit of a reservation: under C2, a later write with at least the reserved count. [reservationOf] gives
 * the reservation that row 1 builds: under C2, the count plus one.
 *
 * The checker keeps the state that several rules read, and each rule keeps its own state between calls. Each call
 * reads only the ledger entries that arrived since the last one. The rules see each entry in rule order, and the
 * first failure ends the check: every later call throws it again.
 */
class InvariantChecker(
    private val ledger: ModelLedger,
    private val holdsDebit: (reservation: WriteSubmitted, acknowledged: WriteSubmitted) -> Boolean = ::c2HoldsDebit,
    /**
     * The reservation that row 1 requires of each admission. Null leaves the reservation record to the D3 comparison,
     * for the D3 cases whose designs build faulty reservations.
     */
    private val reservationOf: ReservationRule? = ::c2Reservation,
    /**
     * Whether a process event outside an action fails the run. Only the hand-built ledgers of the checker's own tests,
     * which place process events outside actions, turn this off. Every other rule stays on.
     */
    private val processEventsInActions: Boolean = true,
) {
    private val submissions = HashMap<Int, WriteSubmitted>()

    /** The reservation write of each PIN operation: the first write of its reservation mutation, not a retry. */
    private val reservations = HashMap<Int, WriteSubmitted>()

    /** The PIN operations that the running process admitted, in admission order. */
    private val runningPins = LinkedHashSet<Int>()

    /** The writes that storage acknowledged in the running process. */
    private val acknowledged = ArrayList<WriteSubmitted>()

    /**
     * The record revisions of the running process: its installs and the first writes of its D1 replacements. Each one
     * makes an earlier expiry write stale.
     */
    private var revisions = 0

    /** The record revisions of the running process before the first write of each expiry mutation. */
    private val expiryBases = HashMap<Int, Int>()

    /** The rule that tracks the running process. [MemoryFollowsInstalls] reads from it whether the record is valid. */
    private val residualRule = ResidualsFollowTheirCauses()
    private val rules: List<Rule> = listOf(
        EventsBelongToTheRunningProcess(),
        ChecksFollowConfirmedReservations(),
        AdmissionsSubmitTheirReservations(),
        OperationsStayInTheirProcess(),
        PinResultsComeFromChecks(),
        SettlementsFollowBothConditions(),
        AdmissionsWaitForSettlement(),
        RequestsFollowReadiness(),
        InactivityFollowsItsCause(),
        InactiveOperationsGetNothing(),
        OperationsEndByTheirCauses(),
        ResultsKeepTheirAdmission(),
        StoredCountDecreasesOnlyByReset(),
        MutationsKeepTheirPayload(),
        ReadsComeAtStartupOrInTheReadChain(),
        ChecksReturnProviderResults(),
        EventsFollowAcceptedWrongResults(),
        EventsCarryTheOwnCount(),
        EffectsComeInTheAcceptanceStep(),
        ActionsStartWithTheirTrigger(),
        WritesRunInOrder(),
        AcknowledgedOperationsSettle(),
        MemoryFollowsInstalls(),
        ElapsedTimeMovesForward(),
        BootIdsStayFixed(),
        residualRule,
        WritesFollowTheirCauses(),
        StepsCloseActions(),
    )

    /** The entries that the rules saw. The ledger keeps them unchanged and in order. */
    private val seen = ArrayList<LedgerEntry>()

    /** The initial record of the ledger when the checker started. */
    private val initialRecord = ledger.initialRecord

    /** The elapsed time of the entry that the rules see. */
    private var elapsedMs = 0L

    /** The wall time of the entry that the rules see. */
    private var wallMs = 0L

    /** The process generation of the entry that the rules see. */
    private var generation = 0

    /** The logical cut of the entry that the rules see. */
    private var cut = 0

    /** The first failure. */
    private var failure: Throwable? = null

    /**
     * Checks that the ledger keeps its initial record and the entries that the rules saw, unchanged and in order. Then
     * checks the entries that arrived since the last call, and that the ledger ends in a complete state: no action open
     * and no residual waiting for its death. The model calls this only between its steps. A ledger that failed once
     * stays failed, even when a caller catches the failure, because the rules already saw the entries up to the
     * failing one.
     */
    fun check() {
        failure?.let { throw it }
        runCatching { checkNewEntries() }.exceptionOrNull()?.let {
            failure = it
            throw it
        }
    }

    private fun checkNewEntries() {
        val entries = ledger.entries
        assertEquals("ledger: the initial record stays the same", initialRecord, ledger.initialRecord)
        val kept = entries.size >= seen.size && entries.subList(0, seen.size) == seen
        assertTrue("ledger: the checked entries stay in place, unchanged and in order", kept)
        while (seen.size < entries.size) {
            val entry = entries[seen.size]
            seen += entry
            val event = entry.event
            elapsedMs = entry.elapsedMs
            wallMs = entry.wallMs
            generation = entry.generation
            cut = entry.cut
            recordShared(event)
            rules.forEach { it.observe(event) }
        }
        rules.forEach { it.finish() }
    }

    /** Updates the state that several rules read, before the rules see [event]. */
    private fun recordShared(event: ModelEvent) {
        when (event) {
            is ProcessStarted -> {
                runningPins.clear()
                acknowledged.clear()
                revisions = 0
                expiryBases.clear()
            }
            is Admitted -> if (event.kind == OperationKind.Pin) runningPins += event.operation
            is WriteSubmitted -> submitted(event)
            is WriteReturned -> if (event.result == true) submissions[event.seq]?.let { acknowledged += it }
            is MemoryInstalled -> revisions++
            else -> Unit
        }
    }

    /** Records a submitted write. The first write of a D1 replacement starts a record revision. */
    private fun submitted(event: WriteSubmitted) {
        submissions[event.seq] = event
        val reservation = event.kind == MutationKind.Reservation && !event.retry
        if (reservation) event.operation?.let { reservations.putIfAbsent(it, event) }
        if (event.kind == MutationKind.Expiry) expiryBases.putIfAbsent(event.mutation, revisions)
        if (event.kind == MutationKind.Replacement && !event.retry) revisions++
    }

    /** Whether storage acknowledged, in the running process, a write that holds the debit of [operation]. */
    private fun debitAcknowledged(operation: Int): Boolean {
        val reservation = reservations[operation] ?: return false
        return acknowledged.any { holdsDebit(reservation, it) }
    }

    private interface Rule {
        fun observe(event: ModelEvent)

        /** Fails when the ledger, as it ends now, leaves an expectation of this rule open. */
        fun finish() = Unit
    }

    /**
     * Each entry has the generation of the running process, and a process starts with the next generation. Only a
     * running process has events. While no process runs, the world records only kernel reboots, supplied read results,
     * and supplied provider results, with the generation of the last process.
     */
    private inner class EventsBelongToTheRunningProcess : Rule {
        private var last = 0
        private var running = false

        override fun observe(event: ModelEvent) {
            val wasRunning = running
            if (event is ProcessStarted) last++
            when (event) {
                is ProcessStarted -> running = true
                is ProcessDied -> running = false
                else -> Unit
            }
            assertEquals("lifecycle: the entry has the generation of the running process", last, generation)
            val allowed = when (event) {
                is ProcessStarted, is KernelRebooted -> !wasRunning
                is InputSupplied -> {
                    val input = event.input
                    wasRunning || input is SuppliedInput.NextRead || input is SuppliedInput.ProviderResults
                }
                else -> wasRunning
            }
            assertTrue("lifecycle: only a running process has events, and only one process runs", allowed)
        }
    }

    /**
     * Invariant 1: one check per operation that the running process admitted, after the first write of the operation,
     * which is its reservation, returned true. An operation has one reservation mutation, and a later write of it is a
     * retry.
     */
    private inner class ChecksFollowConfirmedReservations : Rule {
        private val returnedTrue = HashSet<Int>()
        private val started = HashSet<Int>()

        /** The reservation mutation of each operation that submitted a write. */
        private val reservationMutations = HashMap<Int, Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is WriteSubmitted -> event.operation?.let { written(it, event) }
                is WriteReturned -> if (event.result == true) returnedTrue += event.seq
                is VerifierEntry -> {
                    val admission = "invariant 1: operation ${event.operation} is admitted by the running process"
                    assertTrue(admission, event.operation in runningPins)
                    val reservation = reservations[event.operation]
                    assertTrue(
                        "invariant 1: the check of operation ${event.operation} follows its first write, a " +
                            "reservation that returned true",
                        reservation != null && reservation.seq in returnedTrue,
                    )
                    val firstCheck = started.add(event.operation)
                    assertTrue("invariant 1: operation ${event.operation} starts one check", firstCheck)
                }
                else -> Unit
            }
        }

        private fun written(operation: Int, event: WriteSubmitted) {
            val known = reservationMutations[operation]
            if (known == null) {
                reservationMutations[operation] = event.mutation
                val reservation = event.kind == MutationKind.Reservation && !event.retry
                assertTrue("invariant 1: the first write of operation $operation is its reservation", reservation)
            } else if (event.kind == MutationKind.Reservation) {
                val message = "invariant 1: operation $operation has one reservation mutation"
                assertEquals(message, known, event.mutation)
            }
        }
    }

    /**
     * Row 1: the action that admits a PIN operation submits its reservation. The write may queue behind another write,
     * so it need not commit or return in that action. The rule checks at the step that closes the action.
     */
    private inner class AdmissionsSubmitTheirReservations : Rule {
        /** The PIN operations of the open action that have submitted no reservation. */
        private val unreserved = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> unreserved.clear()
                is Admitted -> if (event.kind == OperationKind.Pin) unreserved += event.operation
                is WriteSubmitted -> {
                    val reservation = event.kind == MutationKind.Reservation && !event.retry
                    if (reservation) event.operation?.let { unreserved -= it }
                }
                is Step -> {
                    val missing = unreserved.firstOrNull()
                    val message = "row 1: the action that admits PIN operation $missing submits its reservation"
                    assertTrue(message, missing == null)
                }
                else -> Unit
            }
        }
    }

    /**
     * Each Step closes exactly one action, which began with ActionStarted. Actions never overlap, and a process starts
     * and dies only between actions. A Step therefore cannot be added inside an action or after another Step, and none
     * can be removed, without an action left open or a Step without its action. Each action has one Step, so a repeated
     * observation, such as a second tick at the same moment, is its own action. An action happens at one moment: its
     * entries have the elapsed time, the wall time, and the logical cut of its ActionStarted.
     *
     * The world records process starts and deaths, kernel reboots, death residuals, and supplied next reads and
     * provider results between actions. Every other event, including an R-007/10 residual and an input supplied to the
     * running process, comes inside an action ([processEventsInActions]).
     */
    private inner class StepsCloseActions : Rule {
        private var open = false

        /** The elapsed time, the wall time, and the logical cut of the open action. */
        private var moment = Triple(0L, 0L, 0)

        override fun observe(event: ModelEvent) {
            val wasOpen = open
            if (wasOpen) {
                assertEquals("actions: an entry has the moment of its action", moment, Triple(elapsedMs, wallMs, cut))
            }
            when (event) {
                is ActionStarted -> {
                    open = true
                    moment = Triple(elapsedMs, wallMs, cut)
                    assertFalse("actions: an action starts only after the previous one closed", wasOpen)
                }
                is Step -> {
                    open = false
                    assertTrue("actions: a Step closes an action that started", wasOpen)
                }
                is ProcessStarted, is ProcessDied, is KernelRebooted -> {
                    open = false
                    assertFalse("actions: a process starts or dies only between actions", wasOpen)
                }
                else -> if (event.recordedByTheWorld()) {
                    assertFalse("actions: a world event comes between actions", wasOpen)
                } else if (processEventsInActions) {
                    assertTrue("actions: a process event comes inside an action", wasOpen)
                }
            }
        }

        override fun finish() = assertFalse("actions: every action that started has its Step", open)
    }

    /**
     * Each action starts from at most one trigger, its first event after ActionStarted: an admission or a denial, a
     * fingerprint result or a rejected result, a check return, a cancellation, a credential replacement, a provider
     * check, a record or boot-ID read, an input supplied to the process, a write commit or return, or a retry. A commit
     * and the return of the same write may follow each other, whatever the return gives. Every later event of the
     * action is an effect. A PIN result is an effect of its check return. An action without a trigger, such as a tick,
     * holds only effects, such as an observed expiry. The other rules check that each effect has its cause.
     */
    private inner class ActionsStartWithTheirTrigger : Rule {
        private val fingerprintPrompts = HashSet<Int>()

        /** The number of events that the open action holds after ActionStarted, or -1 between actions. */
        private var position = -1

        /** The write that the open action committed as its first event, whose return may follow as its second. */
        private var committedFirst: Int? = null

        override fun observe(event: ModelEvent) {
            if (event is Admitted && event.kind == OperationKind.Fingerprint) fingerprintPrompts += event.operation
            when (event) {
                is ActionStarted -> {
                    position = 0
                    committedFirst = null
                }
                is Step, is ProcessStarted, is ProcessDied, is KernelRebooted -> position = -1
                else -> if (position >= 0) observeInAction(event)
            }
        }

        private fun observeInAction(event: ModelEvent) {
            position++
            val pairedReturn = position == 2 && event is WriteReturned && event.seq == committedFirst
            if (position == 1 && event is WriteCommitted) committedFirst = event.seq
            val message = "actions: a trigger is the first event of its action, or the return of the write whose " +
                "commit is the first event (${event.javaClass.simpleName} is event $position)"
            assertTrue(message, !isTrigger(event) || position == 1 || pairedReturn)
        }

        private fun isTrigger(event: ModelEvent): Boolean = when (event) {
            is ProvidersChecked, is RecordRead, is BootIdRead, is Admitted, is Denied, is CredentialsReplaced,
            is CancelRequested, is CheckReturned, is ResultRejected, is WriteCommitted, is WriteReturned -> true
            is WriteSubmitted -> event.retry
            is InputSupplied -> !event.recordedByTheWorld()
            is Accepted -> event.operation in fingerprintPrompts
            else -> false
        }
    }

    /** A death residual, which is every residual but the R-007/10 earlier admission, or a world-level supply. */
    private fun ModelEvent.recordedByTheWorld(): Boolean = when (this) {
        is ResidualRecorded -> occurrence.residual != Residual.EarlierAdmission
        is InputSupplied -> input is SuppliedInput.NextRead || input is SuppliedInput.ProviderResults
        else -> false
    }

    /**
     * Section 2.2: an operation ID is valid only in the process that issued it. No two admissions of a world share an
     * ID, even across process generations, so the evidence of one operation never stands for another. In the same way,
     * the commit or acknowledgement of one write never stands for another: each write submission has a larger
     * sequence number than every earlier one, and a mutation belongs to the process that created it. The sequence
     * numbers thus follow the submission order, which [holdsDebit] compares. A retry carries its mutation, so every
     * write of a mutation has the kind and the operation of its first write. A write names a PIN operation that the
     * running process admitted, a check returns once after it started in the running process, and only an operation
     * that the running process admitted gets a result. A write commits and returns only in the process that submitted
     * it.
     */
    private inner class OperationsStayInTheirProcess : Rule {
        private val admitted = HashSet<Int>()
        private val everAdmitted = HashSet<Int>()
        private val runningChecks = HashSet<Int>()

        /** The sequence number of the last write that a process of the world submitted. */
        private var lastSeq: Int? = null

        /** The writes that the running process submitted. */
        private val runningWrites = HashSet<Int>()

        /** The process generation of each mutation. */
        private val mutationGenerations = HashMap<Int, Int>()

        /** The first write of each mutation. */
        private val firstWrites = HashMap<Int, WriteSubmitted>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> {
                    admitted.clear()
                    runningChecks.clear()
                    runningWrites.clear()
                }
                is WriteCommitted -> assertRunningWrite(event.seq)
                is WriteReturned -> assertRunningWrite(event.seq)
                is Admitted -> {
                    admitted += event.operation
                    val reused = !everAdmitted.add(event.operation)
                    assertFalse("$IDENTITY: operation ID ${event.operation} was not admitted before", reused)
                }
                is WriteSubmitted -> writeSubmitted(event)
                is VerifierEntry -> runningChecks += event.operation
                is CheckReturned -> {
                    val message = "$IDENTITY: the check of operation ${event.operation} returns once, after it " +
                        "started in the running process"
                    assertTrue(message, runningChecks.remove(event.operation))
                }
                is Discarded -> assertAdmitted(event.operation)
                else -> event.resultOperation()?.let(::assertAdmitted)
            }
        }

        private fun writeSubmitted(event: WriteSubmitted) {
            val mutation = event.mutation
            val later = lastSeq?.let { event.seq > it } ?: true
            assertTrue("$IDENTITY: write ${event.seq} has a larger sequence number than every earlier write", later)
            lastSeq = event.seq
            runningWrites += event.seq
            val owner = mutationGenerations.getOrPut(mutation) { generation }
            assertTrue("$IDENTITY: mutation $mutation belongs to one process", owner == generation)
            val first = firstWrites.getOrPut(mutation) { event }
            assertEquals("$IDENTITY: mutation $mutation keeps one kind", first.kind, event.kind)
            assertEquals("$IDENTITY: mutation $mutation keeps one operation", first.operation, event.operation)
            event.operation?.let { operation ->
                val message = "$IDENTITY: write ${event.seq} names a PIN operation that the running process admitted"
                assertTrue(message, operation in runningPins)
            }
        }

        private fun assertAdmitted(operation: Int) {
            val message = "$IDENTITY: operation $operation gets a result only in the process that admitted it"
            assertTrue(message, operation in admitted)
        }

        private fun assertRunningWrite(seq: Int) {
            val message = "$IDENTITY: write $seq commits and returns only in the process that submitted it"
            assertTrue(message, seq in runningWrites)
        }
    }

    /** Invariants 4, 6, and 7 read the accepted result, so an accepted PIN result must be the result of its check. */
    private inner class PinResultsComeFromChecks : Rule {
        private val pins = HashSet<Int>()
        private val returned = HashMap<Int, Boolean>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is Admitted -> if (event.kind == OperationKind.Pin) pins += event.operation
                is CheckReturned -> returned[event.operation] = event.correct
                is Accepted -> if (event.operation in pins) {
                    val message = "the accepted result of PIN operation ${event.operation} is the result of its check"
                    assertEquals(message, returned[event.operation], event.correct)
                }
                else -> Unit
            }
        }
    }

    /**
     * Invariant 2 relies on settlement. A PIN operation of the running process settles once, after storage acknowledged
     * a write that holds its debit, and after its check returned if one started (section 2.3).
     */
    private inner class SettlementsFollowBothConditions : Rule {
        private val running = HashSet<Int>()
        private val settled = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> running.clear()
                is VerifierEntry -> running += event.operation
                is CheckReturned -> running -= event.operation
                is Settled -> settlement(event.operation)
                else -> Unit
            }
        }

        private fun settlement(operation: Int) {
            assertTrue(
                "invariant 2: PIN operation $operation of the running process settles once",
                operation in runningPins && settled.add(operation),
            )
            val acknowledgedDebit = debitAcknowledged(operation)
            assertTrue("invariant 2: storage acknowledged the debit of operation $operation", acknowledgedDebit)
            val message = "invariant 2: the check of operation $operation has not started or has returned"
            assertFalse(message, operation in running)
        }
    }

    /** Invariant 2: no admission while a PIN operation is unsettled, and each result is consumed at most once. */
    private inner class AdmissionsWaitForSettlement : Rule {
        private val unsettled = HashSet<Int>()
        private val consumed = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> unsettled.clear()
                is Admitted -> {
                    assertTrue("invariant 2: no admission while $unsettled is unsettled", unsettled.isEmpty())
                    if (event.kind == OperationKind.Pin) unsettled += event.operation
                }
                is Settled -> unsettled -= event.operation
                is Accepted -> assertTrue(CONSUMED_ONCE, consumed.add(event.operation))
                is Discarded -> assertTrue(CONSUMED_ONCE, consumed.add(event.operation))
                is StorageUnavailable -> assertTrue(CONSUMED_ONCE, consumed.add(event.operation))
                else -> Unit
            }
        }
    }

    /**
     * D2: every readiness state other than Ready denies an admission. The last step shows the current readiness, which
     * is Loading before the first step of a process. A denial names the current readiness, and a denial in Ready needs
     * an unsettled PIN operation (section 2.3). The fingerprint is not eligible for a PIN-change confirmation (D2
     * point 7): such a prompt is never admitted, and its denial needs no other reason.
     */
    private inner class RequestsFollowReadiness : Rule {
        private var readiness = Readiness.Loading
        private val settled = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> {
                    readiness = Readiness.Loading
                    settled.clear()
                }
                is Step -> readiness = event.readiness
                is Settled -> settled += event.operation
                is Admitted -> {
                    val message = "D2: admission ${event.operation} comes only in Ready"
                    assertEquals(message, Readiness.Ready, readiness)
                    val eligible = "D2 point 7: no fingerprint prompt is admitted for a PIN-change confirmation"
                    assertFalse(eligible, ineligible(event.kind, event.purpose))
                }
                is Denied -> denied(event)
                else -> Unit
            }
        }

        private fun denied(event: Denied) {
            assertEquals("D2: a denial names the current readiness", readiness, event.readiness)
            val unsettled = runningPins.any { it !in settled }
            val message = "D2: a denial in Ready waits for an unsettled PIN operation, or denies a fingerprint " +
                "prompt that is not eligible"
            val justified = event.readiness != Readiness.Ready || unsettled || ineligible(event.kind, event.purpose)
            assertTrue(message, justified)
        }

        /** Whether [kind] is not eligible for [purpose]: a fingerprint for a PIN-change confirmation. */
        private fun ineligible(kind: OperationKind, purpose: Purpose) =
            kind == OperationKind.Fingerprint && purpose.kind == PurposeKind.PinChange
    }

    /**
     * Invariant 3 rests on inactivity, so an operation becomes inactive at most once, only while it is active, and only
     * by a cause in the same action. An operation is active from its admission by the running process until it becomes
     * inactive, is accepted, or gets "storage unavailable". A cancellation follows the request to cancel that
     * operation. An invalidation follows a credential replacement (section 2.4), or, for a fingerprint prompt, the
     * admission of another operation. Without either cause, the action ends with a step outside Ready.
     *
     * Each cause also takes effect in its action. A cancel request ends the active operation that it names, a
     * credential replacement ends every active operation, and an admission ends every open fingerprint prompt. After a
     * step outside Ready, no operation stays active, except in LockedOut the PIN operation whose reservation is the
     * installed lock (D2 refinement 2). In its own lock, that operation becomes inactive only by a cancellation or a
     * credential replacement.
     */
    private inner class InactivityFollowsItsCause : Rule {
        private val fingerprintPrompts = HashSet<Int>()

        /** The active operations of the running process. */
        private val active = HashSet<Int>()
        private var cancelRequest: Int? = null
        private var credentialsReplaced = false
        private var admission: Int? = null

        /** The invalidations of the open action that only a step outside Ready explains. */
        private val awaitingStep = ArrayList<Int>()

        /** The operations that a cause in the open action ends. */
        private val ending = HashSet<Int>()

        /** The PIN operation whose reservation is the installed record, or null after an install without an owner. */
        private var lockOwner: Int? = null

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> {
                    active.clear()
                    lockOwner = null
                    clear()
                }
                is Step -> stepped(event)
                is MemoryInstalled -> lockOwner = event.owner
                is CancelRequested -> {
                    cancelRequest = event.operation
                    if (event.operation in active) ending += event.operation
                }
                is CredentialsReplaced -> {
                    credentialsReplaced = true
                    ending += active
                }
                is Admitted -> {
                    ending += active.filter { it in fingerprintPrompts }
                    admission = event.operation
                    active += event.operation
                    if (event.kind == OperationKind.Fingerprint) fingerprintPrompts += event.operation
                }
                is Accepted -> active -= event.operation
                is StorageUnavailable -> active -= event.operation
                is Cancelled -> {
                    val message = "invariant 3: the cancellation of operation ${event.operation} follows the " +
                        "request to cancel that operation"
                    assertEquals(message, cancelRequest, event.operation)
                    val cancelled = "invariant 3: the cancelled operation ${event.operation} is active"
                    assertTrue(cancelled, active.remove(event.operation))
                }
                is Invalidated -> invalidated(event.operation)
                else -> Unit
            }
        }

        override fun finish() {
            val message = "invariant 3: the action that invalidates $awaitingStep ends with its step"
            assertTrue(message, awaitingStep.isEmpty())
            val ended = "invariant 3: the action whose cause ends operations $ending closes with its step"
            assertTrue(ended, ending.isEmpty())
        }

        private fun stepped(step: Step) {
            val message = "invariant 3: the action that invalidates $awaitingStep without a credential " +
                "replacement or an admission ends outside Ready"
            assertTrue(message, awaitingStep.isEmpty() || step.readiness != Readiness.Ready)
            val disowned = lockOwner.takeIf { step.readiness == Readiness.LockedOut && it in awaitingStep }
            val ownership = "D2 refinement 2: operation $disowned is not invalidated by its own lock"
            assertTrue(ownership, disowned == null)
            val kept = ending.filter { it in active }
            assertTrue("invariant 3: operations $kept become inactive in the action of their cause", kept.isEmpty())
            if (step.readiness != Readiness.Ready) {
                val owner = lockOwner.takeIf { step.readiness == Readiness.LockedOut }
                val stayed = active.filter { it != owner }
                val outside = "invariant 3: after a step outside Ready, only the owner of the lock stays active, " +
                    "not $stayed"
                assertTrue(outside, stayed.isEmpty())
            }
            clear()
        }

        private fun invalidated(operation: Int) {
            assertTrue("invariant 3: the invalidated operation $operation is active", active.remove(operation))
            val replacedPrompt = operation in fingerprintPrompts && admission.let { it != null && it != operation }
            if (!credentialsReplaced && !replacedPrompt) awaitingStep += operation
        }

        private fun clear() {
            cancelRequest = null
            credentialsReplaced = false
            admission = null
            awaitingStep.clear()
            ending.clear()
        }
    }

    /**
     * Invariant 3: a cancelled or invalidated operation gets no session, no reset, and no event. It also gets no other
     * result, such as "storage unavailable", and no check starts for it (row 3).
     */
    private inner class InactiveOperationsGetNothing : Rule {
        private val inactive = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is Cancelled -> inactive += event.operation
                is Invalidated -> inactive += event.operation
                is VerifierEntry -> {
                    val message = "row 3: no check starts for inactive operation ${event.operation}"
                    assertFalse(message, event.operation in inactive)
                }
                else -> event.resultOperation()?.let {
                    assertFalse("invariant 3: inactive operation $it gets no result or effect", it in inactive)
                }
            }
        }
    }

    /**
     * Section 2.3: a PIN operation ends only by a modeled cause. "Storage unavailable" follows a false or failed return
     * of the reservation write of the operation, and a write that has not returned is not such a cause. An active
     * operation gets it in the action of that return (row 4 of C2 and of Option A). The check result of an inactive
     * operation is discarded in the action in which the check returns, and only such a result is discarded (row 10).
     * In addition to the conditions of invariant 2, an operation settles only after a result or after it became
     * inactive.
     */
    private inner class OperationsEndByTheirCauses : Rule {
        private val inactive = HashSet<Int>()
        private val failedReservations = HashSet<Int>()
        private val results = HashSet<Int>()

        /** The active operations whose reservation write returned false or threw in the open action. */
        private val awaitingResult = HashSet<Int>()

        /** The inactive operations whose check returned in the open action, until their result is discarded. */
        private val awaitingDiscard = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is Cancelled -> inactive += event.operation
                is Invalidated -> inactive += event.operation
                is WriteReturned -> reservationReturned(event)
                is Step -> {
                    val message = "results: the action in which the reservation write of active operations " +
                        "$awaitingResult returns false or throws gives them storage unavailable"
                    assertTrue(message, awaitingResult.isEmpty())
                    assertTrue(discardMessage(), awaitingDiscard.isEmpty())
                }
                is Accepted -> results += event.operation
                is CheckReturned -> if (event.operation in inactive) awaitingDiscard += event.operation
                is Discarded -> {
                    results += event.operation
                    val returned = awaitingDiscard.remove(event.operation)
                    val message = "results: only an inactive operation has its check result discarded"
                    assertTrue(message, event.operation in inactive)
                    val action = "results: operation ${event.operation} has its check result discarded in the " +
                        "action in which its check returned"
                    assertTrue(action, returned)
                }
                is StorageUnavailable -> {
                    results += event.operation
                    awaitingResult -= event.operation
                    val message = "results: storage unavailable for operation ${event.operation} follows a false or " +
                        "failed return of its reservation write"
                    assertTrue(message, event.operation in failedReservations)
                }
                is Settled -> {
                    val ended = event.operation in results || event.operation in inactive
                    val message = "invariant 2: operation ${event.operation} settles after a result or after it " +
                        "became inactive"
                    assertTrue(message, ended)
                }
                else -> Unit
            }
        }

        private fun reservationReturned(event: WriteReturned) {
            val operation = submissions[event.seq]?.operation ?: return
            if (event.result == true || reservations[operation]?.seq != event.seq) return
            failedReservations += operation
            if (operation !in inactive && operation !in results) awaitingResult += operation
        }

        override fun finish() {
            val message = "results: the action in which the reservation writes of $awaitingResult failed ends with " +
                "its step"
            assertTrue(message, awaitingResult.isEmpty())
            assertTrue(discardMessage(), awaitingDiscard.isEmpty())
        }

        private fun discardMessage() =
            "results: the check results of inactive operations $awaitingDiscard are discarded in the action of their " +
                "return"
    }

    /**
     * Section 2.2: a session goes only to the caller and the purpose of its admission. Under invariant 3, an operation
     * admitted under credentials that a later PIN change replaced gets no result (section 2.4). An admission carries
     * the current credential generation, and each replacement starts the next one, so no generation comes back.
     */
    private inner class ResultsKeepTheirAdmission : Rule {
        private val admissions = HashMap<Int, Admitted>()
        private var credentialGeneration = FIRST_CREDENTIAL_GENERATION

        override fun observe(event: ModelEvent) {
            when (event) {
                is Admitted -> {
                    val message = "invariant 3: operation ${event.operation} is admitted under the current credentials"
                    assertEquals(message, credentialGeneration, event.credentialGeneration)
                    admissions[event.operation] = event
                }
                is CredentialsReplaced -> {
                    val message = "invariant 3: a credential replacement starts the next credential generation"
                    assertEquals(message, credentialGeneration + 1, event.credentialGeneration)
                    credentialGeneration = event.credentialGeneration
                }
                is Accepted -> {
                    val admitted = admissions[event.operation]?.credentialGeneration
                    val message = "invariant 3: operation ${event.operation} gets a result under its own credentials"
                    assertEquals(message, credentialGeneration, admitted)
                }
                is Session -> {
                    val admitted = admissions[event.operation]
                    val message = "the session of operation ${event.operation} goes to the caller and purpose " +
                        "of its admission"
                    assertEquals(message, admitted?.caller to admitted?.purpose, event.caller to event.purpose)
                }
                else -> Unit
            }
        }
    }

    /**
     * Invariant 4: the stored count decreases only by a D1 replacement, or by the first commit of a write that was
     * submitted after an accepted correct PIN. That write is the reset, or a later write that builds on the reset in
     * memory when the reset did not persist.
     */
    private inner class StoredCountDecreasesOnlyByReset : Rule {
        private var stored: Int? = ledger.initialRecord?.count
        private val lineage = ResetLineage()

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> lineage.clear()
                is Admitted -> lineage.admitted(event)
                is Accepted -> lineage.accepted(event)
                is WriteSubmitted -> lineage.submitted(event.seq)
                is WriteCommitted -> {
                    val before = stored
                    val fromReset = lineage.commits(event.seq)
                    val allowed = submissions.getValue(event.seq).kind == MutationKind.Replacement || fromReset
                    if (before != null && event.payload.count < before) {
                        val message = "invariant 4: only a D1 replacement or a write after an accepted correct PIN " +
                            "lowers the stored count $before (write ${event.seq})"
                        assertTrue(message, allowed)
                    }
                    stored = event.payload.count
                }
                else -> Unit
            }
        }
    }

    /**
     * Invariant 5: every write of one mutation carries the same payload, and a commit stores that payload. Storage
     * keeps it until the next commit, so a record read returns the latest supplied result that no read took yet, or
     * else the stored record as Valid, or Absent before any record exists.
     */
    private inner class MutationsKeepTheirPayload : Rule {
        private val payloads = HashMap<Int, LockoutRecord>()
        private var stored: LockoutRecord? = ledger.initialRecord
        private var supplied: RecordInput? = null

        override fun observe(event: ModelEvent) {
            when (event) {
                is WriteSubmitted -> {
                    val first = payloads.getOrPut(event.mutation) { event.payload }
                    assertEquals("invariant 5: mutation ${event.mutation} keeps one payload", first, event.payload)
                }
                is WriteCommitted -> {
                    assertEquals(COMMITTED_PAYLOAD, submissions.getValue(event.seq).payload, event.payload)
                    stored = event.payload
                }
                is InputSupplied -> (event.input as? SuppliedInput.NextRead)?.let { supplied = it.input }
                is RecordRead -> {
                    val expected = supplied?.let { RecordRead(it) }
                        ?: stored?.let { RecordRead(RecordInput.Valid, it) }
                        ?: RecordRead(RecordInput.Absent)
                    assertEquals(READ_RESULT, expected, event)
                    supplied = null
                }
                else -> Unit
            }
        }
    }

    /**
     * Section 1.6: a record read runs only at startup, while the lockout input is Pending, or in the READ chain of B1,
     * while it is CannotComplete. Once a lockout input outside [READ_INPUTS] arrives, no read comes again in the
     * process, even after a supplied CannotComplete. A later read could install the stored record over a debit that
     * only memory holds.
     */
    private inner class ReadsComeAtStartupOrInTheReadChain : Rule {
        /** The first lockout input of the process outside [READ_INPUTS], or null while none arrived. */
        private var completed: RecordInput? = null

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> completed = null
                is RecordRead -> {
                    val message = "reads: a record read comes before a lockout input completes, not after $completed"
                    assertTrue(message, completed == null)
                    complete(event.input)
                }
                is InputSupplied -> (event.input as? SuppliedInput.Record)?.let { complete(it.input) }
                else -> Unit
            }
        }

        private fun complete(input: RecordInput) {
            if (completed == null && input !in READ_INPUTS) completed = input
        }
    }

    /**
     * Each provider check returns the results that the providers hold: the latest supplied ones, or else a compatible
     * format and configured credentials.
     */
    private inner class ChecksReturnProviderResults : Rule {
        private var results = ModelWorld.CONFIGURED_PROVIDERS

        override fun observe(event: ModelEvent) {
            when (event) {
                is InputSupplied -> (event.input as? SuppliedInput.ProviderResults)?.let { results = it }
                is ProvidersChecked -> {
                    val expected = ProvidersChecked(results.compatibility, results.credentials)
                    assertEquals("providers: a check returns the results that the providers hold", expected, event)
                }
                else -> Unit
            }
        }
    }

    /** Invariant 6: no wrong-PIN event and no LOCKOUT_TRIGGERED without an accepted wrong result. */
    private inner class EventsFollowAcceptedWrongResults : Rule {
        private val acceptedWrong = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is Accepted -> if (!event.correct) acceptedWrong += event.operation
                is WrongPinEvent -> assertTrue(EVENT_AFTER_WRONG_RESULT, event.operation in acceptedWrong)
                is LockoutTriggered -> assertTrue(EVENT_AFTER_WRONG_RESULT, event.operation in acceptedWrong)
                else -> Unit
            }
        }
    }

    /**
     * Constraint I5: each accepted wrong result gets exactly one wrong-PIN event in its step. The event carries its
     * operation's own count, which under C2 is the count of its reservation (D4 point 6). LOCKOUT_TRIGGERED comes in
     * the same step exactly when that count reaches the threshold.
     */
    private inner class EventsCarryTheOwnCount : Rule {
        private var awaitingEvent: Int? = null
        private var awaitingTrigger: Int? = null

        override fun observe(event: ModelEvent) {
            when (event) {
                is Accepted -> if (!event.correct) awaitingEvent = event.operation
                is WrongPinEvent -> wrongPinEvent(event)
                is LockoutTriggered -> {
                    val expected = awaitingTrigger
                    awaitingTrigger = null
                    val message = "I5: LOCKOUT_TRIGGERED of ${event.operation} follows its event at the threshold"
                    assertEquals(message, expected, event.operation)
                }
                is Step -> {
                    assertEquals("I5: the wrong-PIN event of $awaitingEvent comes in its step", null, awaitingEvent)
                    assertEquals("I5: LOCKOUT_TRIGGERED of $awaitingTrigger comes in its step", null, awaitingTrigger)
                }
                else -> Unit
            }
        }

        private fun wrongPinEvent(event: WrongPinEvent) {
            val expected = awaitingEvent
            awaitingEvent = null
            if (event.count >= Policy.THRESHOLD) awaitingTrigger = event.operation
            val operation = event.operation
            assertEquals("I5: one wrong-PIN event for the accepted wrong result of $operation", expected, operation)
            val ownCount = reservations[operation]?.payload?.count
            assertEquals("I5: the wrong-PIN event of $operation has its own count", ownCount, event.count)
        }
    }

    /**
     * Invariant 7 and constraint I6: an accepted success gets exactly one session in the acceptance step, before any
     * write returns, and an accepted correct PIN also gets exactly one reset in memory there. A session or a reset
     * without such a result, or a second one, fails, because each effect runs once for its operation (section 2.6).
     */
    private inner class EffectsComeInTheAcceptanceStep : Rule {
        private var awaitingSession: Int? = null
        private var awaitingReset: Int? = null

        override fun observe(event: ModelEvent) {
            when (event) {
                is Accepted -> accepted(event)
                is Session -> {
                    val expected = awaitingSession
                    awaitingSession = null
                    val message = "invariant 7: session ${event.operation} follows its accepted success exactly once"
                    assertEquals(message, expected, event.operation)
                }
                is ResetInMemory -> {
                    val expected = awaitingReset
                    awaitingReset = null
                    val message = "I6: the reset of ${event.operation} follows its accepted correct PIN exactly once"
                    assertEquals(message, expected, event.operation)
                }
                is WriteReturned, is Step -> {
                    val message = "invariant 7: the session of $awaitingSession comes in its step"
                    assertEquals(message, null, awaitingSession)
                    assertEquals("I6: the reset in memory of $awaitingReset comes in its step", null, awaitingReset)
                }
                else -> Unit
            }
        }

        /** A fingerprint success leaves PIN accounting unchanged, so only an accepted correct PIN awaits a reset. */
        private fun accepted(event: Accepted) {
            if (!event.correct) return
            awaitingSession = event.operation
            if (event.operation in runningPins) awaitingReset = event.operation
        }
    }

    /**
     * Invariant 8: writes run one at a time in submission order, and only the running write commits. A write returns
     * true only after its commit. The latest mutation is the mutation of the last submitted write that is not a retry.
     * A completion is current only for the latest mutation, and a completion that is no longer current changes neither
     * memory nor readiness and submits no write (section 2.5). The first write of a mutation is not a retry, and each
     * later write of it is one. A retry writes the latest mutation after a write of it returned false or threw,
     * because a newer mutation cancels the WRITE chain. A write is dropped exactly when it no longer applies as it
     * reaches the head, after the write ahead of it returned or was dropped: a retry of a mutation that is no longer
     * the latest, an expiry write after an install, or an expiry write after the first write of a D1 replacement,
     * because the record whose lock it clears is then invalid (D5 point 5).
     */
    private inner class WritesRunInOrder : Rule {
        private val queue = ArrayDeque<Int>()
        private val committed = HashSet<Int>()
        private val submittedMutations = HashSet<Int>()

        /** The mutations whose latest write returned false or threw, with no write of them submitted since. */
        private val retryable = HashSet<Int>()

        /** The mutation of the last submitted write that is not a retry, or 0 before the first one of the process. */
        private var latestMutation = 0
        private var lastStep: Step? = null
        private var notCurrent = false

        /**
         * The write that reached the head in the open action, after the write ahead of it returned or was dropped,
         * until it commits. Only such a write has not started, so only it can be dropped.
         */
        private var reachedHead: Int? = null

        /**
         * The write that reached the head in the open action, until the action submits a write or ends. A write that no
         * longer applies is dropped before then.
         */
        private var headToCheck: Int? = null

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> {
                    queue.clear()
                    retryable.clear()
                    latestMutation = 0
                    lastStep = null
                    notCurrent = false
                    reachedHead = null
                    headToCheck = null
                }
                is WriteSubmitted -> {
                    assertStaleHeadDropped()
                    assertFalse("invariant 8: a completion that is no longer current submits no write", notCurrent)
                    val resubmitted = !submittedMutations.add(event.mutation)
                    val message = "invariant 8: write ${event.seq} is a retry exactly when its mutation was " +
                        "submitted before"
                    assertEquals(message, resubmitted, event.retry)
                    if (event.retry) {
                        val failed = "invariant 8: retry ${event.seq} writes the latest mutation, after a write of " +
                            "it returned false or threw"
                        assertTrue(failed, event.mutation == latestMutation && event.mutation in retryable)
                    } else {
                        latestMutation = event.mutation
                    }
                    retryable -= event.mutation
                    queue.addLast(event.seq)
                }
                is WriteCommitted -> {
                    val again = !committed.add(event.seq)
                    assertFalse("invariant 8: write ${event.seq} commits once", again)
                    assertEquals("invariant 8: only the running write commits", queue.firstOrNull(), event.seq)
                    if (reachedHead == event.seq) reachedHead = null
                }
                is WriteReturned -> returned(event)
                is WriteDropped -> {
                    assertEquals(DROPPED_IN_ORDER, queue.removeFirstOrNull(), event.seq)
                    val message = "invariant 8: write ${event.seq} is dropped only as a stale retry or a stale " +
                        "expiry write"
                    assertTrue(message, stale(event.seq))
                    val unstarted = "invariant 8: write ${event.seq} is dropped in the action in which it reaches " +
                        "the head, before it commits"
                    assertEquals(unstarted, reachedHead, event.seq)
                    reachedHead = queue.firstOrNull()
                    headToCheck = reachedHead
                }
                is Step -> {
                    assertStaleHeadDropped()
                    reachedHead = null
                    if (notCurrent) {
                        assertEquals("invariant 8: memory does not change", lastStep?.memory, event.memory)
                        assertEquals("invariant 8: readiness does not change", lastStep?.readiness, event.readiness)
                    }
                    notCurrent = false
                    lastStep = event
                }
                else -> Unit
            }
        }

        private fun stale(seq: Int): Boolean {
            val write = submissions[seq] ?: return false
            val staleRetry = write.retry && write.mutation != latestMutation
            val staleExpiry = write.kind == MutationKind.Expiry && expiryBases[write.mutation] != revisions
            return staleRetry || staleExpiry
        }

        /** Fails when the write that reached the head in the open action no longer applies and was not dropped. */
        private fun assertStaleHeadDropped() {
            val head = headToCheck ?: return
            headToCheck = null
            assertFalse("invariant 8: stale write $head is dropped as it reaches the head", stale(head))
        }

        private fun returned(event: WriteReturned) {
            val seq = event.seq
            assertEquals("invariant 8: writes return in submission order", queue.removeFirstOrNull(), seq)
            reachedHead = queue.firstOrNull()
            headToCheck = reachedHead
            val withoutCommit = event.result == true && seq !in committed
            assertFalse("invariant 8: write $seq returns true after its commit", withoutCommit)
            val mutation = submissions.getValue(seq).mutation
            if (event.result == true) retryable -= mutation else retryable += mutation
            val current = mutation == latestMutation
            assertEquals("invariant 8: write $seq is current for the latest mutation", current, event.current)
            notCurrent = !current
        }
    }

    /**
     * Each record mutation comes from its cause, and its first write carries the record of that cause:
     * - A reservation names its PIN operation and carries the record that [reservationOf] builds from the record in
     *   memory, at the moment of the admission and under the latest boot-ID result. Row 1 and invariant 1 tie a
     *   reservation to its admission.
     * - Each reset in memory is followed right away by the reset write of its operation, and a reset write comes only
     *   there (constraint I6). The reset write carries count 0.
     * - An expiry write names no operation and comes in the action whose step first shows the expiry of the installed
     *   record, while no replacement of the process is pending. That action submits exactly one expiry write, which
     *   carries the record with its deadline cleared (section 1.8).
     * - A D1 replacement names no operation and comes in an action that ends in Replacing, while no other replacement
     *   of the process is pending. It carries count 11 and the lock of count 11 from that moment, under the latest
     *   boot-ID result of the process (section 1.7). Every Replacing step has a pending replacement.
     */
    private inner class WritesFollowTheirCauses : Rule {
        private var installed: LockoutRecord? = null

        /** The record in memory, as the last step shows it, or the record of a later install. */
        private var memory: LockoutRecord? = null
        private var expiryShown = false
        private var boot: BootId? = null
        private var previous: ModelEvent? = null

        /** The replacement mutation of the process until a write of it returns true. */
        private var pendingReplacement: Int? = null

        /** The first expiry and replacement writes of the open action, which the step that closes it checks. */
        private val awaitingStep = ArrayList<WriteSubmitted>()

        override fun observe(event: ModelEvent) {
            val before = previous
            previous = event
            if (before is ResetInMemory) assertResetWrite(before, event)
            when (event) {
                is ProcessStarted -> {
                    installed = null
                    memory = null
                    expiryShown = false
                    boot = null
                    pendingReplacement = null
                    awaitingStep.clear()
                }
                is BootIdRead -> boot = event.result
                is MemoryInstalled -> {
                    installed = event.record
                    memory = event.record
                    expiryShown = false
                }
                is WriteSubmitted -> if (!event.retry) firstWrite(event, before)
                is WriteReturned -> {
                    val mutation = submissions[event.seq]?.mutation
                    if (event.result == true && mutation == pendingReplacement) pendingReplacement = null
                }
                is Step -> {
                    memory = event.memory
                    stepped(event)
                }
                else -> Unit
            }
        }

        override fun finish() {
            val message = "writes: the action of ${awaitingStep.map { it.seq }} ends with its step"
            assertTrue(message, awaitingStep.isEmpty())
            (previous as? ResetInMemory)?.let { assertResetWrite(it, null) }
        }

        /** Fails unless the first write of the reservation of a PIN operation carries the record of [reservationOf]. */
        private fun assertReservation(write: WriteSubmitted) {
            val rule = reservationOf ?: return
            val admission = ModelClock(wallMs, elapsedMs)
            val expected = memory?.let { inMemory -> boot?.let { rule(inMemory, admission, it) } }
            val message = "writes: reservation write ${write.seq} carries the reservation of row 1"
            assertEquals(message, expected, write.payload)
        }

        /** Fails unless [next], the event after [reset], is the first reset write of the operation of [reset]. */
        private fun assertResetWrite(reset: ResetInMemory, next: ModelEvent?) {
            val write = next as? WriteSubmitted
            val resetWrite = write?.kind == MutationKind.Reset && !write.retry && write.operation == reset.operation
            val message = "writes: the reset in memory of operation ${reset.operation} is followed by its reset write"
            assertTrue(message, resetWrite)
        }

        private fun firstWrite(write: WriteSubmitted, before: ModelEvent?) {
            val seq = write.seq
            when (write.kind) {
                MutationKind.Reservation -> {
                    assertTrue("writes: reservation $seq names its PIN operation", write.operation != null)
                    assertReservation(write)
                }
                MutationKind.Reset -> {
                    val message = "writes: reset write $seq comes right after the reset in memory of its operation"
                    assertEquals(message, write.operation?.let { ResetInMemory(it) }, before)
                    assertEquals("writes: reset write $seq carries count 0", LockoutRecord(0), write.payload)
                }
                MutationKind.Expiry -> {
                    assertEquals("writes: expiry write $seq names no operation", null, write.operation)
                    val pending = "writes: expiry write $seq comes while no replacement is pending"
                    assertEquals(pending, null, pendingReplacement)
                    awaitingStep += write
                }
                MutationKind.Replacement -> {
                    assertEquals("writes: replacement write $seq names no operation", null, write.operation)
                    val message = "writes: replacement write $seq comes while no other replacement is pending"
                    assertEquals(message, null, pendingReplacement)
                    pendingReplacement = write.mutation
                    awaitingStep += write
                }
            }
        }

        private fun stepped(step: Step) {
            val cleared = installed?.takeIf { it.deadline != null }?.copy(deadline = null)
            val firstExpiry = !expiryShown && cleared != null && step.memory == cleared
            val (expiries, replacements) = awaitingStep.partition { it.kind == MutationKind.Expiry }
            expiries.forEach { write ->
                val message = "writes: expiry write ${write.seq} carries the installed record with its deadline cleared"
                assertEquals(message, cleared, write.payload)
                assertTrue("writes: the step of expiry write ${write.seq} first shows the expiry", firstExpiry)
            }
            val writes = expiries.map { it.seq }
            assertTrue("writes: one expiry gives at most one expiry write, not writes $writes", writes.size <= 1)
            val message = "writes: the action whose step first shows the expiry submits its expiry write"
            assertTrue(message, !firstExpiry || writes.isNotEmpty())
            replacements.forEach { replacementStepped(it, step) }
            val pending = "writes: a Replacing step has a pending D1 replacement write (section 1.7)"
            assertTrue(pending, step.readiness != Readiness.Replacing || pendingReplacement != null)
            awaitingStep.clear()
            if (firstExpiry) expiryShown = true
        }

        private fun replacementStepped(write: WriteSubmitted, step: Step) {
            val seq = write.seq
            val readiness = "writes: the action of replacement write $seq ends in Replacing"
            assertEquals(readiness, Readiness.Replacing, step.readiness)
            val expected = boot?.let { LockoutRecord(Policy.CAP, Policy.deadline(Policy.CAP, wallMs, elapsedMs, it)) }
            val message = "writes: replacement write $seq carries count 11 and the lock of count 11 from its " +
                "action, under the latest boot-ID result"
            assertEquals(message, expected, write.payload)
        }
    }

    /**
     * Invariant 9: at the end of each step, no PIN operation of the running process stays unsettled once its debit is
     * acknowledged and its started check returned.
     */
    private inner class AcknowledgedOperationsSettle : Rule {
        private val settled = HashSet<Int>()
        private val started = HashSet<Int>()
        private val returned = HashSet<Int>()

        override fun observe(event: ModelEvent) {
            when (event) {
                is Settled -> settled += event.operation
                is VerifierEntry -> started += event.operation
                is CheckReturned -> returned += event.operation
                is Step -> runningPins.filterNot { it in settled }.forEach(::assertSettled)
                else -> Unit
            }
        }

        private fun assertSettled(operation: Int) {
            val checkDone = operation !in started || operation in returned
            val message = "invariant 9: at the end of a step, operation $operation is settled when its debit is " +
                "acknowledged and its started check, if any, has returned"
            assertFalse(message, debitAcknowledged(operation) && checkDone)
        }
    }

    /**
     * Memory changes only by an install. An install without an owner comes right after its cause in the shared process,
     * and each cause installs:
     * - a valid record read installs the record that it read;
     * - an accepted correct PIN installs count 0 right before its reset in memory (constraint I6);
     * - a replacement write that returns true installs its payload;
     * - an expiry write that returns true installs its payload when it is current and no install came after its
     *   submission (section 1.8).
     *
     * An install with an owner installs the reservation of a PIN operation of the running process. It comes right after
     * the first return of the reservation write, and that return causes it when the return is current and the record
     * did not become invalid during the operation (rows 2 to 4, section 2.5). Each step shows the last installed
     * record, or that record with its deadline cleared once a step showed its expiry, and no record before the first
     * install of the process.
     */
    private inner class MemoryFollowsInstalls : Rule {
        private var installed: LockoutRecord? = null
        private var expiryShown = false

        /** The settled PIN operations of the running process. */
        private val settled = HashSet<Int>()

        /**
         * The PIN operations of the running process that were unsettled at the end of an action with an invalid record,
         * even where an earlier row of section 1.4 hid Replacing.
         */
        private val replaced = HashSet<Int>()

        /** The install that the previous event causes. */
        private var caused: MemoryInstalled? = null

        /** The previous event was an install of count 0 without another cause, so the next one is its reset. */
        private var resetInstall = false
        private var previous: ModelEvent? = null

        override fun observe(event: ModelEvent) {
            val required = caused
            val awaitsReset = resetInstall
            val before = previous
            caused = null
            resetInstall = false
            previous = event
            observeMemory(event, required, before)
            required?.let { assertEquals(CAUSED_INSTALL, it, event) }
            assertTrue(RESET_INSTALL, !awaitsReset || event is ResetInMemory)
        }

        /** Updates the installed record from [event], and checks each install and each step against it. */
        private fun observeMemory(event: ModelEvent, required: MemoryInstalled?, before: ModelEvent?) {
            when (event) {
                is ProcessStarted -> {
                    installed = null
                    expiryShown = false
                    settled.clear()
                    replaced.clear()
                }
                is RecordRead -> if (event.input == RecordInput.Valid) caused = event.record?.let { installOf(it) }
                is WriteReturned -> caused = installAfter(event)
                is MemoryInstalled -> install(event, required)
                is ResetInMemory -> assertEquals(RESET_INSTALL, installOf(LockoutRecord(0)), before)
                is Settled -> settled += event.operation
                is Step -> {
                    if (residualRule.recordInvalid()) replaced += runningPins - settled
                    stepped(event)
                }
                else -> Unit
            }
        }

        private fun installOf(record: LockoutRecord) = MemoryInstalled(record, owner = null)

        /** The install that a write completion causes, or null for none. */
        private fun installAfter(event: WriteReturned): MemoryInstalled? {
            val write = submissions[event.seq] ?: return null
            val owner = write.operation?.takeIf { reservations[it]?.seq == event.seq && it in runningPins }
            if (owner != null) {
                return MemoryInstalled(write.payload, owner).takeIf { event.current && owner !in replaced }
            }
            val replacement = write.kind == MutationKind.Replacement
            val expired = write.kind == MutationKind.Expiry && event.current && expiryBases[write.mutation] == revisions
            return installOf(write.payload).takeIf { event.result == true && (replacement || expired) }
        }

        private fun install(event: MemoryInstalled, required: MemoryInstalled?) {
            val owner = event.owner
            val uncaused = owner == null && required == null
            installed = event.record
            expiryShown = false
            resetInstall = uncaused
            if (uncaused) {
                assertEquals("memory: an install without an owner has a cause", LockoutRecord(0), event.record)
            }
            if (owner != null) {
                val message = "memory: the install of operation $owner comes from the first return of its " +
                    "reservation write"
                assertEquals(message, required, event)
            }
        }

        private fun stepped(step: Step) {
            val record = installed
            val cleared = record?.copy(deadline = null)
            val shown = if (expiryShown) step.memory == cleared else step.memory == record || step.memory == cleared
            if (record?.deadline != null && step.memory?.deadline == null) expiryShown = true
            assertTrue("memory: each step shows the last installed record", shown)
        }
    }

    /**
     * The elapsed realtime, in which D5 measures deadlines, counts from the kernel start and is never negative.
     * Within one kernel boot it does not move backwards, and a kernel reboot starts it again at zero.
     */
    private inner class ElapsedTimeMovesForward : Rule {
        private var last = Long.MIN_VALUE

        override fun observe(event: ModelEvent) {
            assertTrue("D5: the elapsed realtime is not negative", elapsedMs >= 0L)
            if (event is KernelRebooted) {
                assertEquals("D5: a kernel reboot starts the elapsed realtime again at zero", 0L, elapsedMs)
            } else {
                assertTrue("D5: the elapsed realtime does not move backwards within a boot", elapsedMs >= last)
            }
            last = elapsedMs
        }
    }

    /**
     * D5 points 4 and 8: a known boot-ID result stays fixed for the rest of its process, and it is the boot ID of the
     * current kernel boot. A kernel reboot gives that ID. Before the first reboot, the first known result gives it.
     */
    private inner class BootIdsStayFixed : Rule {
        private var kernelBoot: BootId.Known? = null
        private var known = false

        override fun observe(event: ModelEvent) {
            when (event) {
                is ProcessStarted -> known = false
                is KernelRebooted -> kernelBoot = event.bootId
                is BootIdRead -> {
                    val wasKnown = known
                    val current = kernelBoot
                    val result = event.result as? BootId.Known
                    if (result != null) {
                        known = true
                        if (current == null) kernelBoot = result
                    }
                    assertFalse("D5: a known boot ID stays fixed for the rest of the process", wasKnown)
                    val message = "D5: a known boot ID is the boot ID of the current kernel boot"
                    assertTrue(message, result == null || current == null || result == current)
                }
                else -> Unit
            }
        }
    }

    /**
     * Section 2.3: each residual follows from the other events of the ledger, never from a residual event.
     * - Right before its ProcessDied, each death records exactly the residuals of its process, with the amounts that
     *   the ledger shows, in this order:
     *   1. A replacement that never committed.
     *   2. A storage blockage. It permits any number of verifier entries, and no capacity or lock time.
     *   3. A provider check that could not complete. It permits the same as a storage blockage.
     *   4. The debit and the lock time that only memory held, as the memory owner, the stored record, and the last
     *      step show them.
     *   5. Without a storage blockage, one verifier entry for each check that had not returned.
     * - A process that a restart started, when the dead process had neither a known boot ID nor earlier-boot proof and
     *   no kernel reboot came between, decides R-007/10 once: at its first known boot-ID result with a record in
     *   memory, or at the record read that installs a record after a known result. It records an earlier admission
     *   right after that event exactly when the event removed lock time. The residual permits one verifier entry and
     *   that lock time, which the installed record and its lock ends at the steps before and after the event show,
     *   even while an input denies. It counts as removed inside the generation only after the process showed a step
     *   with a lock end, because D3 measures a restart up to that step.
     *
     * Earlier-boot proof follows D5 point 4: a step takes it when rule d applies to the installed record, its expiry is
     * not observed, the record is valid, and u < S. Each install clears it, and so does an acknowledged expiry write
     * that no install or D1 replacement followed, even one that is no longer current. A known boot ID that matches the
     * deadline of a read record with u < S, or that contradicts proof, makes the record invalid (D5 point 8) until a
     * replacement write returns true.
     *
     * The residual amounts and the D3 measures rest on the steps. Each step shows the readiness that the ledger gives,
     * the first row of section 1.4 that matches the compatibility and credentials (Pending when a process starts, until
     * a provider check or a supplied input sets them), the record input, the boot ID, and the validity of the record.
     * Each step shows the remaining time of the installed record under D5 point 4, and the amounts of its readiness:
     * - Ready and LockedOut: the lock end at the elapsed time plus the remaining time, and the count in memory. A step
     *   shows an expiry only in Ready, and a Ready step shows the record in memory without a deadline (section 1.8).
     * - Replacing: the lock end of the pending replacement record, and count 11.
     * - Every other readiness: neither a lock end nor a count.
     */
    private inner class ResidualsFollowTheirCauses : Rule {
        private var stored: LockoutRecord? = ledger.initialRecord
        private var deaths = 0
        private var process = ProcessTrack(inheritsUnknownBoot = false)

        /** The last death left neither a known boot ID nor proof, and no kernel reboot came since. */
        private var unknownBootAtDeath = false

        /** The residuals recorded since the last other event. The next event must be their ProcessDied. */
        private val deathResiduals = ArrayList<ResidualRecorded>()

        /** The R-007/10 decision that the previous event made. Its residual comes right after that event. */
        private var decided: Decision? = null

        /** The R-007/10 decision that the next step completes. */
        private var earlierCheck: Decision? = null
        private var earlierRecorded: ResidualRecorded? = null

        /** The previous event was a valid record read, so the next install is its record. */
        private var validRead = false

        override fun observe(event: ModelEvent) {
            val decision = decided
            val afterRead = validRead
            decided = null
            validRead = event is RecordRead && event.input == RecordInput.Valid
            val stray = event !is ResidualRecorded && event !is ProcessDied && deathResiduals.isNotEmpty()
            if (stray) deathResiduals.clear()
            try {
                handle(event, decision, afterRead)
            } finally {
                process.observe(event, afterRead)
            }
            assertFalse(DEATH_RESIDUALS_LAST, stray)
        }

        override fun finish() = assertTrue(DEATH_RESIDUALS_LAST, deathResiduals.isEmpty())

        /** Whether the record of the running process is invalid: Absent, Invalid, or invalid under D5 point 8. */
        fun recordInvalid(): Boolean = process.invalid()

        private fun handle(event: ModelEvent, decision: Decision?, afterRead: Boolean) {
            when (event) {
                is ResidualRecorded -> recorded(event, decision)
                is ProcessDied -> died()
                is ProcessStarted -> {
                    process = ProcessTrack(inheritsUnknownBoot = unknownBootAtDeath)
                    unknownBootAtDeath = false
                }
                is KernelRebooted -> unknownBootAtDeath = false
                is BootIdRead -> (event.result as? BootId.Known)?.let { known ->
                    val endBefore = process.lastRecordLockEnd.takeIf { process.boot != null }
                    val inside = endBefore != null && process.trustedStepShown
                    decide(Decision(known, endBefore, inside, process.installed, elapsedMs))
                }
                is MemoryInstalled -> (process.boot as? BootId.Known)?.takeIf { afterRead }?.let { known ->
                    decide(Decision(known, endBefore = null, insideGeneration = false, event.record, elapsedMs))
                }
                is Step -> stepped(event)
                is WriteCommitted -> stored = event.payload
                else -> Unit
            }
        }

        /** Decides R-007/10 once per process, at the first known boot ID with a record in memory. */
        private fun decide(decision: Decision) {
            if (!process.inheritsUnknownBoot || process.earlierDecided || decision.installed == null) return
            process.earlierDecided = true
            decided = decision
            earlierCheck = decision
        }

        private fun stepped(step: Step) {
            val before = earlierCheck
            val recorded = earlierRecorded
            earlierCheck = null
            earlierRecorded = null
            assertAmounts(step)
            val recordLockEnd = process.recordLockEnd()
            if (before != null) {
                assertEquals(EARLIER_ADMISSION, expectedEarlierAdmission(before, recordLockEnd), recorded)
            }
            process.lastRecordLockEnd = recordLockEnd
            if (step.lockEnd != null) process.trustedStepShown = true
        }

        /** The readiness, the remaining time, the lock end, and the count that [step] shows. */
        private fun assertAmounts(step: Step) {
            val remaining = process.remaining()
            val readiness = process.readiness(remaining)
            val (lockEnd, count) = when (readiness) {
                Readiness.Ready, Readiness.LockedOut -> elapsedMs + remaining to step.memory?.count
                Readiness.Replacing -> process.replacementEnd to Policy.CAP
                else -> null to null
            }
            assertEquals(STEP_READINESS, readiness, step.readiness)
            assertEquals(STEP_REMAINING, remaining, step.remainingMs)
            assertEquals(STEP_LOCK_END, lockEnd, step.lockEnd)
            assertEquals(STEP_COUNT, count, step.enforcedCount)
            assertTrue(STEP_EXPIRY, !process.showsExpiry(step) || readiness == Readiness.Ready)
            assertTrue(STEP_CLEARED, readiness != Readiness.Ready || step.memory?.deadline == null)
        }

        private fun recorded(event: ResidualRecorded, decision: Decision?) {
            if (event.occurrence.residual != Residual.EarlierAdmission) {
                deathResiduals += event
                return
            }
            assertTrue(EARLIER_CAUSE, decision != null && decision === earlierCheck)
            earlierRecorded = event
        }

        private fun died() {
            deaths++
            val recorded = deathResiduals.toList()
            deathResiduals.clear()
            unknownBootAtDeath = process.boot !is BootId.Known && !process.proof
            assertEquals(DEATH_RESIDUALS, process.losses(deaths).map { ResidualRecorded(it) }, recorded)
        }

        /**
         * The earlier admission that the decision [before] and the lock end [endAfter] of the installed record at the
         * step after it show, or null for none: the lock time that the decision removed from the installed record,
         * whose deadline does not have the known boot ID.
         */
        private fun expectedEarlierAdmission(before: Decision, endAfter: Long?): ResidualRecorded? {
            val record = before.installed
            val deadline = record?.deadline?.takeIf { it.bootId != before.result }
            if (record == null || deadline == null || endAfter == null) return null
            val endBefore = before.endBefore
            val ruleD = Policy.remaining(record.count, deadline, BootId.Unknown, before.elapsedMs, proof = false)
            val excess = maxOf(0L, (endBefore ?: (before.elapsedMs + ruleD)) - endAfter)
            val occurrence = ResidualOccurrence(Residual.EarlierAdmission, deaths, entries = 1, delayMs = excess)
            return ResidualRecorded(occurrence, before.insideGeneration).takeIf { excess > 0L }
        }

        /** What the ledger shows of the running process: the state that its death can leave as residuals. */
        private inner class ProcessTrack(val inheritsUnknownBoot: Boolean) {
            var boot: BootId? = null

            /** The lock end that the valid installed record gave at the last step ([recordLockEnd]). */
            var lastRecordLockEnd: Long? = null

            /** The process showed a step with a lock end: the first trusted step, up to which D3 measures a restart. */
            var trustedStepShown = false
            var installed: LockoutRecord? = null
            var proof = false

            /** R-007/10 was decided for this process. */
            var earlierDecided = false
            private var owner: Int? = null
            private var expiryObserved = false
            private var recordInput = RecordInput.Pending
                set(value) {
                    field = value
                    if (value !in READ_INPUTS) recordCompleted = true
                }

            /** A lockout input outside [READ_INPUTS] arrived, so no read or READ chain of B1 remains (section 1.6). */
            private var recordCompleted = false
            private var compatibility = Compatibility.Pending
            private var credentials = Credentials.Pending

            /** Whether the two provider inputs come from a provider check, not from a supplied classification. */
            private var inputsChecked = false

            /** D5 point 8 made the read record invalid. */
            private var foundInvalid = false
            private val pins = LinkedHashMap<Int, PinTrack>()
            private var replacement: Int? = null
            private var replacementPayload: LockoutRecord? = null
            private val committed = HashSet<Int>()

            /** The elapsed end of the lock of the pending replacement record, which Replacing enforces. */
            val replacementEnd: Long? get() = replacementPayload?.deadline?.elapsedUntil

            /**
             * The remaining time of the installed record under D5 point 4, with the proof that a step at this time
             * takes. An observed expiry or an invalid record leaves no remaining time.
             */
            fun remaining(): Long {
                val record = installed?.takeUnless { expiryObserved || invalid() }
                val deadline = record?.deadline
                val current = boot
                if (record == null || deadline == null || current == null) return 0L
                return Policy.remaining(record.count, deadline, current, elapsedMs, proof || takesProof())
            }

            /**
             * The lock end that the valid installed record gives under D5 point 4, even while an input denies, as the
             * process measures R-007/10. Null without a valid installed record or a boot-ID result.
             */
            fun recordLockEnd(): Long? =
                if (installed == null || boot == null || invalid()) null else elapsedMs + remaining()

            /** The first row of section 1.4 that matches, with [remaining] as the remaining time of the record. */
            fun readiness(remaining: Long): Readiness = inputReadiness() ?: when {
                recordInput == RecordInput.Pending -> Readiness.Loading
                recordInput == RecordInput.CannotComplete -> Readiness.Unavailable
                boot == null -> Readiness.Loading
                invalid() -> Readiness.Replacing
                remaining > 0L -> Readiness.LockedOut
                else -> Readiness.Ready
            }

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

            /** Whether [step] is the first step that shows the deadline of the installed record cleared. */
            fun showsExpiry(step: Step): Boolean =
                !expiryObserved && installed?.deadline != null && step.memory?.deadline == null

            /** [afterRead]: the previous event was a valid record read. */
            fun observe(event: ModelEvent, afterRead: Boolean) {
                observeStorage(event)
                observeMemory(event, afterRead)
                observeOperations(event)
            }

            /**
             * The installed record, its owner, its observed expiry, and earlier-boot proof (D5 point 4). The record of
             * a valid read is checked against the boot ID (D5 point 8). An acknowledged expiry write that no install
             * or D1 replacement followed clears the deadline of the installed record and the proof, even when it is no
             * longer current: storage then holds the record without that deadline.
             */
            private fun observeMemory(event: ModelEvent, afterRead: Boolean) {
                when (event) {
                    is MemoryInstalled -> {
                        installed = event.record
                        owner = event.owner
                        proof = false
                        expiryObserved = false
                        if (afterRead) validateAgainstBoot()
                    }
                    is WriteReturned -> if (clearsInstalledDeadline(event)) {
                        installed = installed?.copy(deadline = null)
                        proof = false
                    }
                    is Step -> {
                        if (takesProof()) proof = true
                        if (showsExpiry(event)) expiryObserved = true
                    }
                    else -> Unit
                }
            }

            /**
             * Whether [event] acknowledges an expiry write that no install or D1 replacement followed (section 1.8).
             */
            private fun clearsInstalledDeadline(event: WriteReturned): Boolean {
                val write = submissions[event.seq]?.takeIf { it.kind == MutationKind.Expiry } ?: return false
                return event.result == true && expiryBases[write.mutation] == revisions
            }

            /** Whether a step now queries the remaining time of the installed record under rule d with u < S. */
            private fun takesProof(): Boolean {
                val record = installed?.takeUnless { expiryObserved || invalid() }
                val deadline = record?.deadline
                val current = boot
                if (record == null || deadline == null || current == null) return false
                val ruleD = deadline.bootId !is BootId.Known || current !is BootId.Known
                return ruleD && Policy.startsAfter(record.count, deadline, elapsedMs)
            }

            /** Memory enforces no lock: the record input is Absent or Invalid, or D5 point 8 invalidated the record. */
            fun invalid(): Boolean =
                recordInput == RecordInput.Absent || recordInput == RecordInput.Invalid || foundInvalid

            /** D5 point 8: a known boot ID that matches the deadline of the valid record, with u < S or with proof. */
            private fun validateAgainstBoot() {
                val record = installed?.takeIf { recordInput == RecordInput.Valid } ?: return
                val deadline = record.deadline?.takeIf { it.bootId is BootId.Known && it.bootId == boot } ?: return
                if (Policy.startsAfter(record.count, deadline, elapsedMs) || proof) foundInvalid = true
            }

            /**
             * The inputs, the boot ID, and the replacement write of the process. The acknowledged replacement record
             * is a valid record input (section 1.7).
             */
            private fun observeStorage(event: ModelEvent) {
                when (event) {
                    is RecordRead -> recordInput = event.input
                    is ProvidersChecked -> {
                        compatibility = event.compatibility
                        credentials = event.credentials
                        inputsChecked = true
                    }
                    is InputSupplied -> supplied(event.input)
                    is BootIdRead -> {
                        boot = event.result
                        validateAgainstBoot()
                    }
                    is WriteSubmitted -> if (event.kind == MutationKind.Replacement) {
                        replacement = event.mutation
                        replacementPayload = event.payload
                    }
                    is WriteCommitted -> committed += submissions.getValue(event.seq).mutation
                    is WriteReturned -> {
                        val acknowledged = event.result == true && submissions[event.seq]?.mutation == replacement
                        if (acknowledged) {
                            replacement = null
                            replacementPayload = null
                            recordInput = RecordInput.Valid
                            foundInvalid = false
                        }
                    }
                    else -> Unit
                }
            }

            private fun supplied(input: SuppliedInput) {
                when (input) {
                    is SuppliedInput.Record -> recordInput = input.input
                    is SuppliedInput.Inputs -> {
                        compatibility = input.compatibility
                        credentials = input.credentials
                        inputsChecked = false
                    }
                    is SuppliedInput.NextRead, is SuppliedInput.ProviderResults -> Unit
                }
            }

            /**
             * The PIN operations of the process. An invalid record suppresses every unsettled one, even while an
             * earlier row of section 1.4 hides Replacing.
             */
            private fun observeOperations(event: ModelEvent) {
                when (event) {
                    is Admitted -> if (event.kind == OperationKind.Pin) pins[event.operation] = PinTrack()
                    is VerifierEntry -> pins[event.operation]?.checkStarted = true
                    is CheckReturned -> pins[event.operation]?.checkReturned = true
                    is Settled -> pins[event.operation]?.settled = true
                    is Step -> if (invalid()) {
                        pins.values.filterNot { it.settled }.forEach { it.replaced = true }
                    }
                    else -> Unit
                }
            }

            /** The residuals that the death of this process leaves, as restart [restart]. */
            fun losses(restart: Int): List<ResidualOccurrence> = buildList {
                val pending = replacement
                if (pending != null && pending !in committed) add(ResidualOccurrence(Residual.LostReplacement, restart))
                val blocked = storageBlocked()
                if (blocked) add(ResidualOccurrence(Residual.StorageBlockage, restart, entries = null))
                if (providerFault()) add(ResidualOccurrence(Residual.ProviderRecovery, restart, entries = null))
                lostDebit(restart)?.let(::add)
                val unfinished = pins.values.count { it.checkStarted && !it.checkReturned }
                if (unfinished > 0 && !blocked) {
                    add(ResidualOccurrence(Residual.UnfinishedCheck, restart, entries = unfinished))
                }
            }

            /**
             * Storage keeps authentication closed: the record read is pending or its READ chain runs, a debit is not
             * acknowledged, or a committed replacement waits for its acknowledgement. The debit of a suppressed
             * operation blocks nothing. A supplied CannotComplete after a completed lockout input starts no READ chain,
             * so it blocks nothing either.
             */
            private fun storageBlocked(): Boolean {
                val pending = replacement
                val unconfirmed = pins.any { (id, pin) ->
                    !pin.settled && !pin.replaced && id in reservations && !debitAcknowledged(id)
                }
                val committedReplacement = pending != null && pending in committed
                return !recordCompleted || unconfirmed || committedReplacement
            }

            /**
             * A compatibility check or a credential classification of the providers could not complete. A supplied
             * classification is not a provider fault.
             */
            private fun providerFault(): Boolean = inputsChecked &&
                (compatibility == Compatibility.CannotComplete || credentials == Credentials.CannotComplete)

            /**
             * The debit of the unconfirmed PIN operation that owns the record in memory, with the count above the
             * stored count and the lock time beyond the stored lock, which D5 point 4 gives under the boot ID of the
             * process.
             */
            private fun lostDebit(restart: Int): ResidualOccurrence? {
                val debit = owner?.takeIf { it in pins && !debitAcknowledged(it) }
                    ?.let { id -> reservations[id]?.payload }
                    ?: return null
                val capacity = maxOf(0, debit.count - (stored?.count ?: 0))
                val current = boot ?: BootId.Unknown
                val storedRemaining = stored?.let { record ->
                    record.deadline?.let { Policy.remaining(record.count, it, current, elapsedMs, proof = false) }
                } ?: 0L
                val delay = maxOf(0L, remaining() - storedRemaining)
                val occurrence = ResidualOccurrence(
                    Residual.MemoryOnlyDebit,
                    restart,
                    entries = 1,
                    capacity = capacity,
                    delayMs = delay,
                )
                return occurrence.takeIf { capacity > 0 || delay > 0L }
            }
        }
    }

    private companion object {
        const val IDENTITY = "operation identity"
        const val CONSUMED_ONCE = "invariant 2: each result is consumed once"
        const val COMMITTED_PAYLOAD = "invariant 5: a commit stores its submitted payload"
        const val READ_RESULT = "invariant 5: a record read returns the supplied result or the stored record"
        const val EVENT_AFTER_WRONG_RESULT = "invariant 6: the event follows an accepted wrong result"
        const val DROPPED_IN_ORDER = "invariant 8: a dropped write is the next queued write"
        const val DEATH_RESIDUALS = "residuals: a death records the residuals that the ledger shows, with their amounts"
        const val DEATH_RESIDUALS_LAST = "residuals: the residuals of a death come right before its ProcessDied"
        const val EARLIER_CAUSE =
            "residuals: an earlier admission follows the R-007/10 decision of its process, after a death with no proof"
        const val EARLIER_ADMISSION =
            "residuals: an R-007/10 decision records the earlier admission that the steps around it show"
        const val CAUSED_INSTALL =
            "memory: the install that a read or a write completion causes comes right after it"
        const val RESET_INSTALL =
            "memory: a reset in memory and its install of count 0 come one right after the other"
        const val STEP_READINESS = "steps: each step shows the readiness that the ledger gives (section 1.4)"
        const val STEP_REMAINING = "steps: each step shows the remaining time of the installed record (D5)"
        const val STEP_LOCK_END = "steps: each step shows the lock end of its readiness"
        const val STEP_COUNT = "steps: each step shows the count of its readiness"
        const val STEP_EXPIRY = "steps: a step shows an expiry only in Ready"
        const val STEP_CLEARED = "steps: a Ready step shows the record in memory without a deadline (section 1.8)"
    }
}

/** What the ledger shows of one PIN operation of the running process (section 2.3). */
private class PinTrack {
    var settled = false
    var replaced = false
    var checkStarted = false
    var checkReturned = false
}

/**
 * An R-007/10 decision: the known boot ID, the lock end that the installed record gave at the last step when an
 * earlier boot-ID result of the process came before it, whether its removal counts inside the generation, and the
 * record in memory when it was made.
 */
private data class Decision(
    val result: BootId.Known,
    val endBefore: Long?,
    val insideGeneration: Boolean,
    val installed: LockoutRecord?,
    val elapsedMs: Long,
)

/** The writes of one process that can carry the reset of an accepted correct PIN to storage (invariant 4). */
private class ResetLineage {
    private val pins = mutableSetOf<Int>()
    private val writes = mutableSetOf<Int>()
    private var pending = false

    fun clear() {
        pending = false
        writes.clear()
    }

    fun admitted(event: Admitted) {
        if (event.kind == OperationKind.Pin) pins += event.operation
    }

    /** A fingerprint success leaves PIN accounting unchanged, so only an accepted correct PIN starts a lineage. */
    fun accepted(event: Accepted) {
        if (event.correct && event.operation in pins) {
            clear()
            pending = true
        }
    }

    fun submitted(seq: Int) {
        if (pending) writes += seq
    }

    /** Whether the commit of write [seq] carries the reset. The first such commit ends the lineage. */
    fun commits(seq: Int): Boolean = (seq in writes).also { carriesReset -> if (carriesReset) clear() }
}

/**
 * The reservation that row 1 builds for an admitted PIN operation from the record in memory, at the moment of the
 * admission, and under the latest boot-ID result.
 */
typealias ReservationRule = (inMemory: LockoutRecord, admission: ModelClock, boot: BootId) -> LockoutRecord

/**
 * Row 1 of C2: the count plus one, up to the cap. At or above the threshold, the record holds the lock of the new
 * count, anchored at the admission (D5 point 3).
 */
fun c2Reservation(inMemory: LockoutRecord, admission: ModelClock, boot: BootId): LockoutRecord {
    val count = minOf(inMemory.count + 1, Policy.CAP)
    return LockoutRecord(count, Policy.deadline(count, admission.wallMs, admission.elapsedMs, boot))
}

/**
 * Section 3.3: a write submitted at or after the reservation, with at least the reserved count, holds the C2 debit.
 * The checker requires sequence numbers to rise in submission order, so comparing them compares the submissions.
 */
fun c2HoldsDebit(reservation: WriteSubmitted, acknowledged: WriteSubmitted): Boolean =
    acknowledged.seq >= reservation.seq && acknowledged.payload.count >= reservation.payload.count
