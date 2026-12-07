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
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * The invariant checker fails a run when a rule is broken. Most cases break one rule and expect the checker to stop
 * the run at the step that breaks it, with a failure that names the rule. A rule of the C2 design is broken in a
 * variant of the design. A rule that the shared process enforces is broken in a ledger that the case writes. Other
 * cases show runs that the checker passes, and calls that the model or the design context refuses.
 */
@Suppress("LargeClass") // one test suite of one checker: each case tests one of its rules or a guard of the model
class InvariantCheckerTest {

    @Test
    fun `invariant 1 - a check after a failed reservation write fails the run`() {
        val process = ModelWorld(C0) { checkAfterFailedWrite() }.start()
        process.admitPin()
        assertRunFails("invariant 1") { process.completeWrite(WriteEnd.ReturnFalse) }
    }

    @Test
    fun `invariant 1 - a second check for one operation fails the run`() {
        val events = confirmedReservation() + VerifierEntry(1) + VerifierEntry(1)
        assertRunFails("invariant 1") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 1 - a check after an acknowledged first write that is not a reservation fails the run`() {
        val reset = WriteSubmitted(1, 1, MutationKind.Reset, C0, 1, retry = false)
        val events = admitted() + reset + WriteCommitted(1, C0) + WriteReturned(1, result = true, current = true) +
            VerifierEntry(1)
        assertRunFails("invariant 1") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 1 - a check in a later process for an operation of an earlier process fails the run`() {
        val events = confirmedReservation() + laterProcess() + VerifierEntry(1)
        assertRunFails("invariant 1") { checkerOf(events).check() }
    }

    @Test
    fun `operation identity - an unmatched check return, or a write or result outside its process, fails the run`() {
        val start = started(C0)
        val fingerprint = start + Admitted(2, OperationKind.Fingerprint)
        val unfinished = ResidualOccurrence(Residual.UnfinishedCheck, 1, entries = 1)
        val ledgers = listOf(
            start + reservation(),
            confirmedReservation() + CheckReturned(1, correct = false),
            checkRunning() + CheckReturned(1, correct = false) + CheckReturned(1, correct = false),
            checkRunning() + laterProcess(unfinished) + CheckReturned(1, correct = true),
            fingerprint + ProcessDied + start + Accepted(2, correct = true),
        )
        ledgers.forEach { events -> assertRunFails("operation identity") { checkerOf(events).check() } }
    }

    @Test
    fun `invariant 2 - a settlement before storage acknowledges the debit fails the run`() {
        val endedLock = LockoutRecord(5, Deadline(ModelClock.W0, ModelClock.E0, KNOWN))
        val process = ModelWorld(endedLock) { confirmOnEveryWrite() }.start()
        process.admitPin()
        // The expiry write of the ended lock runs before the reservation write.
        assertRunFails("invariant 2") { process.completeWrite(WriteEnd.ReturnTrue) }
    }

    @Test
    fun `invariant 2 - a settlement while the check runs fails the run`() {
        val events = confirmedReservation() + VerifierEntry(1) + Settled(1) + Step(Readiness.Ready, ONE, 0L)
        assertRunFails("invariant 2") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 2 - an admission while a PIN operation is unsettled fails the run`() {
        OperationKind.entries.forEach { kind ->
            val events = confirmedReservation() + Admitted(2, kind)
            assertRunFails("invariant 2") { checkerOf(events).check() }
        }
    }

    @Test
    fun `invariant 2 - a result consumed twice fails the run`() {
        val returned = confirmedReservation() + VerifierEntry(1) + CheckReturned(1, false)
        listOf(Accepted(1, correct = false), Discarded(1)).forEach { second ->
            val events = returned + Accepted(1, correct = false) + second
            assertRunFails("invariant 2") { checkerOf(events).check() }
        }
    }

    @Test
    fun `invariant 5 - a write that changes the payload of its mutation fails the run`() {
        val retry = WriteSubmitted(2, 1, MutationKind.Reservation, LockoutRecord(2), 1, retry = true)
        assertRunFails("invariant 5") { checkerOf(admitted() + reservation() + retry).check() }
        val otherCommit = admitted() + reservation() + WriteCommitted(1, LockoutRecord(2))
        assertRunFails("invariant 5") { checkerOf(otherCommit).check() }
    }

    @Test
    fun `invariant 5 - a record read that differs from the supplied result or the stored record fails the run`() {
        val readC0 = listOf(ProcessStarted, RecordRead(RecordInput.Valid, C0))
        val supplied = InputSupplied(SuppliedInput.NextRead(RecordInput.Invalid))
        val cases = listOf(
            C0 to confirmedReservation() + ProcessDied + readC0,
            C4 to readC0,
            C0 to listOf(supplied) + readC0,
            null to readC0,
        )
        cases.forEach { (initial, events) ->
            assertRunFails("invariant 5") { checkerOf(events, initial).check() }
        }
    }

    @Test
    fun `residuals - a residual that the ledger does not show, or that is missing or out of place, fails the run`() {
        val blockage = ResidualOccurrence(Residual.StorageBlockage, 1, entries = null)
        checkerOf(listOf(ProcessStarted, ResidualRecorded(blockage), ProcessDied)).check()
        val earlier = ResidualOccurrence(Residual.EarlierAdmission, 1, entries = 1, delayMs = 1_000L)
        val ledgers = listOf(
            listOf(ProcessStarted, ProcessDied),
            started(C0) + ResidualRecorded(blockage) + ProcessDied,
            listOf(ProcessStarted, ResidualRecorded(blockage.copy(capacity = 1)), ProcessDied),
            listOf(ProcessStarted, ResidualRecorded(blockage.copy(restart = 2)), ProcessDied),
            listOf(ProcessStarted, ResidualRecorded(blockage), Step(Readiness.Loading, null, 0L), ProcessDied),
            started(C0) + ResidualRecorded(earlier),
        )
        ledgers.forEach { events -> assertRunFails("residuals") { checkerOf(events).check() } }
    }

    @Test
    fun `residuals - a death with an unfinished startup input but without its R-007_11 residual fails the run`() {
        val faults = listOf<(ModelWorld) -> Unit>(
            { it.supplyNextRead(RecordInput.CannotComplete) },
            { it.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured) },
            { it.supplyProviderResults(Compatibility.Compatible, Credentials.CannotComplete) },
        )
        faults.forEach { fault ->
            val world = c2World(C4)
            fault(world)
            world.start()
            world.kill()
            val missing = world.ledger.entries.filterNot { it.event is ResidualRecorded }
            assertRunFails("residuals") { checkerOf(world, missing).check() }
        }
    }

    @Test
    fun `providers - a check whose results differ from what the providers hold fails the run`() {
        val world = c2World(C4)
        world.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured)
        world.start()
        val entries = world.ledger.entries
        val check = entries.indexOfFirst { it.event is ProvidersChecked }
        val recovered = ProvidersChecked(Compatibility.Compatible, Credentials.Configured)
        val forged = entries.toMutableList().apply { set(check, get(check).copy(event = recovered)) }
        assertRunFails("providers") { checkerOf(world, forged).check() }
    }

    @Test
    fun `operation identity - an ID that an earlier generation admitted fails the run`() {
        val world = c2World(C0)
        val first = world.start()
        val pin = first.startCheck()
        first.returnCheck(pin, correct = true)
        world.kill()
        world.start()
        val entries = world.ledger.entries
        val reused = listOf(ActionStarted, Admitted(pin, OperationKind.Pin)).map { entries.last().copy(event = it) }
        assertRunFails("operation identity") { checkerOf(world, entries + reused).check() }
    }

    @Test
    fun `operation identity - a write sequence number or a mutation ID of an earlier generation fails the run`() {
        val world = c2World(C0)
        repeat(2) {
            world.start().admitPin()
            world.live.completeWrite(WriteEnd.ReturnTrue)
            world.kill()
        }
        val entries = world.ledger.entries
        val writes = entries.map { it.event }.filterIsInstance<WriteSubmitted>()
        val earlier = writes.first()
        val later = writes.last()
        val reusedSeq = entries.mapNotNull { entry ->
            val event = entry.event
            when {
                event is WriteSubmitted && event.seq == later.seq -> entry.copy(event = event.copy(seq = earlier.seq))
                event is WriteCommitted && event.seq == later.seq -> null
                event is WriteReturned && event.seq == later.seq -> entry.copy(event = event.copy(seq = earlier.seq))
                else -> entry
            }
        }
        assertRunFails("operation identity") { checkerOf(world, reusedSeq).check() }
        val reusedMutation = entries.map { entry ->
            if (entry.event == later) entry.copy(event = later.copy(mutation = earlier.mutation)) else entry
        }
        assertRunFails("operation identity") { checkerOf(world, reusedMutation).check() }
    }

    /**
     * The two writes of [expiredRun] swap their sequence numbers, so the expiry write has the smaller one. An older
     * write would then appear to confirm a later debit (section 3.3).
     */
    @Test
    fun `operation identity - a write with a smaller sequence number than an earlier write fails the run`() {
        val world = expiredRun()
        val swap = { seq: Int -> if (seq == 1) 2 else 1 }
        val renumbered = world.ledger.entries.map { entry ->
            val event = when (val written = entry.event) {
                is WriteSubmitted -> written.copy(seq = swap(written.seq))
                is WriteCommitted -> written.copy(seq = swap(written.seq))
                is WriteReturned -> written.copy(seq = swap(written.seq))
                else -> written
            }
            entry.copy(event = event)
        }
        val failure = "operation identity: write 1 has a larger sequence number than every earlier write"
        assertRunFails(failure) { checkerOf(world, renumbered).check() }
    }

    @Test
    fun `operation identity - a retry that changes the kind or the operation of its mutation fails the run`() {
        val world = c2World()
        val process = world.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(pin, correct = false)
        val entries = world.ledger.entries
        checkerOf(world, entries).check()
        val index = entries.indexOfFirst { (it.event as? WriteSubmitted)?.retry == true }
        val retry = entries[index].event as WriteSubmitted
        val changes = mapOf(
            "operation identity: mutation ${retry.mutation} keeps one kind" to retry.copy(kind = MutationKind.Reset),
            "operation identity: mutation ${retry.mutation} keeps one operation" to retry.copy(operation = null),
        )
        changes.forEach { (failure, changed) ->
            val forged = entries.toMutableList().apply { set(index, get(index).copy(event = changed)) }
            assertRunFails(failure) { checkerOf(world, forged).check() }
        }
    }

    @Test
    fun `invariant 8 - a second commit of the running write fails the run`() {
        val world = c2World(C0)
        world.start().admitPin()
        world.live.commitWrite()
        val entries = world.ledger.entries
        val commit = entries.indexOfFirst { it.event is WriteCommitted }
        val commitAction = entries.subList(commit - 1, commit + 2) // ActionStarted, the commit, and its Step
        assertRunFails("invariant 8") { checkerOf(world, entries + commitAction).check() }
    }

    @Test
    fun `actions - a Step without its action, an action without its Step, or overlapping actions fail the run`() {
        val idle = c2World(C0)
        idle.start()
        val idleEntries = idle.ledger.entries
        assertRunFails("actions") { checkerOf(idle, idleEntries + idleEntries.last()).check() }
        val opened = idleEntries.indexOfLast { it.event is ActionStarted }
        val overlapping = idleEntries.toMutableList().apply { add(opened, idleEntries[opened]) }
        assertRunFails("actions") { checkerOf(idle, overlapping).check() }
        val debit = debitLostAtDeath()
        val entries = debit.ledger.entries
        val lastStep = entries.indexOfLast { it.event is Step }
        val withoutStep = entries.filterIndexed { index, _ -> index != lastStep }
        assertRunFails("actions") { checkerOf(debit, withoutStep).check() }
    }

    @Test
    fun `actions - an entry whose wall time differs from that of its action fails the run`() {
        val world = c2World(C4)
        world.start().admitPin()
        val entries = world.ledger.entries
        val index = entries.indexOfFirst { it.event is Admitted }
        val forged = entries.toMutableList().apply { set(index, get(index).copy(wallMs = get(index).wallMs + 1)) }
        assertRunFails("actions: an entry has the moment of its action") { checkerOf(world, forged).check() }
    }

    @Test
    fun `actions - repeated ticks at one moment are separate actions with equal Steps`() {
        val world = c2World(C0)
        val process = world.start()
        process.tick()
        process.tick()
        val entries = world.ledger.entries
        val steps = entries.filter { it.event is Step }.takeLast(2)
        assertEquals("the two ticks show equal Steps at one moment", steps.first(), steps.last())
        val ticks = entries.takeLast(4).map { it.event }
        val twoActions = List(2) { listOf(ActionStarted, steps.first().event) }.flatten()
        assertEquals("each tick is an action of its own", twoActions, ticks)
        checkerOf(world, entries).check()
    }

    @Test
    fun `actions - a combined or split write completion, a tick, and a replaced prompt pass the run`() {
        val world = c2World(LockoutRecord(5, Deadline(ModelClock.W0 + 10_000L, ModelClock.E0 + 10_000L, KNOWN)))
        val process = world.start()
        world.advance(10_000L) // a tick without a trigger: the lock ends, and the expiry write is submitted
        process.commitWrite()
        process.returnWrite(true)
        val first = checkNotNull(process.requestFingerprint())
        val second = checkNotNull(process.requestFingerprint())
        process.fingerprintSuccess(second)
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        val invalidated = world.ledger.events<Invalidated>().map { it.operation }
        assertEquals("only the replaced prompt is invalidated", listOf(first), invalidated)
        assertTrue("the new prompt gets its session", process.authorizes(second, Caller.SelfGate, Purpose.SELF))
        val replacing = world.indexOf { it is Admitted && it.operation == second }
        val replaced = world.indexOf { it is Invalidated }
        assertEquals("the replacing admission comes before its effect", replacing + 1, replaced)
    }

    @Test
    fun `actions - a retry or a write completion moved into an admission action fails the run`() {
        val retried = c2World(ENDED_LOCK)
        val first = retried.start()
        first.completeWrite(WriteEnd.ReturnFalse) // the expiry write fails, so its retry is armed
        first.runRetry()
        first.admitPin()
        val retryRun = retried.ledger.entries
        checkerOf(retried, retryRun).check()
        val retry = retryRun.single { (it.event as? WriteSubmitted)?.retry == true }
        val withoutRetry = retryRun - retry
        val admission = withoutRetry.indexOfFirst { it.event is Admitted }
        val movedRetry = withoutRetry.toMutableList().apply { add(admission + 1, retry) }
        assertRunFails(TRIGGER_FIRST) { checkerOf(retried, movedRetry).check() }
        val completed = c2World(ENDED_LOCK)
        val second = completed.start()
        second.admitPin() // the reservation queues behind the expiry write
        second.completeWrite(WriteEnd.ReturnTrue)
        val completionRun = completed.ledger.entries
        checkerOf(completed, completionRun).check()
        val completion = completionRun.filter { it.event is WriteCommitted || it.event is WriteReturned }
        val withoutCompletion = completionRun - completion.toSet()
        val isReservation = { entry: LedgerEntry -> (entry.event as? WriteSubmitted)?.kind == MutationKind.Reservation }
        val reservation = withoutCompletion.indexOfLast(isReservation)
        val movedCompletion = withoutCompletion.toMutableList().apply { addAll(reservation + 1, completion) }
        assertRunFails(TRIGGER_FIRST) { checkerOf(completed, movedCompletion).check() }
    }

    @Test
    fun `actions - a trigger after an effect, or a return after the commit of another write, fails the run`() {
        val world = c2World(C0)
        val process = world.start()
        val prompt = checkNotNull(process.requestFingerprint())
        process.admitPin() // the admission invalidates the open prompt
        val entries = world.ledger.entries
        val admitted = entries.indexOfLast { it.event is Admitted }
        val invalidated = entries.indexOfFirst { (it.event as? Invalidated)?.operation == prompt }
        assertEquals("the admission comes first in its action, then its effect", admitted + 1, invalidated)
        val effectFirst = entries.toMutableList().apply {
            this[admitted] = entries[invalidated]
            this[invalidated] = entries[admitted]
        }
        assertRunFails(TRIGGER_FIRST) { checkerOf(world, effectFirst).check() }
        val queued = c2World(ENDED_LOCK)
        val queuedProcess = queued.start()
        queuedProcess.admitPin()
        queuedProcess.completeWrite(WriteEnd.ReturnTrue) // the expiry write commits and returns
        val writes = queued.ledger.entries
        val returned = writes.indexOfFirst { it.event is WriteReturned }
        val reservationSeq = queued.ledger.events<WriteSubmitted>().last { it.kind == MutationKind.Reservation }.seq
        val otherReturn = (writes[returned].event as WriteReturned).copy(seq = reservationSeq)
        val mismatched = writes.toMutableList().apply { this[returned] = writes[returned].copy(event = otherReturn) }
        assertRunFails(TRIGGER_FIRST) { checkerOf(queued, mismatched).check() }
    }

    @Test
    fun `actions - a fingerprint result or a rejected result moved into another action fails the run`() {
        val world = c2World(C0)
        val process = world.start()
        val first = checkNotNull(process.requestFingerprint())
        val second = checkNotNull(process.requestFingerprint()) // replaces the first prompt
        process.fingerprintSuccess(first) // a result for the replaced prompt is rejected
        process.fingerprintSuccess(second)
        val entries = world.ledger.entries
        checkerOf(world, entries).check()
        val afterReplacement = entries.indexOfFirst { (it.event as? Invalidated)?.operation == first } + 1
        val rejected = entries.single { it.event is ResultRejected }
        val movedRejection = (entries - rejected).toMutableList().apply { add(afterReplacement, rejected) }
        assertRunFails(TRIGGER_FIRST) { checkerOf(world, movedRejection).check() }
        val success = entries.filter { (it.event as? Accepted)?.operation == second || it.event is Session }
        val movedSuccess = (entries - success.toSet()).toMutableList().apply { addAll(afterReplacement, success) }
        assertRunFails(TRIGGER_FIRST) { checkerOf(world, movedSuccess).check() }
    }

    @Test
    fun `actions - an entry whose elapsed time or cut differs from the start of its action fails the run`() {
        val world = c2World(C0)
        world.start().admitPin()
        val entries = world.ledger.entries
        val admission = entries.indexOfLast { it.event is Admitted }
        val inside = entries[admission]
        val moved = listOf(inside.copy(elapsedMs = inside.elapsedMs + 7_000L), inside.copy(cut = 1))
        moved.forEach { forgedEntry ->
            val forged = entries.toMutableList().apply { this[admission] = forgedEntry }
            assertRunFails("actions") { checkerOf(world, forged).check() }
        }
    }

    @Test
    fun `D5 - an elapsed time that moves backwards within a boot, or a reboot not at zero, fails the run`() {
        val world = c2World(C0)
        world.start()
        world.advance(5_000L)
        val entries = world.ledger.entries
        val backwards = entries + entries.takeLast(2).map { it.copy(elapsedMs = 0L) }
        assertRunFails("D5") { checkerOf(world, backwards).check() }
        val rebooted = c2World(C0)
        rebooted.start()
        rebooted.reboot(BootId.Known("boot-2"))
        val rebootEntries = rebooted.ledger.entries
        checkerOf(rebooted, rebootEntries).check()
        val late = rebootEntries.map { if (it.event is KernelRebooted) it.copy(elapsedMs = 1_000L) else it }
        assertRunFails("D5") { checkerOf(rebooted, late).check() }
    }

    @Test
    fun `actions - a process event or an input supplied to the process outside an action fails the run`() {
        val world = c2World(C0)
        val process = world.start()
        process.admitPin()
        process.commitWrite()
        process.returnWrite(true)
        val entries = world.ledger.entries
        val commit = entries.indexOfFirst { it.event is WriteCommitted }
        val commitStep = commit + entries.drop(commit).indexOfFirst { it.event is Step }
        val movedCommit = entries.toMutableList().apply { add(commitStep, removeAt(commit)) }
        assertRunFails("actions") { checkerOf(world, movedCommit).check() }
        val outside = listOf(
            CredentialsReplaced(world.credentialGeneration + 1),
            InputSupplied(SuppliedInput.Record(RecordInput.Invalid)),
            InputSupplied(SuppliedInput.Inputs(Compatibility.Compatible, Credentials.Configured)),
        )
        outside.forEach { event ->
            assertRunFails("actions") { checkerOf(world, entries + entries.last().copy(event = event)).check() }
        }
    }

    @Test
    fun `actions - a world supply or a death residual inside an action fails the run`() {
        val world = c2World(C0)
        world.start()
        world.supplyNextRead(RecordInput.Invalid)
        world.live.tick()
        val entries = world.ledger.entries
        val supply = entries.indexOfLast { it.event is InputSupplied }
        val supplyInside = entries.toMutableList().apply { add(supply + 1, removeAt(supply)) }
        assertRunFails("actions") { checkerOf(world, supplyInside).check() }
        val debit = debitLostAtDeath()
        val debitEntries = debit.ledger.entries
        val lastStep = debitEntries.indexOfLast { it.event is Step }
        val death = debitEntries.indexOfLast { it.event is ProcessDied }
        val residualsInside = debitEntries.toMutableList().apply { add(death - 1, removeAt(lastStep)) }
        assertRunFails("actions") { checkerOf(debit, residualsInside).check() }
    }

    @Test
    fun `invariant 1 - a first write that is not a reservation, or a second reservation mutation, fails the run`() {
        val world = c2World(C0)
        world.start().admitPin()
        world.kill()
        val expiryFirst = world.ledger.entries.map { entry ->
            val event = entry.event
            if (event is WriteSubmitted) entry.copy(event = event.copy(kind = MutationKind.Expiry)) else entry
        }
        assertRunFails("invariant 1") { checkerOf(world, expiryFirst).check() }
        val retried = c2World(C4)
        val process = retried.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        val entries = retried.ledger.entries
        checkerOf(retried, entries).check()
        val retry = entries.indexOfLast { it.event is WriteSubmitted }
        val retryWrite = entries[retry].event as WriteSubmitted
        val secondMutation = retryWrite.copy(mutation = retryWrite.mutation + 1, retry = false)
        val forged = entries.toMutableList().apply { this[retry] = entries[retry].copy(event = secondMutation) }
        assertRunFails("invariant 1") { checkerOf(retried, forged).check() }
    }

    @Test
    fun `memory - an owned install that differs from the reservation of its owner fails the run`() {
        val world = c2World(C4)
        world.start().admitPin()
        world.live.completeWrite(WriteEnd.ReturnFalse)
        val forged = world.ledger.entries.map { entry ->
            val event = entry.event
            if (event is MemoryInstalled && event.owner != null) entry.copy(event = event.copy(record = C11)) else entry
        }
        assertRunFails("memory") { checkerOf(world, forged).check() }
    }

    @Test
    fun `memory - an install before the first return of the reservation fails the run, and the context refuses it`() {
        val early = object : AdmissionDesign by C2Design() {
            override fun admit(context: DesignContext, operation: PinOperation) {
                context.reserve(operation, ONE)
                context.install(ONE, operation)
            }
        }
        val process = ModelWorld(C0) { early }.start()
        val thrown = assertThrows(IllegalStateException::class.java) { process.submitPin() }
        assertEquals("the design context refuses the install", INSTALL_REFUSED, thrown.message)
        val events = admitted() + reservation() + MemoryInstalled(ONE, owner = 1)
        assertRunFails("memory") { checkerOf(events).check() }
    }

    @Test
    fun `memory - a first return of the reservation without its install fails the run`() {
        val skipping = object : AdmissionDesign by C2Design() {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                if (result == true) context.claimCheck(operation) // row 2 without its install
            }
        }
        val process = ModelWorld(C4) { skipping }.start()
        process.admitPin()
        assertRunFails("memory") { process.completeWrite(WriteEnd.ReturnTrue) }
    }

    @Test
    fun `results - a returned check of a cancelled operation that is not discarded fails the run`() {
        val process = ModelWorld(C0) { ignoreInactiveResult() }.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.cancel(pin)
        assertRunFails("results: the check results of inactive operations [$pin]") {
            process.returnCheck(pin, correct = true)
        }
    }

    @Test
    fun `results - a check result discarded for a cancelled operation whose check never started fails the run`() {
        val process = ModelWorld(C0) { discardWithoutCheck() }.start()
        val pin = process.admitPin()
        process.cancel(pin)
        val failure = "results: operation $pin has its check result discarded in the action in which its check returned"
        assertRunFails(failure) { process.completeWrite(WriteEnd.ReturnTrue) }
    }

    @Test
    fun `results - an active operation that ends without its cause fails the run`() {
        val cancelledEarly = c2World(C0)
        val first = cancelledEarly.start()
        val early = first.admitPin()
        first.cancel(early)
        first.completeWrite(WriteEnd.ReturnTrue)
        val cancelledLate = c2World(C0)
        val second = cancelledLate.start()
        val late = second.admitPin()
        second.completeWrite(WriteEnd.ReturnTrue)
        second.cancel(late)
        second.returnCheck(late, correct = true)
        val failedWrite = c2World(C0)
        failedWrite.start().admitPin()
        failedWrite.live.completeWrite(WriteEnd.ReturnFalse)
        val isCancellation = { event: ModelEvent -> event is CancelRequested || event is Cancelled }
        val isFailedReturn = { event: ModelEvent ->
            event is WriteReturned || event is MemoryInstalled && event.owner != null // the return and its install
        }
        val cases = listOf(
            Triple(cancelledEarly, "invariant 2", isCancellation),
            Triple(cancelledLate, "results", isCancellation),
            Triple(failedWrite, "results", isFailedReturn),
        )
        cases.forEach { (world, rule, isCause) ->
            val entries = world.ledger.entries
            checkerOf(world, entries).check()
            val withoutCause = entries.filterNot { isCause(it.event) }
            assertRunFails(rule) { checkerOf(world, withoutCause).check() }
        }
    }

    @Test
    fun `results - a failed reservation write of an active operation without storage unavailable fails the run`() {
        val world = c2World(C4)
        world.start().admitPin()
        world.live.completeWrite(WriteEnd.ReturnFalse)
        val withoutResult = world.ledger.entries.filterNot { it.event is StorageUnavailable }
        val message = "results: the action in which the reservation write of active operations [1] returns false or " +
            "throws gives them storage unavailable"
        assertRunFails(message) { checkerOf(world, withoutResult).check() }
    }

    @Test
    fun `reads - a record read after the lockout input completed is refused, and a forged one fails the run`() {
        val world = c2World(C4)
        val process = world.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        val message = "reads: a record read comes before a lockout input completes, not after Valid"
        listOf(false, true).forEach { suppliedFault ->
            if (suppliedFault) process.supplyRecordInput(RecordInput.CannotComplete)
            val entries = world.ledger.entries.size
            assertThrows(IllegalStateException::class.java) { process.readRecord() }
            assertThrows(IllegalStateException::class.java) { process.failRecordRead() }
            val unchanged = "supplied CannotComplete $suppliedFault: the refused reads leave the ledger unchanged"
            assertEquals(unchanged, entries, world.ledger.entries.size)
            val lateRead = withLastStep(world, RecordRead(RecordInput.Valid, C4))
            assertRunFails(message) { checkerOf(world, lateRead).check() }
        }
    }

    @Test
    fun `invariant 3 - an operation that stays active after the action of its cause fails the run`() {
        val accepted = resetRun()
        val pin = pinOf(accepted)
        val step = stepBeforeCheckReturn(accepted)
        val ending = "invariant 3: operations [$pin] become inactive in the action of their cause"
        listOf(CancelRequested(pin), CredentialsReplaced(2)).forEach { cause ->
            val withoutEffect = beforeCheckReturn(accepted, listOf(cause, step))
            assertRunFails(ending) { checkerOf(accepted, withoutEffect).check() }
        }
        val unavailable = step.copy(readiness = Readiness.Unavailable, lockEnd = null, enforcedCount = null)
        val faulty = InputSupplied(SuppliedInput.Inputs(Compatibility.Compatible, Credentials.CannotComplete))
        val configured = InputSupplied(SuppliedInput.Inputs(Compatibility.Compatible, Credentials.Configured))
        val outsideReady = beforeCheckReturn(accepted, listOf(faulty, unavailable), listOf(configured, step))
        val outside = "invariant 3: after a step outside Ready, only the owner of the lock stays active, not [$pin]"
        assertRunFails(outside) { checkerOf(accepted, outsideReady).check() }
        val prompted = c2World(C4)
        val prompt = checkNotNull(prompted.start().requestFingerprint())
        prompted.live.fingerprintSuccess(prompt)
        val entries = prompted.ledger.entries
        val success = entries.indexOfLast { it.event == ActionStarted }
        val secondPrompt = Admitted(prompt + 1, OperationKind.Fingerprint, Caller.SelfGate, Purpose.SELF, 1)
        val promptStep = entries.subList(0, success).last { it.event is Step }.event
        val admission = listOf(ActionStarted, secondPrompt, promptStep).map { entries[success].copy(event = it) }
        val openPrompt = entries.toMutableList().apply { addAll(success, admission) }
        val promptEnding = "invariant 3: operations [$prompt] become inactive in the action of their cause"
        assertRunFails(promptEnding) { checkerOf(prompted, openPrompt).check() }
    }

    @Test
    fun `writes - a reset in memory without its reset write, or an expiry without its expiry write, fails the run`() {
        val reset = resetRun()
        val withoutReset = reset.ledger.entries.filterNot { (it.event as? WriteSubmitted)?.kind == MutationKind.Reset }
        val resetFailure = "writes: the reset in memory of operation ${pinOf(reset)} is followed by its reset write"
        assertRunFails(resetFailure) { checkerOf(reset, withoutReset).check() }
        val expired = expiredRun()
        val withoutExpiry = expired.ledger.entries.filterNot {
            (it.event as? WriteSubmitted)?.kind == MutationKind.Expiry
        }
        val expiryFailure = "writes: the action whose step first shows the expiry submits its expiry write"
        assertRunFails(expiryFailure) { checkerOf(expired, withoutExpiry).check() }
    }

    /**
     * A retry of a failed reservation runs, and the expiry write of its lock queues behind it, so the retry becomes
     * stale. With [committed], the retry commits first.
     */
    private fun runningStaleRetry(committed: Boolean): ModelWorld {
        val world = c2World(C4)
        world.start()
        world.live.admitPin()
        world.live.completeWrite(WriteEnd.ReturnFalse)
        world.live.runRetry()
        if (committed) world.live.commitWrite()
        world.advance(Policy.BASE_MS)
        return world
    }

    @Test
    fun `D5 point 5 - an expiry write queued before a D1 replacement is dropped before it starts`() {
        val world = expiryBeforeReplacement()
        val writes = world.ledger.events<WriteSubmitted>()
        val expiry = writes.single { it.kind == MutationKind.Expiry }
        val replacement = writes.single { it.kind == MutationKind.Replacement }
        val dropped = world.ledger.events<WriteDropped>()
        assertEquals("the expiry write is dropped", listOf(WriteDropped(expiry.seq)), dropped)
        assertEquals("the replacement runs next", listOf(replacement.payload), world.live.queuedWrites)
    }

    @Test
    fun `invariant 8 - an expiry write that starts after the D1 replacement began fails the run`() {
        val world = expiryBeforeReplacement()
        val expiry = world.ledger.events<WriteSubmitted>().single { it.kind == MutationKind.Expiry }
        val started = world.ledger.entries.filterNot { it.event == WriteDropped(expiry.seq) }
        val message = "invariant 8: stale write ${expiry.seq} is dropped as it reaches the head"
        assertRunFails(message) { checkerOf(world, started).check() }
    }

    /**
     * As [runningStaleRetry] without the commit. The record then becomes invalid, so the D1 replacement queues behind
     * the expiry write, and the retry returns false.
     */
    private fun expiryBeforeReplacement(): ModelWorld {
        val world = runningStaleRetry(committed = false)
        world.live.supplyRecordInput(RecordInput.Invalid)
        world.live.completeWrite(WriteEnd.ReturnFalse)
        return world
    }

    @Test
    fun `invariant 8 - a stale retry dropped after it started fails the run, even before it commits`() {
        listOf(true, false).forEach { committed ->
            val world = runningStaleRetry(committed)
            val writes = world.ledger.events<WriteSubmitted>()
            val retry = writes.single { it.retry }
            val expiry = writes.single { it.kind == MutationKind.Expiry }
            val step = world.ledger.events<Step>().last()
            val dropped = withActions(
                world,
                listOf(WriteDropped(retry.seq), step),
                listOf(WriteCommitted(expiry.seq, expiry.payload), step),
            )
            val message = "invariant 8: write ${retry.seq} is dropped in the action in which it reaches the head, " +
                "before it commits"
            assertRunFails(message) { checkerOf(world, dropped).check() }
        }
    }

    @Test
    fun `operation identity - a commit or a return of a write that the running process did not submit fails the run`() {
        val world = resetRun()
        val unsubmitted = world.ledger.events<WriteSubmitted>().maxOf { it.seq } + 1
        listOf(WriteCommitted(unsubmitted, C0), WriteReturned(unsubmitted, result = true, current = true)).forEach {
            val message = "operation identity: write $unsubmitted commits and returns only in the process that " +
                "submitted it"
            assertRunFails(message) { checkerOf(world, withLastStep(world, it)).check() }
        }
    }

    @Test
    fun `a design cannot reserve twice, install a record other than its reservation, or end an active operation`() {
        val misuses = mapOf<String, (DesignContext, PinOperation) -> Unit>(
            "a second reservation" to { context, operation ->
                context.reserve(operation, ONE)
                context.reserve(operation, ONE)
            },
            "an install of another record" to { context, operation ->
                context.reserve(operation, ONE)
                context.install(C11, operation)
            },
            "an end without a result" to { context, operation -> context.endWithoutResult(operation) },
            "a discard" to { context, operation -> context.discard(operation) },
        )
        misuses.forEach { (misuse, use) ->
            val misusing = object : AdmissionDesign by C2Design() {
                override fun admit(context: DesignContext, operation: PinOperation) = use(context, operation)
            }
            val process = ModelWorld(C0) { misusing }.start()
            assertThrows("$misuse is refused", IllegalArgumentException::class.java) { process.submitPin() }
        }
    }

    @Test
    fun `inputs - a running process refuses a supplied record result other than CannotComplete or Invalid`() {
        val world = c2World(stored = null)
        val process = world.start()
        val entries = world.ledger.entries.size
        listOf(RecordInput.Unsupported, RecordInput.Absent).forEach { input ->
            assertThrows(IllegalArgumentException::class.java) { process.supplyRecordInput(input) }
        }
        assertEquals("the refused supplies add nothing to the ledger", entries, world.ledger.entries.size)
        assertEquals("readiness stays Replacing", Readiness.Replacing, process.readiness())
    }

    @Test
    fun `inputs - Pending except in a C1 state, Valid without a record, or Absent with a record is refused`() {
        val impossible = listOf<() -> Any>(
            { RecordRead(RecordInput.Valid) },
            { RecordRead(RecordInput.Pending) },
            { RecordRead(RecordInput.Absent, C0) },
            { SuppliedInput.Record(RecordInput.Valid) },
            { SuppliedInput.Record(RecordInput.Pending) },
            { SuppliedInput.NextRead(RecordInput.Valid) },
            { SuppliedInput.NextRead(RecordInput.Pending) },
            { SuppliedInput.ProviderResults(Compatibility.Pending, Credentials.Configured) },
            { SuppliedInput.ProviderResults(Compatibility.Compatible, Credentials.Pending) },
        )
        impossible.forEach { build -> assertThrows(IllegalArgumentException::class.java) { build() } }
        val world = c2World(C0)
        assertThrows(IllegalArgumentException::class.java) { world.supplyNextRead(RecordInput.Pending) }
        assertEquals("the refused supply adds nothing to the ledger", emptyList<LedgerEntry>(), world.ledger.entries)
        val pendingState = SuppliedInput.Inputs(Compatibility.Pending, Credentials.Configured)
        assertEquals("a C1 classification can stay Pending", Compatibility.Pending, pendingState.compatibility)
    }

    @Test
    fun `ledger - a changed, removed, or moved checked entry, or a changed initial record, fails the run`() {
        val world = c2World(C0)
        world.start()
        val real = world.ledger.entries
        val list = real.toMutableList()
        var initial: LockoutRecord? = C0
        val ledger = object : ModelLedger {
            override val initialRecord: LockoutRecord? get() = initial
            override val entries: List<LedgerEntry> get() = list
        }
        val changes = listOf<() -> Unit>(
            { list[1] = list[1].copy(cut = 5) },
            { list.removeAt(list.lastIndex) },
            {
                val first = list[0]
                list[0] = list[1]
                list[1] = first
            },
            { initial = C4 },
        )
        changes.forEach { change ->
            list.clear()
            list.addAll(real)
            initial = C0
            val checker = InvariantChecker(ledger)
            checker.check()
            change()
            assertRunFails("ledger") { checker.check() }
        }
    }

    @Test
    fun `invariant 8 - a retry flag that does not follow the earlier writes of its mutation fails the run`() {
        val retried = c2World(C4)
        val process = retried.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        val entries = retried.ledger.entries
        val retry = entries.indexOfLast { it.event is WriteSubmitted }
        val retryWrite = entries[retry].event as WriteSubmitted
        val notRetry = entries.toMutableList()
            .apply { this[retry] = entries[retry].copy(event = retryWrite.copy(retry = false)) }
        assertRunFails("invariant 8") { checkerOf(retried, notRetry).check() }
        val expired = c2World(C4)
        val locking = expired.start()
        val pin = locking.admitPin()
        locking.completeWrite(WriteEnd.ReturnTrue)
        locking.returnCheck(pin, correct = false)
        expired.advance(Policy.BASE_MS)
        val expiredEntries = expired.ledger.entries
        val expiry = expiredEntries.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Expiry }
        val expiryWrite = expiredEntries[expiry].event as WriteSubmitted
        val firstAsRetry = expiredEntries.toMutableList()
            .apply { this[expiry] = expiredEntries[expiry].copy(event = expiryWrite.copy(retry = true)) }
        assertRunFails("invariant 8") { checkerOf(expired, firstAsRetry).check() }
    }

    @Test
    fun `invariant 8 - a dropped write that is neither a stale retry nor a stale expiry write fails the run`() {
        val world = c2World(C0)
        world.start().admitPin()
        world.kill()
        val entries = world.ledger.entries
        val reservation = world.ledger.events<WriteSubmitted>().single()
        val lastStep = entries.indexOfLast { it.event is Step }
        val dropAction = listOf(ActionStarted, WriteDropped(reservation.seq), entries[lastStep].event)
            .map { entries[lastStep].copy(event = it) }
        val dropped = entries.toMutableList().apply { addAll(lastStep + 1, dropAction) }
        assertRunFails("invariant 8") { checkerOf(world, dropped).check() }
    }

    @Test
    fun `residuals - a lost lock time that differs from the rebuilt record fails the run, as does a removed Step`() {
        val debit = debitLostAtDeath()
        val entries = debit.ledger.entries
        val index = entries.indexOfFirst {
            (it.event as? ResidualRecorded)?.occurrence?.residual == Residual.MemoryOnlyDebit
        }
        val residual = entries[index].event as ResidualRecorded
        assertEquals("the debit removes the 30 s lock", Policy.BASE_MS, residual.occurrence.delayMs)
        val zeroed = entries[index].copy(event = residual.copy(occurrence = residual.occurrence.copy(delayMs = 0L)))
        val forged = entries.toMutableList().apply { this[index] = zeroed }
        assertRunFails("residuals") { checkerOf(debit, forged).check() }
        val lastStep = entries.indexOfLast { it.event is Step }
        val withoutStep = forged.filterIndexed { at, _ -> at != lastStep }
        assertRunFails("actions") { checkerOf(debit, withoutStep).check() }
    }

    @Test
    fun `residuals - a death residual without its ProcessDied fails at the end of the ledger`() {
        val blockage = ResidualRecorded(ResidualOccurrence(Residual.StorageBlockage, 1, entries = null))
        assertRunFails("residuals") { checkerOf(listOf(ProcessStarted, blockage)).check() }
    }

    @Test
    fun `a design hook cannot start an action, change the world, or act beyond its operation and mutations`() {
        lateinit var world: ModelWorld
        lateinit var markCut: () -> Unit
        val misuses = mapOf<String, (DesignContext, PinOperation) -> Unit>(
            "a cancellation" to { _, operation -> world.live.cancel(operation.id) },
            "a process death" to { _, _ -> world.kill() },
            "a clock change" to { _, _ -> world.advance(1L) },
            "a new cut" to { _, _ -> markCut() },
            "another operation" to { context, operation -> context.claimCheck(operation.copy(id = operation.id + 1)) },
            "a mutation of no process" to { context, operation ->
                context.armRetry(Mutation(1, MutationKind.Reservation, ONE, operation.id, 0))
            },
        )
        misuses.forEach { (misuse, use) ->
            val misusing = object : AdmissionDesign by C2Design() {
                override fun admit(context: DesignContext, operation: PinOperation) = use(context, operation)
            }
            world = ModelWorld(C0) { misusing }
            markCut = world.claimCuts()
            val process = world.start()
            val thrown = runCatching { process.submitPin() }.exceptionOrNull()
            val refused = thrown is IllegalStateException || thrown is IllegalArgumentException
            assertTrue("$misuse from a hook is refused: $thrown", refused)
            assertSame("$misuse from a hook leaves the process running", process, world.process)
        }
        assertThrows(IllegalArgumentException::class.java) { ForgedContext() }
    }

    @Test
    fun `a design hook cannot claim the cuts of its world, and the refused claim leaves them to the schedule`() {
        lateinit var world: ModelWorld
        val claiming = object : AdmissionDesign by C2Design() {
            override fun admit(context: DesignContext, operation: PinOperation) {
                world.claimCuts()
            }
        }
        world = ModelWorld(C0) { claiming }
        val process = world.start()
        val thrown = assertThrows(IllegalStateException::class.java) { process.submitPin() }
        assertEquals("the world refuses the claim of the hook", "a process action is running", thrown.message)
        world.claimCuts()
    }

    @Test
    fun `the ledger writer and the design context are private member classes, which no other class can name`() {
        val c2 = C2Design()
        var kept: DesignContext? = null
        val keeping = object : AdmissionDesign by c2 {
            override fun admit(context: DesignContext, operation: PinOperation) {
                kept = context
                c2.admit(context, operation)
            }
        }
        val world = ModelWorld(C0) { keeping }
        world.start().admitPin()
        val types = listOf(world.ledger.javaClass, checkNotNull(kept).javaClass)
        types.forEach { type ->
            val isPrivate = type.isMemberClass && Modifier.isPrivate(type.modifiers)
            assertTrue("${type.name} is a private member class", isPrivate)
        }
    }

    /** A C4 run whose reservation write returns false, so the process dies with a debit that only memory held. */
    private fun debitLostAtDeath(): ModelWorld {
        val debit = c2World(C4)
        debit.start().admitPin()
        debit.live.completeWrite(WriteEnd.ReturnFalse)
        debit.kill()
        return debit
    }

    @Test
    fun `residuals - a residual of a real run with a changed restart, amount, or generation flag fails the run`() {
        val debit = c2World(C4)
        val process = debit.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        debit.kill()
        val earlier = earlierAdmissionRun()
        mapOf("lost debit" to debit, "earlier admission" to earlier).forEach { (label, world) ->
            val entries = world.ledger.entries
            val residuals = entries.indices.filter { entries[it].event is ResidualRecorded }
            assertTrue("$label: the run records residuals", residuals.isNotEmpty())
            checkerOf(world, entries).check()
            residuals.forEach { assertChangedResidualFails(world, it) }
        }
    }

    @Test
    fun `residuals - a known boot-ID result without the earlier admission that its steps show fails the run`() {
        val world = earlierAdmissionRun()
        val earlier = { entry: LedgerEntry ->
            (entry.event as? ResidualRecorded)?.occurrence?.residual == Residual.EarlierAdmission
        }
        assertTrue("the run records R-007/10", world.ledger.entries.any(earlier))
        val missing = world.ledger.entries.filterNot(earlier)
        assertRunFails("residuals: an R-007/10 decision records") { checkerOf(world, missing).check() }
    }

    @Test
    fun `residuals - an earlier admission after a death that held earlier-boot proof fails the run`() {
        val world = c2World(earlierBootLock(elapsedUntil = 130_000L), ModelClock(ModelClock.W0, 90_000L))
        // The first process takes proof at u = 90 s, before S = 100 s, and still holds it when it dies at u = 110 s.
        world.start(boot = BootId.Unknown)
        world.advance(20_000L)
        world.kill()
        world.start()
        assertFalse("no R-007/10 after proof", Residual.EarlierAdmission in world.restartResiduals)
        val entries = world.ledger.entries
        val known = entries.indexOfLast { (it.event as? BootIdRead)?.result is BootId.Known }
        // Without proof, the known boot ID would remove the 20 s that rule d keeps at u = 110 s.
        val forged = ResidualRecorded(ResidualOccurrence(Residual.EarlierAdmission, 1, entries = 1, delayMs = 20_000L))
        val withForged = entries.toMutableList().apply { add(known + 1, entries[known].copy(event = forged)) }
        checkerOf(world, entries).check()
        assertRunFails("residuals: an earlier admission follows") { checkerOf(world, withForged).check() }
    }

    @Test
    fun `a design context refuses every read and command after its hook returns`() {
        val kept = mutableListOf<Pair<DesignContext, PinOperation>>()
        val c2 = C2Design()
        val keeping = object : AdmissionDesign by c2 {
            override fun admit(context: DesignContext, operation: PinOperation) {
                kept += context to operation
                c2.admit(context, operation)
            }
        }
        val world = ModelWorld(C0) { keeping }
        world.start().admitPin()
        val entries = world.ledger.entries.toList()
        val (context, operation) = kept.single()
        val uses = listOf<(DesignContext) -> Unit>(
            { it.memory },
            { it.bootId },
            { it.wallMs },
            { it.elapsedMs },
            { it.ownsMemory(operation) },
            { it.reserve(operation, C0) },
            { it.install(C0, operation) },
            { it.armRetry(Mutation(1, MutationKind.Reservation, ONE, operation.id, 0)) },
            { it.claimCheck(operation) },
            { it.acceptWrong(operation, count = 1, triggered = false) },
            { it.acceptCorrect(operation) },
            { it.discard(operation) },
            { it.reportStorageUnavailable(operation) },
            { it.endWithoutResult(operation) },
        )
        uses.forEach { use -> assertThrows(IllegalStateException::class.java) { use(context) } }
        assertEquals("the refused reads and commands leave the ledger unchanged", entries, world.ledger.entries)
    }

    @Test
    fun `memory - a run without one of its installs fails the run`() {
        val runs = mapOf(
            "read, reservation, and reset" to resetRun(),
            "expiry" to expiryRun(),
            "replacement" to replacementRun(complete = true),
        )
        runs.forEach { (label, world) ->
            val entries = world.ledger.entries
            val installs = entries.indices.filter { entries[it].event is MemoryInstalled }
            assertTrue("$label: the run installs records", installs.isNotEmpty())
            checkerOf(world, entries).check()
            installs.forEach { index ->
                val without = entries.filterIndexed { position, _ -> position != index }
                assertRunFails("memory") { checkerOf(world, without).check() }
            }
        }
    }

    @Test
    fun `memory - a run without its installs and without the residual that they show fails the run`() {
        val debit = c2World(C4)
        debit.start().admitPin()
        debit.live.completeWrite(WriteEnd.ReturnFalse)
        debit.kill()
        val cases = mapOf(earlierAdmissionRun() to Residual.EarlierAdmission, debit to Residual.MemoryOnlyDebit)
        cases.forEach { (world, residual) ->
            val withoutInstalls = world.ledger.entries.filterNot { entry ->
                val event = entry.event
                event is MemoryInstalled || (event as? ResidualRecorded)?.occurrence?.residual == residual
            }
            assertRunFails("memory") { checkerOf(world, withoutInstalls).check() }
        }
    }

    @Test
    fun `memory - a record without its install, or an install without its cause, fails the run`() {
        val accepted = checkRunning() + CheckReturned(1, true) + Accepted(1, correct = true) + Session(1)
        val ledgers = listOf(
            listOf(ProcessStarted, Step(Readiness.Loading, C0, 0L)),
            started(C0) + MemoryInstalled(ONE, owner = null),
            started(C0) + MemoryInstalled(C0, owner = null) + Step(Readiness.Ready, C0, 0L, 0L, 0),
            admitted() + MemoryInstalled(ONE, owner = 2),
            accepted + ResetInMemory(1),
        )
        ledgers.forEach { events -> assertRunFails("memory") { checkerOf(events).check() } }
    }

    @Test
    fun `steps - a step whose amounts differ from what D5 and the step's readiness give fails the run`() {
        val locked = lockedOutRun()
        val replacing = replacementRun(complete = false)
        val lockedEnd = locked.ledger.entries.last()
        val lockedStep = lockedEnd.event as Step
        val replacingStep = replacing.ledger.entries.last().event as Step
        assertEquals("the run without a record ends in Replacing", Readiness.Replacing, replacingStep.readiness)
        val earlyExpiry = lockedStep.copy(
            readiness = Readiness.Ready,
            memory = lockedStep.memory?.copy(deadline = null),
            remainingMs = 0L,
            lockEnd = lockedEnd.elapsedMs,
        )
        val changes = listOf(
            locked to lockedStep.copy(remainingMs = lockedStep.remainingMs + 1),
            locked to lockedStep.copy(lockEnd = lockedStep.lockEnd?.plus(1)),
            locked to lockedStep.copy(enforcedCount = Policy.CAP),
            locked to lockedStep.copy(readiness = Readiness.Ready),
            locked to earlyExpiry,
            replacing to replacingStep.copy(lockEnd = replacingStep.lockEnd?.plus(1)),
            replacing to replacingStep.copy(enforcedCount = 5),
            replacing to replacingStep.copy(readiness = Readiness.Loading),
        )
        changes.forEach { (world, step) ->
            val entries = world.ledger.entries
            val changed = entries.dropLast(1) + entries.last().copy(event = step)
            assertRunFails("steps") { checkerOf(world, changed).check() }
        }
    }

    @Test
    fun `steps - a Ready step that keeps the deadline of the ended lock fails the run`() {
        val expired = expiredRun()
        val entries = expired.ledger.entries
        val stepIndex = entries.indexOfLast { it.event is Step }
        val step = entries[stepIndex].event as Step
        assertEquals("the lock ends in Ready", Readiness.Ready, step.readiness)
        val locked = expired.ledger.events<MemoryInstalled>().last().record
        val kept = entries.toMutableList()
            .apply { set(stepIndex, get(stepIndex).copy(event = step.copy(memory = locked))) }
        val writeIndex = kept.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Expiry }
        val withoutWrite = kept.toMutableList().apply { removeAt(writeIndex) }
        val failure = "steps: a Ready step shows the record in memory without a deadline (section 1.8)"
        listOf(kept, withoutWrite).forEach { forged -> assertRunFails(failure) { checkerOf(expired, forged).check() } }
    }

    @Test
    fun `steps - a step that keeps the lock time of rule d in Ready, without the earlier admission, fails the run`() {
        val world = earlierAdmissionRun()
        val entries = world.ledger.entries
        val known = entries.indexOfLast { (it.event as? BootIdRead)?.result is BootId.Known }
        val after = (known + 1 until entries.size).first { entries[it].event is Step }
        val step = entries[after].event as Step
        // Rule d keeps 5 s at u = 35 s. The changed step shows them in Ready, so no lock time seems removed.
        val ruleD = step.copy(remainingMs = 5_000L, lockEnd = step.lockEnd?.plus(5_000L))
        val changed = entries.toMutableList().apply { set(after, get(after).copy(event = ruleD)) }
            .filterNot { (it.event as? ResidualRecorded)?.occurrence?.residual == Residual.EarlierAdmission }
        assertRunFails("steps") { checkerOf(world, changed).check() }
    }

    @Test
    fun `steps - a step whose readiness or remaining time the ledger does not give fails the run`() {
        val readyBeforeRead = listOf(ProcessStarted, Step(Readiness.Ready, null, 0L, lockEnd = 0L)) +
            Admitted(1, OperationKind.Pin)
        assertRunFails("steps") { checkerOf(readyBeforeRead).check() }
        val locked = lockedOutRun()
        val lockedEntries = locked.ledger.entries
        val lockedStep = lockedEntries.last().event as Step
        val loading = lockedStep.copy(readiness = Readiness.Loading, lockEnd = null, enforcedCount = null)
        val loadingEntries = lockedEntries.dropLast(1) + lockedEntries.last().copy(event = loading)
        assertRunFails("steps") { checkerOf(locked, loadingEntries).check() }
        // A C4 reservation returns false, and the inputs then make the process Unavailable before it dies.
        val debit = c2World(C4)
        debit.start().admitPin()
        debit.live.completeWrite(WriteEnd.ReturnFalse)
        debit.live.supplyInputs(Compatibility.CannotComplete, Credentials.Configured)
        debit.kill()
        val entries = debit.ledger.entries
        val stepIndex = entries.indexOfLast { it.event is Step }
        val debitIndex = entries.indexOfFirst {
            (it.event as? ResidualRecorded)?.occurrence?.residual == Residual.MemoryOnlyDebit
        }
        val step = entries[stepIndex].event as Step
        val residual = entries[debitIndex].event as ResidualRecorded
        assertEquals("the last step is Unavailable", Readiness.Unavailable, step.readiness)
        val longer = residual.occurrence.copy(delayMs = residual.occurrence.delayMs + 1)
        val longerDebit = residual.copy(occurrence = longer)
        val changed = entries.toMutableList().apply {
            set(stepIndex, get(stepIndex).copy(event = step.copy(remainingMs = step.remainingMs + 1)))
            set(debitIndex, get(debitIndex).copy(event = longerDebit))
        }
        checkerOf(debit, entries).check()
        assertRunFails("steps") { checkerOf(debit, changed).check() }
    }

    @Test
    fun `lifecycle - an event while no process runs or with an earlier generation, or a second start, fails the run`() {
        val blockage = ResidualRecorded(ResidualOccurrence(Residual.StorageBlockage, 1, entries = null))
        val afterDeath = listOf(ProcessStarted, blockage, ProcessDied, Step(Readiness.Loading, null, 0L))
        listOf(afterDeath, listOf(ProcessStarted, ProcessStarted)).forEach { events ->
            assertRunFails("lifecycle") { checkerOf(events).check() }
        }
        val world = c2World()
        world.start()
        world.kill()
        world.start()
        val entries = world.ledger.entries
        val earlierGeneration = entries.last().copy(generation = 1)
        assertRunFails("lifecycle") { checkerOf(world, entries + earlierGeneration).check() }
    }

    @Test
    fun `a process that died adds nothing to the ledger and takes no IDs`() {
        val world = c2World()
        val dead = world.start()
        world.kill()
        val calls = listOf<() -> Unit>(
            { dead.tick() },
            { dead.supplyInputs(Compatibility.Compatible, Credentials.Configured) },
            { dead.submitPin() },
        )
        calls.forEach { call -> assertThrows(IllegalStateException::class.java) { call() } }
        val running = world.start()
        val entries = world.ledger.entries.toList()
        calls.forEach { call -> assertThrows(IllegalStateException::class.java) { call() } }
        assertEquals("the refused calls of the dead process leave the ledger unchanged", entries, world.ledger.entries)
        assertEquals("the running process gets the first operation ID", 1, running.submitPin())
    }

    @Test
    fun `a design hook called after its context closed changes nothing in the run`() {
        val kept = mutableListOf<Pair<DesignContext, PinOperation>>()
        val c2 = C2Design()
        val keeping = object : AdmissionDesign by c2 {
            override fun admit(context: DesignContext, operation: PinOperation) {
                kept += context to operation
                c2.admit(context, operation)
            }
        }
        val world = ModelWorld(C0) { keeping }
        val process = world.start()
        process.admitPin()
        val (context, operation) = kept.single()
        val call = WriteCall(1, Mutation(1, MutationKind.Reservation, ONE, operation.id, 0), retry = false)
        val hooks = listOf<() -> Unit>(
            { c2.admit(context, operation) },
            { c2.onWriteReturned(context, operation, call, result = false) },
            { c2.onCheckReturned(context, operation.copy(reservation = ONE), correct = false) },
            { c2.ownsLock(context, operation) },
        )
        hooks.forEach { hook -> assertThrows(IllegalStateException::class.java) { hook() } }
        process.completeWrite(WriteEnd.ReturnTrue)
        assertEquals("the reservation that returns true starts one check", 1, world.entries())
    }

    @Test
    fun `residuals - an unsettled operation without a pending storage call leaves no storage blockage`() {
        val world = c2World(C0)
        val process = world.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue) // the reservation commits, and the check runs at the death
        world.kill()
        assertFalse("the run records no storage blockage", Residual.StorageBlockage in world.restartResiduals)
        val entries = world.ledger.entries
        val died = entries.indexOfLast { it.event is ProcessDied }
        val blockage = ResidualRecorded(ResidualOccurrence(Residual.StorageBlockage, 1, entries = null))
        val withBlockage = entries.toMutableList().apply { add(died, get(died).copy(event = blockage)) }
        assertRunFails("residuals") { checkerOf(world, withBlockage).check() }
    }

    @Test
    fun `residuals - a known boot ID before the record read records the earlier admission at the read`() {
        val world = c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L))
        world.start(boot = BootId.Unknown)
        world.kill()
        val process = world.start(boot = null, readRecord = false)
        process.bootResult(world.bootId)
        process.readRecord()
        val earlier = ResidualOccurrence(Residual.EarlierAdmission, 1, entries = 1, delayMs = 5_000L)
        assertEquals("the read records the 5 s that rule d kept", listOf(earlier), world.occurrences)
        val missing = world.ledger.entries.filterNot { it.event is ResidualRecorded }
        assertRunFails("residuals: an R-007/10 decision records") { checkerOf(world, missing).check() }
    }

    @Test
    fun `residuals - a known boot ID while a provider check cannot complete records the earlier admission`() {
        val cases = listOf(
            Triple("the first boot-ID result", false, false),
            Triple("a retry before the first trusted step", true, false),
            Triple("a retry after a trusted step", true, true),
        )
        cases.forEach { (case, retry, trustedFirst) ->
            val world = c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L))
            world.start(boot = BootId.Unknown)
            world.kill()
            if (!trustedFirst) world.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured)
            val process = world.start(boot = if (retry) BootId.Unknown else world.bootId)
            if (trustedFirst) {
                world.supplyProviderResults(Compatibility.CannotComplete, Credentials.Configured)
                process.checkProviders()
            }
            if (retry) process.bootResult(world.bootId)
            assertEquals("$case: the process is Unavailable", Readiness.Unavailable, process.readiness())
            val earlier = ResidualOccurrence(Residual.EarlierAdmission, 1, entries = 1, delayMs = 5_000L)
            val expected = listOf(ResidualRecorded(earlier, insideGeneration = trustedFirst))
            val recorded = world.ledger.events<ResidualRecorded>()
            assertEquals("$case: the decision records the 5 s that rule d kept", expected, recorded)
            val missing = world.ledger.entries.filterNot { it.event is ResidualRecorded }
            val flipped = world.ledger.entries.map { entry ->
                val residual = entry.event as? ResidualRecorded
                val changed = residual?.copy(insideGeneration = !residual.insideGeneration)
                if (changed == null) entry else entry.copy(event = changed)
            }
            listOf(missing, flipped).forEach { changed ->
                assertRunFails("residuals: an R-007/10 decision records") { checkerOf(world, changed).check() }
            }
        }
    }

    @Test
    fun `D5 - a second boot-ID result after a known one, or a changed known ID without a reboot, fails the run`() {
        val blockage = ResidualRecorded(ResidualOccurrence(Residual.StorageBlockage, 1, entries = null))
        val otherBoot = BootId.Known("boot-2")
        val ledgers = listOf(
            listOf(ProcessStarted, BootIdRead(BootId.Unknown), BootIdRead(KNOWN), BootIdRead(BootId.Unknown)),
            listOf(ProcessStarted, BootIdRead(KNOWN), blockage, ProcessDied, ProcessStarted, BootIdRead(otherBoot)),
        )
        ledgers.forEach { events -> assertRunFails("D5: a known boot ID") { checkerOf(events).check() } }
        val rebooted = listOf(
            ProcessStarted,
            BootIdRead(KNOWN),
            blockage,
            ProcessDied,
            KernelRebooted(otherBoot),
            ProcessStarted,
            BootIdRead(otherBoot),
        )
        checkerOf(rebooted).check()
    }

    @Test
    fun `D5 - an entry with a negative elapsed realtime fails the run`() {
        val world = resetRun()
        val negative = world.ledger.entries.toMutableList().apply { set(0, get(0).copy(elapsedMs = -1L)) }
        assertRunFails("D5: the elapsed realtime is not negative") { checkerOf(world, negative).check() }
    }

    /** Operation 1 reserves count 1 at C0 and is accepted as correct, which resets memory to count 0. */
    private fun resetRun(): ModelWorld {
        val world = c2World()
        val process = world.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(pin, correct = true)
        return world
    }

    /** The stored lock of count 5 has ended, and its expiry write returns true. */
    private fun expiryRun(): ModelWorld {
        val world = c2World(LockoutRecord(5, Deadline(ModelClock.W0, ModelClock.E0, KNOWN)))
        world.start().completeWrite(WriteEnd.ReturnTrue)
        return world
    }

    /** Storage holds no record, so the process is Replacing. With [complete], its replacement write returns true. */
    private fun replacementRun(complete: Boolean): ModelWorld {
        val world = c2World(stored = null)
        val process = world.start()
        if (complete) process.completeWrite(WriteEnd.ReturnTrue)
        return world
    }

    /** The lock of [lockedOutRun] ends, so the process observes its expiry and submits the expiry write. */
    private fun expiredRun(): ModelWorld {
        val world = lockedOutRun()
        world.advance(Policy.BASE_MS)
        return world
    }

    /** A wrong PIN at C4 reaches the threshold, and the process ends LockedOut. */
    private fun lockedOutRun(): ModelWorld {
        val world = c2World(C4)
        val process = world.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(pin, correct = false)
        assertEquals("the run ends LockedOut", Readiness.LockedOut, process.readiness())
        return world
    }

    /** A restart without a known boot ID or proof at u = 35 s, after which the known boot ID removes 5 s (R-007/10). */
    private fun earlierAdmissionRun(): ModelWorld {
        val world = c2World(earlierBootLock(elapsedUntil = 40_000L), ModelClock(ModelClock.W0, 35_000L))
        world.start(boot = BootId.Unknown)
        world.kill()
        world.start()
        return world
    }

    /** A copy of the ledger of [world] with residual entry [index] changed fails, for each change. */
    private fun assertChangedResidualFails(world: ModelWorld, index: Int) {
        val entries = world.ledger.entries
        val recorded = entries[index].event as ResidualRecorded
        val occurrence = recorded.occurrence
        val changes = listOf(
            recorded.copy(occurrence = occurrence.copy(restart = occurrence.restart + 1)),
            recorded.copy(occurrence = occurrence.copy(capacity = occurrence.capacity + 1)),
            recorded.copy(occurrence = occurrence.copy(delayMs = occurrence.delayMs + 1)),
            recorded.copy(insideGeneration = !recorded.insideGeneration),
        )
        changes.forEach { changed ->
            val tampered = entries.toMutableList().apply { set(index, get(index).copy(event = changed)) }
            assertRunFails("residuals") { checkerOf(world, tampered).check() }
        }
    }

    /** A checker of [entries] on the initial record of [world]. */
    private fun checkerOf(world: ModelWorld, entries: List<LedgerEntry>): InvariantChecker =
        InvariantChecker(ModelLedger.copyOf(world.ledger.initialRecord, entries))

    @Test
    fun `invariant 6 - a wrong-PIN event or LOCKOUT_TRIGGERED without an accepted wrong result fails the run`() {
        listOf(WrongPinEvent(1, 5), LockoutTriggered(1)).forEach { event ->
            val events = confirmedReservation() + VerifierEntry(1) + event
            assertRunFails("invariant 6") { checkerOf(events).check() }
        }
    }

    @Test
    fun `I5 - a wrong-PIN event with an incorrect count, or a missing or extra LOCKOUT_TRIGGERED, fails the run`() {
        val variants = listOf(
            C4 to wrongResult(count = 2, triggered = true),
            C4 to wrongResult(count = 5, triggered = false),
            C0 to wrongResult(count = 1, triggered = true),
        )
        variants.forEach { (stored, design) ->
            val process = ModelWorld(stored, designFactory = design).start()
            val pin = process.admitPin()
            process.completeWrite(WriteEnd.ReturnTrue)
            assertRunFails("I5") { process.returnCheck(pin, correct = false) }
        }
    }

    @Test
    fun `I5 - an accepted wrong result without its wrong-PIN event, or with a second one, fails the run`() {
        val wrong = checkRunning() + CheckReturned(1, false) + Accepted(1, correct = false)
        val cases = listOf(
            wrong + Step(Readiness.Ready, ONE, 0L),
            wrong + WrongPinEvent(1, 1) + WrongPinEvent(1, 1),
        )
        cases.forEach { events -> assertRunFails("I5") { checkerOf(events).check() } }
    }

    @Test
    fun `D2 - an admission in a readiness other than Ready fails the run`() {
        assertRunFails("D2") { checkerOf(listOf(ProcessStarted, Admitted(1, OperationKind.Pin))).check() }
        val locked = lockedOutRun()
        val admission = locked.ledger.entries.last().copy(event = Admitted(2, OperationKind.Pin))
        assertRunFails("D2") { checkerOf(locked, locked.ledger.entries + admission).check() }
    }

    @Test
    fun `D2 - a denial in Ready with no unsettled PIN operation, or that names LockedOut, fails the run`() {
        listOf(Readiness.Ready, Readiness.LockedOut).forEach { readiness ->
            val events = started(C0) + Denied(OperationKind.Pin, readiness)
            assertRunFails("D2: a denial") { checkerOf(events).check() }
        }
        val busy = c2World().start()
        busy.admitPin()
        assertEquals("a PIN request while a PIN operation is unsettled gets no operation", null, busy.submitPin())
    }

    @Test
    fun `invariant 7 - an accepted success without a session in its step fails the run`() {
        val accepted = confirmedReservation() + VerifierEntry(1) + CheckReturned(1, true) + Accepted(1, correct = true)
        val events = accepted + Step(Readiness.Ready, ONE, 0L)
        assertRunFails("invariant 7") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 7 - a session without an accepted success, or a second session, fails the run`() {
        val correct = checkRunning() + CheckReturned(1, true) + Accepted(1, correct = true)
        val cases = listOf(
            checkRunning() + Session(1),
            checkRunning() + CheckReturned(1, false) + Accepted(1, correct = false) + Session(1),
            correct + Session(1) + MemoryInstalled(C0, owner = null) + ResetInMemory(1) + Session(1),
        )
        cases.forEach { events -> assertRunFails("invariant 7") { checkerOf(events).check() } }
    }

    @Test
    fun `I6 - a missing, unrequested, or second reset in memory fails the run`() {
        val correct = checkRunning() + CheckReturned(1, true) + Accepted(1, correct = true) + Session(1)
        val wrong = checkRunning() + CheckReturned(1, false) + Accepted(1, correct = false) + WrongPinEvent(1, 1)
        val cases = listOf(
            correct + Step(Readiness.Ready, C0, 0L),
            wrong + ResetInMemory(1),
            correct + MemoryInstalled(C0, owner = null) + ResetInMemory(1) + ResetInMemory(1),
        )
        cases.forEach { events -> assertRunFails("I6") { checkerOf(events).check() } }
    }

    @Test
    fun `ledger - a failure that a caller catches fails every later check`() {
        val changedRetry = WriteSubmitted(2, 1, MutationKind.Reservation, LockoutRecord(2), 1, retry = true)
        val events = admitted() + reservation() + listOf(
            changedRetry,
            WriteCommitted(1, ONE),
            WriteReturned(1, true, current = true),
            WriteCommitted(2, LockoutRecord(2)),
        )
        val checker = checkerOf(events)
        val first = assertThrows(AssertionError::class.java) { checker.check() }
        val named = first.message.orEmpty().startsWith("invariant 5")
        assertTrue("the first check names invariant 5: ${first.message}", named)
        val again = assertThrows(AssertionError::class.java) { checker.check() }
        assertSame("the second check repeats the first failure", first, again)
    }

    @Test
    fun `ledger - a design hook cannot run the check of its world while its action runs`() {
        lateinit var world: ModelWorld
        var hookCheck: Throwable? = null
        world = ModelWorld(C0) {
            object : AdmissionDesign by C2Design() {
                override fun admit(context: DesignContext, operation: PinOperation) {
                    context.reserve(operation, ONE)
                    context.claimCheck(operation) // before the reservation returned true
                    hookCheck = runCatching { world.afterStep() }.exceptionOrNull()
                }
            }
        }
        val process = world.start()
        assertRunFails("invariant 1") { process.submitPin() }
        assertTrue("the world refuses a check called from the hook: $hookCheck", hookCheck is IllegalStateException)
    }

    @Test
    fun `accepted results - a wrong PIN accepted as correct fails the run`() {
        val process = ModelWorld(C4) { acceptEveryPinAsCorrect() }.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        assertRunFails("the accepted result") { process.returnCheck(pin, correct = false) }
    }

    @Test
    fun `row 3 - a check that starts for a cancelled operation fails the run`() {
        val process = ModelWorld(C0) { checkInactiveOperation() }.start()
        val pin = process.admitPin()
        process.cancel(pin)
        assertRunFails("row 3: no check starts for inactive operation $pin") {
            process.completeWrite(WriteEnd.ReturnTrue)
        }
    }

    @Test
    fun `D2 refinement 2 - an invalidation of the lock owner by its own lock fails the run`() {
        val process = ModelWorld(C4) { disownLock() }.start()
        val pin = process.admitPin()
        assertRunFails("D2 refinement 2: operation $pin is not invalidated by its own lock") {
            process.completeWrite(WriteEnd.ReturnTrue)
        }
    }

    @Test
    fun `D2 refinement 2 - a cancellation or a credential replacement still ends the lock owner`() {
        val ends = listOf(
            "cancellation" to { process: ModelProcess, pin: Int -> process.cancel(pin) },
            "credential replacement" to { process: ModelProcess, _: Int -> process.replaceCredentials() },
        )
        ends.forEach { (label, end) ->
            val process = c2World(C4).start()
            val pin = process.admitPin()
            process.completeWrite(WriteEnd.ReturnTrue)
            end(process, pin)
            assertFalse("$label: the lock owner is no longer active", process.operation(pin).active)
            assertEquals("$label: the lock of the owner still holds", Readiness.LockedOut, process.readiness())
        }
    }

    @Test
    fun `invariant 3 - a result accepted for a cancelled operation fails the run`() {
        val process = ModelWorld(C0) { acceptCancelledResult() }.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.cancel(pin)
        assertRunFails("invariant 3") { process.returnCheck(pin, correct = false) }
    }

    @Test
    fun `invariant 3 - a storage-unavailable result for a cancelled operation fails the run`() {
        val events = admitted() + reservation() + CancelRequested(1) + Cancelled(1) +
            WriteReturned(1, result = false, current = true) + StorageUnavailable(1)
        assertRunFails("invariant 3: inactive operation 1 gets no result") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 2 - a second storage-unavailable result for one operation fails the run`() {
        val events = failedReservation() + StorageUnavailable(1) + StorageUnavailable(1)
        assertRunFails("invariant 2") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 3 - a result for an operation of replaced credentials fails the run`() {
        val events = confirmedReservation() + VerifierEntry(1) + CredentialsReplaced(2) + CheckReturned(1, false) +
            Accepted(1, correct = false)
        assertRunFails("invariant 3") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 3 - a cancellation without its request, or an invalidation without a cause, fails the run`() {
        val world = c2World()
        val process = world.start()
        val pin = process.admitPin()
        process.cancel(pin)
        process.completeWrite(WriteEnd.ReturnTrue)
        val entries = world.ledger.entries
        checkerOf(world, entries).check()
        val withoutRequest = entries.filterNot { it.event is CancelRequested }
        val cancellation = "invariant 3: the cancellation of operation $pin follows the request"
        assertRunFails(cancellation) { checkerOf(world, withoutRequest).check() }
        val invalidation = "invariant 3: the action that invalidates [$pin] without a credential replacement"
        listOf(withoutRequest, entries).forEach { kept ->
            val invalidated = kept.map { if (it.event is Cancelled) it.copy(event = Invalidated(pin)) else it }
            assertRunFails(invalidation) { checkerOf(world, invalidated).check() }
        }
    }

    @Test
    fun `invariant 3 - a cancellation or an invalidation of an operation that is not active fails the run`() {
        val notAdmitted = 99
        val ready = c2World()
        ready.start()
        val replacement = CredentialsReplaced(ready.credentialGeneration + 1)
        val cancelled = c2World()
        val cancelling = cancelled.start()
        cancelling.cancel(cancelling.admitPin())
        val replaced = c2World()
        val replacing = replaced.start()
        replacing.admitPin()
        replacing.replaceCredentials()
        val unavailable = c2World()
        unavailable.start().admitPin()
        unavailable.live.completeWrite(WriteEnd.ReturnFalse)
        val accepted = lockedOutRun()
        val cases = listOf(
            Triple("cancelled", ready, withLastStep(ready, CancelRequested(notAdmitted), Cancelled(notAdmitted))),
            Triple("invalidated", ready, withLastStep(ready, replacement, Invalidated(notAdmitted))),
            Triple("cancelled", cancelled, repeated(cancelled) { it is Cancelled }),
            Triple("invalidated", replaced, repeated(replaced) { it is Invalidated }),
            Triple("cancelled", accepted, cancellationOf(accepted)),
            Triple("cancelled", unavailable, cancellationOf(unavailable)),
        )
        cases.forEach { (effect, world, entries) ->
            val operation = if (world === ready) notAdmitted else pinOf(world)
            assertRunFails("invariant 3: the $effect operation $operation is active") {
                checkerOf(world, entries).check()
            }
        }
    }

    /** The PIN operation that [world] admitted. */
    private fun pinOf(world: ModelWorld): Int = world.ledger.events<Admitted>().single().operation

    /** The ledger of [world] with one action of [events] added, closed by a copy of the last step. */
    private fun withLastStep(world: ModelWorld, vararg events: ModelEvent): List<LedgerEntry> =
        withActions(world, events.toList() + world.ledger.events<Step>().last())

    /** The last step of [world] before the action in which the check of its PIN operation returns. */
    private fun stepBeforeCheckReturn(world: ModelWorld): Step {
        val entries = world.ledger.entries
        val returned = entries.indexOfFirst { it.event is CheckReturned }
        return entries.subList(0, returned).last { it.event is Step }.event as Step
    }

    /** The ledger of [world] with [actions] added right before the action in which the check of its PIN returns. */
    private fun beforeCheckReturn(world: ModelWorld, vararg actions: List<ModelEvent>): List<LedgerEntry> {
        val entries = world.ledger.entries
        val start = entries.indexOfFirst { it.event is CheckReturned } - 1
        val added = actions.flatMap { listOf(ActionStarted) + it }.map { entries[start].copy(event = it) }
        return entries.toMutableList().apply { addAll(start, added) }
    }

    /** The ledger of [world] with an added action that cancels the PIN operation of [world]. */
    private fun cancellationOf(world: ModelWorld): List<LedgerEntry> =
        withLastStep(world, CancelRequested(pinOf(world)), Cancelled(pinOf(world)))

    /** The ledger of [world] with the first entry whose event matches [predicate] given twice. */
    private fun repeated(world: ModelWorld, predicate: (ModelEvent) -> Boolean): List<LedgerEntry> {
        val entries = world.ledger.entries
        val index = entries.indexOfFirst { predicate(it.event) }
        return entries.toMutableList().apply { add(index + 1, entries[index]) }
    }

    @Test
    fun `writes - an early or second expiry write, or one without the cleared record, fails the run`() {
        val locked = lockedOutRun()
        val lockedStep = locked.ledger.events<Step>().last()
        val early = newWrite(locked, MutationKind.Expiry, checkNotNull(lockedStep.memory).copy(deadline = null))
        val earlyFailure = "writes: the step of expiry write ${early.seq} first shows the expiry"
        assertRunFails(earlyFailure) { checkerOf(locked, withActions(locked, listOf(early, lockedStep))).check() }
        val expired = expiredRun()
        val entries = expired.ledger.entries
        checkerOf(expired, entries).check()
        val index = entries.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Expiry }
        val expiry = entries[index].event as WriteSubmitted
        val second = expiry.copy(seq = expiry.seq + 1, mutation = expiry.mutation + 1)
        val twice = entries.toMutableList().apply { add(index + 1, get(index).copy(event = second)) }
        val bothWrites = listOf(expiry.seq, second.seq)
        val secondFailure = "writes: one expiry gives at most one expiry write, not writes $bothWrites"
        assertRunFails(secondFailure) { checkerOf(expired, twice).check() }
        val higher = expiry.copy(payload = expiry.payload.copy(count = expiry.payload.count + 1))
        val forged = entries.toMutableList().apply { set(index, get(index).copy(event = higher)) }
        val payloadFailure = "writes: expiry write ${expiry.seq} carries the installed record with its deadline cleared"
        assertRunFails(payloadFailure) { checkerOf(expired, forged).check() }
    }

    @Test
    fun `writes - an expiry or replacement write that names an operation fails the run`() {
        val expired = expiredRun()
        val pin = expired.ledger.events<Admitted>().last().operation
        val entries = expired.ledger.entries
        val index = entries.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Expiry }
        val expiry = entries[index].event as WriteSubmitted
        val ownedExpiry = entries.toMutableList()
            .apply { set(index, get(index).copy(event = expiry.copy(operation = pin))) }
        val expiryFailure = "writes: expiry write ${expiry.seq} names no operation"
        assertRunFails(expiryFailure) { checkerOf(expired, ownedExpiry).check() }
        val invalid = c2World()
        val process = invalid.start()
        val replacedPin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(replacedPin, correct = false)
        process.supplyRecordInput(RecordInput.Invalid)
        assertEquals("an invalid record gives Replacing", Readiness.Replacing, process.readiness())
        val invalidEntries = invalid.ledger.entries
        checkerOf(invalid, invalidEntries).check()
        val at = invalidEntries.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Replacement }
        val replacement = invalidEntries[at].event as WriteSubmitted
        val owned = invalidEntries.toMutableList()
            .apply { set(at, get(at).copy(event = replacement.copy(operation = replacedPin))) }
        val failure = "writes: replacement write ${replacement.seq} names no operation"
        assertRunFails(failure) { checkerOf(invalid, owned).check() }
    }

    @Test
    fun `writes - a replacement outside Replacing, or with a record other than the D1 record, fails the run`() {
        val replacing = replacementRun(complete = false)
        val entries = replacing.ledger.entries
        checkerOf(replacing, entries).check()
        val index = entries.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Replacement }
        val replacement = entries[index].event as WriteSubmitted
        val d1Record = replacement.payload
        val deadline = checkNotNull(d1Record.deadline)
        val laterWall = d1Record.copy(deadline = deadline.copy(wallUntil = deadline.wallUntil + 1))
        val payloadFailure = "writes: replacement write ${replacement.seq} carries count 11"
        listOf(d1Record.copy(count = 0), laterWall).forEach { record ->
            val forged = entries.toMutableList()
                .apply { set(index, get(index).copy(event = replacement.copy(payload = record))) }
            assertRunFails(payloadFailure) { checkerOf(replacing, forged).check() }
        }
        val locked = lockedOutRun()
        val lockedStep = locked.ledger.events<Step>().last()
        val elapsedMs = locked.ledger.entries.last().elapsedMs
        val payload = LockoutRecord(Policy.CAP, Policy.deadline(Policy.CAP, ModelClock.W0, elapsedMs, KNOWN))
        val outside = newWrite(locked, MutationKind.Replacement, payload)
        val outsideFailure = "writes: the action of replacement write ${outside.seq} ends in Replacing"
        assertRunFails(outsideFailure) { checkerOf(locked, withActions(locked, listOf(outside, lockedStep))).check() }
    }

    @Test
    fun `writes - an expiry write while a D1 replacement is pending fails the run`() {
        val world = c2World(C4)
        val process = world.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.supplyRecordInput(RecordInput.Invalid)
        val cleared = world.ledger.events<MemoryInstalled>().last().record.copy(deadline = null)
        val expiry = newWrite(world, MutationKind.Expiry, cleared)
        val step = world.ledger.events<Step>().last().copy(memory = cleared)
        val message = "writes: expiry write ${expiry.seq} comes while no replacement is pending"
        assertRunFails(message) { checkerOf(world, withActions(world, listOf(expiry, step))).check() }
    }

    @Test
    fun `D2 point 7 - a fingerprint admission for a PIN-change confirmation fails the run`() {
        val events = started(C0) + Admitted(1, OperationKind.Fingerprint, Caller.SelfGate, Purpose.PIN_CHANGE)
        val message = "D2 point 7: no fingerprint prompt is admitted for a PIN-change confirmation"
        assertRunFails(message) { checkerOf(events).check() }
    }

    @Test
    fun `writes - a second replacement while the first is pending fails the run`() {
        val replacing = replacementRun(complete = false)
        checkerOf(replacing, replacing.ledger.entries).check()
        val first = replacing.ledger.events<WriteSubmitted>().single { it.kind == MutationKind.Replacement }
        val second = newWrite(replacing, MutationKind.Replacement, first.payload)
        val replacingStep = replacing.ledger.events<Step>().last()
        val pending = "writes: replacement write ${second.seq} comes while no other replacement is pending"
        assertRunFails(pending) { checkerOf(replacing, withActions(replacing, listOf(second, replacingStep))).check() }
    }

    @Test
    fun `writes - a Replacing step without a pending D1 replacement fails the run`() {
        val replacing = replacementRun(complete = false)
        val forged = replacing.ledger.entries
            .filterNot { (it.event as? WriteSubmitted)?.kind == MutationKind.Replacement }
            .map { entry ->
                val step = entry.event as? Step
                if (step?.readiness == Readiness.Replacing) entry.copy(event = step.copy(lockEnd = null)) else entry
            }
        val failure = "writes: a Replacing step has a pending D1 replacement write (section 1.7)"
        assertRunFails(failure) { checkerOf(replacing, forged).check() }
    }

    @Test
    fun `writes - a reset write that does not follow its reset in memory, or with a count above 0, fails the run`() {
        val world = c2World(C4)
        val process = world.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(pin, correct = true)
        val entries = world.ledger.entries
        checkerOf(world, entries).check()
        val index = entries.indexOfFirst { (it.event as? WriteSubmitted)?.kind == MutationKind.Reset }
        val reset = entries[index].event as WriteSubmitted
        val counted = entries.toMutableList().apply { set(index, get(index).copy(event = reset.copy(payload = ONE))) }
        assertRunFails("writes: reset write ${reset.seq} carries count 0") { checkerOf(world, counted).check() }
        val locked = lockedOutRun()
        val lockedPin = locked.ledger.events<Admitted>().last().operation
        val uncaused = newWrite(locked, MutationKind.Reset, C0).copy(operation = lockedPin)
        val lockedStep = locked.ledger.events<Step>().last()
        val failure = "writes: reset write ${uncaused.seq} comes right after the reset in memory of its operation"
        assertRunFails(failure) { checkerOf(locked, withActions(locked, listOf(uncaused, lockedStep))).check() }
    }

    @Test
    fun `writes - a reservation that keeps the count, or that shortens the lock of the new count, fails the run`() {
        val keptCount = reserveWith { inMemory, _ -> inMemory }
        val shortLock = reserveWith { _, context ->
            LockoutRecord(5, Deadline(context.wallMs + 29_000L, context.elapsedMs + 29_000L, KNOWN))
        }
        listOf(C0 to keptCount, C4 to shortLock).forEach { (stored, design) ->
            val process = ModelWorld(stored) { design }.start()
            assertRunFails("writes: reservation write 1 carries the reservation of row 1") { process.submitPin() }
        }
    }

    @Test
    fun `writes - a reservation write without its PIN operation fails the run, even before any commit`() {
        val locked = lockedOutRun()
        val lockedStep = locked.ledger.events<Step>().last()
        val unnamed = newWrite(locked, MutationKind.Reservation, checkNotNull(lockedStep.memory).copy(deadline = null))
        val pending = ModelLedger.copyOf(locked.ledger.initialRecord, withActions(locked, listOf(unnamed, lockedStep)))
        val failure = "writes: reservation ${unnamed.seq} names its PIN operation"
        // A checker without the reservation rule of row 1, as for the faulty designs of the D3 cases, refuses it too.
        listOf(InvariantChecker(pending, reservationOf = null), InvariantChecker(pending)).forEach { checker ->
            assertRunFails(failure) { checker.check() }
        }
    }

    /** A first write of a new mutation of [kind] with [payload] and no operation, after every write of [world]. */
    private fun newWrite(world: ModelWorld, kind: MutationKind, payload: LockoutRecord): WriteSubmitted {
        val writes = world.ledger.events<WriteSubmitted>()
        return WriteSubmitted(writes.maxOf { it.seq } + 1, writes.maxOf { it.mutation } + 1, kind, payload, null, false)
    }

    /** The ledger of [world] with [actions] added, each one an action at the time and the cut of its last entry. */
    private fun withActions(world: ModelWorld, vararg actions: List<ModelEvent>): List<LedgerEntry> {
        val last = world.ledger.entries.last()
        return world.ledger.entries + actions.flatMap { listOf(ActionStarted) + it }.map { last.copy(event = it) }
    }

    @Test
    fun `isolated results - a session whose caller, target, or purpose differs from the request fails the run`() {
        val sessions = listOf(
            Session(1, Caller.Overlay, Purpose.SELF),
            Session(1, Caller.SelfGate, Purpose.protectedApp("com.example.bank")),
            Session(1, Caller.SelfGate, Purpose.PIN_CHANGE),
        )
        sessions.forEach { session ->
            val events = confirmedReservation() + VerifierEntry(1) + CheckReturned(1, true) +
                Accepted(1, correct = true) + session
            assertRunFails("the session of operation 1") { checkerOf(events).check() }
        }
    }

    @Test
    fun `invariant 4 - a write that lowers the stored count after a wrong PIN fails the run`() {
        val world = c2World(C4)
        val process = world.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(pin, correct = false)
        val entries = world.ledger.entries
        val writes = world.ledger.events<WriteSubmitted>()
        val seq = writes.maxOf { it.seq } + 1
        val lowering = WriteSubmitted(seq, writes.maxOf { it.mutation } + 1, MutationKind.Expiry, C0, null, false)
        val added = listOf(ActionStarted, lowering, WriteCommitted(seq, C0)).map { entries.last().copy(event = it) }
        assertRunFails("invariant 4") { checkerOf(world, entries + added).check() }
    }

    @Test
    fun `memory - an install at a retry of the reservation fails the run, and the design context refuses it`() {
        val world = ModelWorld(C4) { publishLateRetry() }
        val process = world.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        val thrown = assertThrows(IllegalStateException::class.java) { process.completeWrite(WriteEnd.ReturnTrue) }
        assertEquals("the design context refuses the install", INSTALL_REFUSED, thrown.message)
        val retry = WriteSubmitted(2, 1, MutationKind.Reservation, ONE, 1, retry = true)
        val events = failedReservation() + retry + WriteCommitted(2, ONE) +
            WriteReturned(2, result = true, current = true) + MemoryInstalled(ONE, owner = 1)
        assertRunFails("memory") { checkerOf(events).check() }
    }

    @Test
    fun `memory - a design context refuses a second install at the first return of the reservation write`() {
        val c2 = C2Design()
        val twice = object : AdmissionDesign by c2 {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                c2.onWriteReturned(context, operation, call, result)
                context.install(ONE, operation)
            }
        }
        val process = ModelWorld(C0) { twice }.start()
        process.admitPin()
        val thrown = assertThrows(IllegalStateException::class.java) { process.completeWrite(WriteEnd.ReturnTrue) }
        assertEquals("the design context refuses the second install", INSTALL_REFUSED, thrown.message)
    }

    @Test
    fun `invariant 8 - a retry after a write of its mutation that returned true fails the run`() {
        val retry = WriteSubmitted(2, 1, MutationKind.Reservation, ONE, 1, retry = true)
        assertRunFails("invariant 8") { checkerOf(confirmedReservation() + retry).check() }
    }

    @Test
    fun `invariant 8 - the latest mutation is the last one submitted, even when its ID is smaller`() {
        val world = expiryThenReservation()
        world.live.completeWrite(WriteEnd.ReturnFalse) // the reservation
        val newerWithSmallerId = swappedMutations(world)
        checkerOf(world, newerWithSmallerId).check()
        val returned = newerWithSmallerId.indexOfLast { it.event is WriteReturned }
        val currentReturn = newerWithSmallerId[returned].event as WriteReturned
        val notCurrent = newerWithSmallerId.toMutableList().apply {
            set(returned, get(returned).copy(event = currentReturn.copy(current = false)))
        }
        assertRunFails("invariant 8") { checkerOf(world, notCurrent).check() }
    }

    @Test
    fun `invariant 8 - a retry of a mutation after a newer mutation fails the run, whatever their IDs`() {
        val world = expiryThenReservation()
        val lastStep = world.ledger.events<Step>().last()
        listOf(world.ledger.entries, swappedMutations(world)).forEach { entries ->
            val writes = entries.map { it.event }.filterIsInstance<WriteSubmitted>()
            val expiryRetry = writes.first { it.kind == MutationKind.Expiry }
                .copy(seq = writes.maxOf { it.seq } + 1, retry = true)
            val last = entries.last()
            val changed = entries + listOf(ActionStarted, expiryRetry, lastStep).map { last.copy(event = it) }
            assertRunFails("invariant 8") { checkerOf(world, changed).check() }
        }
    }

    /**
     * The expiry write of [expiredRun] returns false. A PIN admission then submits its reservation, the newer mutation,
     * which ends the WRITE chain of the expiry write.
     */
    private fun expiryThenReservation(): ModelWorld {
        val world = expiredRun()
        world.live.completeWrite(WriteEnd.ReturnFalse)
        world.live.admitPin()
        return world
    }

    /** The ledger of [world] with the mutation IDs of its expiry write and its last reservation swapped. */
    private fun swappedMutations(world: ModelWorld): List<LedgerEntry> {
        val writes = world.ledger.events<WriteSubmitted>()
        val expiry = writes.first { it.kind == MutationKind.Expiry }.mutation
        val reservation = writes.last { it.kind == MutationKind.Reservation }.mutation
        return world.ledger.entries.map { entry ->
            val write = entry.event as? WriteSubmitted
            val swapped = when (write?.mutation) {
                expiry -> reservation
                reservation -> expiry
                else -> null
            }
            if (write == null || swapped == null) entry else entry.copy(event = write.copy(mutation = swapped))
        }
    }

    @Test
    fun `a design arms a retry only after a false or failed return, and its predicates give no commands`() {
        val c2 = C2Design()
        val armInConfirms = object : AdmissionDesign by c2 {
            override fun confirms(context: DesignContext, operation: PinOperation, call: WriteCall): Boolean {
                context.armRetry(call.mutation)
                return true
            }
        }
        val armAfterTrue = object : AdmissionDesign by c2 {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                c2.onWriteReturned(context, operation, call, result)
                context.armRetry(call.mutation)
            }
        }
        val predicate = ModelWorld(C0) { armInConfirms }.start()
        predicate.admitPin()
        val fromPredicate = assertThrows(IllegalStateException::class.java) {
            predicate.completeWrite(WriteEnd.ReturnTrue)
        }
        val refusal = "a design predicate gives no commands"
        assertEquals("the predicate context refuses the command", refusal, fromPredicate.message)
        val afterTrue = ModelWorld(C0) { armAfterTrue }.start()
        afterTrue.admitPin()
        assertThrows("a retry after a true return is refused", IllegalArgumentException::class.java) {
            afterTrue.completeWrite(WriteEnd.ReturnTrue)
        }
    }

    @Test
    fun `a retry's false return after a newer mutation does not arm the WRITE chain, and the newer write runs next`() {
        val world = c2World(C4)
        val process = world.start()
        process.admitPin()
        process.completeWrite(WriteEnd.ReturnFalse)
        process.runRetry()
        world.advance(31_000L) // the lock ends, so an expiry write queues behind the running retry
        process.completeWrite(WriteEnd.ReturnFalse) // C2 calls armRetry for the superseded reservation
        assertThrows("no WRITE chain is armed", IllegalStateException::class.java) { process.runRetry() }
        assertEquals("the expiry write runs next", listOf(LockoutRecord(5)), process.queuedWrites)
        process.completeWrite(WriteEnd.ReturnTrue)
        assertEquals("the expiry write commits", LockoutRecord(5), world.storedRecord)
    }

    @Test
    fun `a design context refuses a retry of another operation's mutation, even after the hook's own reservation`() {
        val c2 = C2Design()
        var resetOfFirst: Mutation? = null
        val keeping = object : AdmissionDesign by c2 {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                if (call.mutation.kind == MutationKind.Reset) resetOfFirst = call.mutation
                c2.onWriteReturned(context, operation, call, result)
            }

            override fun admit(context: DesignContext, operation: PinOperation) {
                c2.admit(context, operation)
                resetOfFirst?.let { context.armRetry(it) }
            }
        }
        val process = ModelWorld(C0) { keeping }.start()
        val first = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(first, correct = true)
        process.completeWrite(WriteEnd.ReturnFalse) // the reset write of the first operation fails
        val thrown = assertThrows(IllegalArgumentException::class.java) { process.submitPin() }
        val refusal = "the context of the second operation refuses the reset of the first"
        assertEquals(refusal, "a design context acts only on the operation of its hook", thrown.message)
    }

    @Test
    fun `row 1 - the process refuses an admission whose design submits no reservation`() {
        val skipping = object : AdmissionDesign by C2Design() {
            override fun admit(context: DesignContext, operation: PinOperation) = Unit
        }
        val process = ModelWorld(C0) { skipping }.start()
        val thrown = assertThrows(IllegalStateException::class.java) { process.submitPin() }
        val refusal = "the admission of a PIN operation submits its reservation (row 1)"
        assertEquals("the process refuses the admission", refusal, thrown.message)
    }

    @Test
    fun `row 1 - an admission action without its reservation fails the run, even when a later action submits it`() {
        val world = c2World(C0)
        world.start().admitPin()
        val entries = world.ledger.entries
        val reservation = entries.single { it.event is WriteSubmitted }
        val withoutReservation = entries - reservation
        assertRunFails("row 1") { checkerOf(world, withoutReservation).check() }
        val laterAction = listOf(ActionStarted, reservation.event, entries.last().event)
            .map { reservation.copy(event = it) }
        assertRunFails("row 1") { checkerOf(world, withoutReservation + laterAction).check() }
    }

    @Test
    fun `invariant 3 - a credential generation out of order, or an admission with a later generation, fails the run`() {
        val ledgers = listOf(
            listOf(ProcessStarted, CredentialsReplaced(2), CredentialsReplaced(1)),
            listOf(ProcessStarted, CredentialsReplaced(2), CredentialsReplaced(2)),
            listOf(ProcessStarted, CredentialsReplaced(3)),
            started(C0) + Admitted(1, OperationKind.Pin, credentialGeneration = 2),
        )
        ledgers.forEach { events -> assertRunFails("invariant 3") { checkerOf(events).check() } }
    }

    @Test
    fun `invariant 8 - a completion reported as current for an older mutation fails the run`() {
        val expiry = WriteSubmitted(2, 2, MutationKind.Expiry, ONE, null, retry = false)
        val events = admitted() + reservation() + expiry + WriteCommitted(1, ONE) +
            WriteReturned(1, result = true, current = true)
        assertRunFails("invariant 8") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 8 - a completion that is no longer current and changes memory or readiness fails the run`() {
        val changes = mapOf(
            "memory does not change" to Step(Readiness.Ready, C0, 0L),
            "readiness does not change" to Step(Readiness.LockedOut, ONE, 0L),
        )
        changes.forEach { (rule, step) ->
            val events = started(ONE) + expiry(1, 1) + expiry(2, 2) + WriteCommitted(1, ONE) +
                WriteReturned(1, result = true, current = false) + step
            assertRunFails("invariant 8: $rule") { checkerOf(events, initial = ONE).check() }
        }
    }

    @Test
    fun `invariant 8 - a dropped write that is not the next queued write fails the run`() {
        val events = listOf(ProcessStarted, expiry(1, 1), expiry(2, 2), WriteDropped(2))
        assertRunFails("invariant 8: a dropped write") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 8 - a commit of a write that is not running fails the run`() {
        val replacement = WriteSubmitted(2, 2, MutationKind.Replacement, C11, null, retry = false)
        val events = admitted() + reservation() + replacement + WriteCommitted(2, C11)
        assertRunFails("invariant 8") { checkerOf(events).check() }
    }

    @Test
    fun `invariant 8 - a write that returns true without a commit fails the run`() {
        val events = admitted() + reservation() + WriteReturned(1, result = true, current = true)
        assertRunFails("invariant 8") { checkerOf(events).check() }
    }

    @Test
    fun `the model refuses a write that returns true without a commit, and the write keeps running`() {
        val world = c2World()
        val process = world.start()
        process.admitPin()
        val entries = world.ledger.entries.size
        val thrown = assertThrows(IllegalStateException::class.java) { process.returnWrite(true) }
        val refusal = "write 1 returns true only after its commit"
        assertEquals("the model refuses the return", refusal, thrown.message)
        assertEquals("the refused return logs no event", entries, world.ledger.entries.size)
        assertEquals("the reservation write keeps running", listOf(ONE), process.queuedWrites)
        process.completeWrite(WriteEnd.ReturnTrue)
        val noWrites = emptyList<LockoutRecord>()
        assertEquals("the write commits, returns true, and leaves the writer", noWrites, process.queuedWrites)
    }

    @Test
    fun `invariant 9 - an operation that stays unsettled after its debit and check fails the run`() {
        val process = ModelWorld(C0) { neverConfirm() }.start()
        val pin = process.admitPin()
        process.completeWrite(WriteEnd.ReturnTrue)
        assertRunFails("invariant 9") { process.returnCheck(pin, correct = false) }
    }

    private fun assertRunFails(rule: String, step: () -> Unit) {
        val thrown = assertThrows(AssertionError::class.java) { step() }
        assertTrue("the failure names $rule: ${thrown.message}", thrown.message.orEmpty().startsWith(rule))
    }

    /**
     * A checker of a hand-built ledger that storage starts with [initial] and that holds [events]. Such a ledger tests
     * single rules, so its process events need not come inside actions.
     */
    private fun checkerOf(events: List<ModelEvent>, initial: LockoutRecord? = C0): InvariantChecker =
        InvariantChecker(ModelLedger.recorded(initial, events), processEventsInActions = false)

    private fun reservation() = WriteSubmitted(1, 1, MutationKind.Reservation, ONE, 1, retry = false)

    /** An expiry write of count 1, as write [seq] of mutation [mutation]. */
    private fun expiry(seq: Int, mutation: Int) =
        WriteSubmitted(seq, mutation, MutationKind.Expiry, ONE, operation = null, retry = false)

    /** A process starts, reads count 0, is Ready, and admits PIN operation 1. */
    private fun admitted(): List<ModelEvent> = started(C0) + Admitted(1, OperationKind.Pin)

    /**
     * A process starts with the three actions of a live start: the provider check, the record read, which installs
     * [stored], and the read of the known boot ID, after which the process is Ready on [stored].
     */
    private fun started(stored: LockoutRecord): List<ModelEvent> = listOf(
        ProcessStarted,
        ActionStarted,
        ProvidersChecked(Compatibility.Compatible, Credentials.Configured),
        Step(Readiness.Loading, memory = null, 0L, lockEnd = null, enforcedCount = null),
        ActionStarted,
        RecordRead(RecordInput.Valid, stored),
        MemoryInstalled(stored, owner = null),
        Step(Readiness.Loading, stored, 0L, lockEnd = null, enforcedCount = null),
        ActionStarted,
        BootIdRead(KNOWN),
        Step(Readiness.Ready, stored, 0L, lockEnd = 0L, enforcedCount = stored.count),
    )

    /** Operation 1 is admitted, and its reservation write commits and returns true, which installs the reservation. */
    private fun confirmedReservation(): List<ModelEvent> = admitted() + reservation() + WriteCommitted(1, ONE) +
        WriteReturned(1, result = true, current = true) + MemoryInstalled(ONE, owner = 1)

    /** The check of operation 1 starts after its confirmed reservation. */
    private fun checkRunning(): List<ModelEvent> = confirmedReservation() + VerifierEntry(1)

    /** The running process dies with [residuals], and the next process starts with count 1 and is Ready. */
    private fun laterProcess(vararg residuals: ResidualOccurrence): List<ModelEvent> =
        residuals.map { ResidualRecorded(it) } + ProcessDied + started(ONE)

    /** The reservation write of operation 1 returns false without a commit, and the reservation is installed. */
    private fun failedReservation(): List<ModelEvent> =
        admitted() + reservation() + WriteReturned(1, result = false, current = true) + MemoryInstalled(ONE, owner = 1)

    private fun checkAfterFailedWrite(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                c2.onWriteReturned(context, operation, call, result)
                if (result != true && !operation.checkStarted) context.claimCheck(operation)
            }
        }
    }

    private fun confirmOnEveryWrite(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun confirms(context: DesignContext, operation: PinOperation, call: WriteCall): Boolean = true
        }
    }

    private fun acceptEveryPinAsCorrect(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun onCheckReturned(context: DesignContext, operation: PinOperation, correct: Boolean) {
                c2.onCheckReturned(context, operation, correct = true)
            }
        }
    }

    private fun acceptCancelledResult(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun onCheckReturned(context: DesignContext, operation: PinOperation, correct: Boolean) {
                context.acceptWrong(operation, count = 1, triggered = false)
            }
        }
    }

    /** Starts the check at the true return of the reservation write, even for an operation that is not active. */
    private fun checkInactiveOperation(): AdmissionDesign = atInactiveReturn(DesignContext::claimCheck)

    /**
     * Discards a check result at the true return of the reservation write, for an operation that is not active and
     * whose check never started.
     */
    private fun discardWithoutCheck(): AdmissionDesign = atInactiveReturn(DesignContext::discard)

    /**
     * At the true return of the reservation write, for an operation that is not active, installs the reservation and
     * gives [command]. Every other return follows C2.
     */
    private fun atInactiveReturn(command: DesignContext.(PinOperation) -> Unit): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                val firstReturn = call.mutation.kind == MutationKind.Reservation && !operation.ended
                if (firstReturn && result == true && !operation.active) {
                    context.install(call.mutation.payload, operation)
                    context.command(operation)
                } else {
                    c2.onWriteReturned(context, operation, call, result)
                }
            }
        }
    }

    /** Claims no lock, so a step in the lock of a reservation invalidates its operation. */
    private fun disownLock(): AdmissionDesign = object : AdmissionDesign by C2Design() {
        override fun ownsLock(context: DesignContext, operation: PinOperation) = false
    }

    /** Leaves the check result of an inactive operation without the discard of row 10. */
    private fun ignoreInactiveResult(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun onCheckReturned(context: DesignContext, operation: PinOperation, correct: Boolean) {
                if (operation.active) c2.onCheckReturned(context, operation, correct)
            }
        }
    }

    /** Reserves the record that [build] makes from the record in memory, in place of the reservation of row 1. */
    private fun reserveWith(
        build: (inMemory: LockoutRecord, context: DesignContext) -> LockoutRecord,
    ): AdmissionDesign = object : AdmissionDesign by C2Design() {
        override fun admit(context: DesignContext, operation: PinOperation) =
            context.reserve(operation, build(checkNotNull(context.memory), context))
    }

    private fun publishLateRetry(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun onWriteReturned(
                context: DesignContext,
                operation: PinOperation,
                call: WriteCall,
                result: Boolean?,
            ) {
                c2.onWriteReturned(context, operation, call, result)
                if (result == true && call.retry) context.install(call.mutation.payload, operation)
            }
        }
    }

    /** A design that accepts every check result as a wrong PIN with [count], and with or without LOCKOUT_TRIGGERED. */
    private fun wrongResult(count: Int, triggered: Boolean): () -> AdmissionDesign = {
        val c2 = C2Design()
        object : AdmissionDesign by c2 {
            override fun onCheckReturned(context: DesignContext, operation: PinOperation, correct: Boolean) {
                context.acceptWrong(operation, count, triggered)
            }
        }
    }

    private fun neverConfirm(): AdmissionDesign {
        val c2 = C2Design()
        return object : AdmissionDesign by c2 {
            override fun confirms(context: DesignContext, operation: PinOperation, call: WriteCall): Boolean = false
        }
    }

    private companion object {
        val ONE = LockoutRecord(1)

        /** A lock that ends when the process starts, so the start submits its expiry write. */
        val ENDED_LOCK = LockoutRecord(5, Deadline(ModelClock.W0, ModelClock.E0, KNOWN))
        const val TRIGGER_FIRST = "actions: a trigger is the first event of its action"
        const val INSTALL_REFUSED = "a design installs the reservation once, at the first return of its write"
    }

    /** A design context that a case builds itself. Its constructor fails, so no member ever runs. */
    private class ForgedContext : DesignContext(Any()) {
        override val memory: LockoutRecord? get() = error(NEVER_RUNS)
        override val bootId: BootId? get() = error(NEVER_RUNS)
        override val wallMs: Long get() = error(NEVER_RUNS)
        override val elapsedMs: Long get() = error(NEVER_RUNS)
        override fun ownsMemory(operation: PinOperation): Boolean = error(NEVER_RUNS)
        override fun reserve(operation: PinOperation, reservation: LockoutRecord) = error(NEVER_RUNS)
        override fun install(record: LockoutRecord, operation: PinOperation) = error(NEVER_RUNS)
        override fun armRetry(mutation: Mutation) = error(NEVER_RUNS)
        override fun claimCheck(operation: PinOperation) = error(NEVER_RUNS)
        override fun acceptWrong(operation: PinOperation, count: Int, triggered: Boolean) = error(NEVER_RUNS)
        override fun acceptCorrect(operation: PinOperation) = error(NEVER_RUNS)
        override fun discard(operation: PinOperation) = error(NEVER_RUNS)
        override fun reportStorageUnavailable(operation: PinOperation) = error(NEVER_RUNS)
        override fun endWithoutResult(operation: PinOperation) = error(NEVER_RUNS)

        private companion object {
            const val NEVER_RUNS = "a forged design context never gets past its constructor"
        }
    }
}
