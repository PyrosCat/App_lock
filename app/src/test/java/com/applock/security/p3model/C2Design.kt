package com.applock.security.p3model

/**
 * Count-first C2: the transition table of section 3.2 of the step 2 designs and the rules of its section 3.3. Each
 * PIN operation submits its reservation, a complete record with the count plus one up to the cap, and its check
 * starts only after storage acknowledges the reservation. The design keeps no state of its own. The stage of an
 * operation follows from the copy that each hook receives, so a hook acts only through its context.
 */
class C2Design : AdmissionDesign {
    private enum class Stage { Reserving, Checking, Unconfirmed, Ended }

    /**
     * The first return of the reservation starts the check (row 2) or ends the operation (rows 3 and 4), and the
     * return of the check ends it. An operation that ended unconfirmed waits for a write that confirms its debit.
     */
    private fun stage(operation: PinOperation): Stage = when {
        operation.checkStarted -> if (operation.checkReturned) Stage.Ended else Stage.Checking
        !operation.ended -> Stage.Reserving
        operation.confirmed -> Stage.Ended
        else -> Stage.Unconfirmed
    }

    /**
     * Row 1. Below the threshold, the reservation holds NONE. At or above the threshold, it holds a deadline anchored
     * at the admission.
     */
    override fun admit(context: DesignContext, operation: PinOperation) {
        val base = checkNotNull(context.memory) { "admission needs a trusted record" }
        val count = minOf(base.count + 1, Policy.CAP)
        val boot = checkNotNull(context.bootId) { "admission needs a completed boot-ID read" }
        val reservation = LockoutRecord(count, Policy.deadline(count, context.wallMs, context.elapsedMs, boot))
        context.reserve(operation, reservation)
    }

    override fun onWriteReturned(context: DesignContext, operation: PinOperation, call: WriteCall, result: Boolean?) {
        // The reset changed memory at acceptance, and this model has no reset retries (step 3 adds them).
        if (call.mutation.kind != MutationKind.Reservation) return
        when (stage(operation)) {
            Stage.Reserving -> reservationReturned(context, operation, call, result)
            Stage.Unconfirmed -> if (result != true) context.armRetry(call.mutation) // row 5 comes from confirms()
            Stage.Checking, Stage.Ended -> Unit
        }
    }

    private fun reservationReturned(
        context: DesignContext,
        operation: PinOperation,
        call: WriteCall,
        result: Boolean?,
    ) {
        context.install(call.mutation.payload, operation)
        when {
            result == true && operation.active -> context.claimCheck(operation) // row 2
            result == true -> context.endWithoutResult(operation) // row 3
            else -> { // row 4: the debit stays in memory, unconfirmed, and no check starts now or later
                if (operation.active) {
                    context.reportStorageUnavailable(operation)
                } else {
                    context.endWithoutResult(operation)
                }
                context.armRetry(call.mutation)
            }
        }
    }

    override fun onCheckReturned(context: DesignContext, operation: PinOperation, correct: Boolean) {
        val reservation = checkNotNull(operation.reservation)
        when {
            !operation.active -> context.discard(operation) // row 10
            correct -> context.acceptCorrect(operation) // row 9
            else -> context.acceptWrong(operation, reservation.count, triggered = reservation.deadline != null) // row 8
        }
    }

    /** Section 3.3: the first acknowledged write that holds the debit, submitted at or after the reservation. */
    override fun confirms(context: DesignContext, operation: PinOperation, call: WriteCall): Boolean {
        val reservation = operation.reservation ?: return false
        return call.seq >= operation.firstWriteSeq && call.mutation.payload.count >= reservation.count
    }

    override fun ownsLock(context: DesignContext, operation: PinOperation): Boolean =
        context.ownsMemory(operation) && stage(operation) == Stage.Checking
}
