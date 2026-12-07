package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The callers of section 1.9 of the step 2 designs on the protocol model: cases X09, X10, and X11 of the R-007 test
 * plan, and the threshold accounting of H02. Every caller asks the same admission owner. Each operation keeps the
 * caller, the purpose, and the credential generation of its admission (section 2.2), and the invariant checker fails a
 * session for another caller or purpose.
 */
class CallerModelTest {

    @Test
    fun `X10 - overlapping callers share one admission owner, and each result keeps its caller and target`() {
        listOf(true, false).forEach { resetReturnsFirst ->
            listOf(WriteEnd.ReturnTrue, WriteEnd.ReturnFalse).forEach { resetEnd ->
                val label = "reset $resetEnd, returns first: $resetReturnsFirst"
                val world = c2World()
                val process = world.start()
                val overlay = ModelCaller(world, Caller.Overlay)
                val legacy = ModelCaller(world, Caller.LegacyLockScreen)
                val selfGate = ModelCaller(world, Caller.SelfGate)

                val overlayPrompt = checkNotNull(overlay.requestFingerprint(MAIL))
                val wrong = checkNotNull(overlay.submitPin(MAIL))
                assertNull("$label: the legacy screen waits while reserving", legacy.submitPin(BANK))
                assertNull("$label: the self-gate prompt waits while reserving", selfGate.requestFingerprint(SELF))
                process.completeWrite(WriteEnd.ReturnTrue)
                assertNull("$label: the legacy screen waits while checking", legacy.submitPin(BANK))
                process.returnCheck(wrong, correct = false)
                process.fingerprintSuccess(overlayPrompt)

                val correct = checkNotNull(legacy.submitPin(BANK))
                process.completeWrite(WriteEnd.ReturnTrue)
                process.returnCheck(correct, correct = true)
                if (resetReturnsFirst) process.completeWrite(resetEnd)
                val last = checkNotNull(selfGate.submitPin(SELF))
                if (!resetReturnsFirst) process.completeWrite(resetEnd)
                val next = process.queuedWrites.single()
                assertEquals("$label: the next reservation builds on the reset", LockoutRecord(1), next)
                process.completeWrite(WriteEnd.ReturnTrue)
                process.returnCheck(last, correct = false)

                assertEquals("$label: the overlay gets no session", emptyList<Purpose>(), overlay.sessions())
                assertEquals("$label: the legacy screen unlocks only its target", listOf(BANK), legacy.sessions())
                assertEquals("$label: the self-gate gets no session", emptyList<Purpose>(), selfGate.sessions())
                assertEquals("$label: the overlay gets count 1", listOf(1), overlay.wrongPinCounts())
                assertEquals("$label: the self-gate gets count 1", listOf(1), selfGate.wrongPinCounts())
                assertEquals("$label: storage holds the last reservation", LockoutRecord(1), world.storedRecord)
            }
        }
    }

    @Test
    fun `X09 - duplicate submissions and results count once, and distinct wrong PINs keep their counts`() {
        val world = c2World()
        val process = world.start()
        val overlay = ModelCaller(world, Caller.Overlay)
        val first = checkNotNull(overlay.submitPin(MAIL))
        (2..10).forEach { copy -> assertNull("submission $copy is denied", overlay.submitPin(MAIL)) }
        assertEquals("one reservation write", 1, world.ledger.writesOf(first).size)
        process.completeWrite(WriteEnd.ReturnTrue)
        assertNull("a submission while checking is denied", overlay.submitPin(MAIL))
        process.returnCheck(first, correct = false)
        // The same result ID arrives 2 to 10 times. A duplicate that reports a correct PIN grants nothing either.
        (2..10).forEach { copy -> process.returnCheck(first, correct = copy % 2 == 0) }
        val rejected = world.ledger.events<ModelEvent.ResultRejected>().count { it.operation == first }
        assertEquals("each duplicate result is rejected", 9, rejected)
        val firstEffects = listOf(ModelEvent.Accepted(first, correct = false), ModelEvent.WrongPinEvent(first, 1))
        assertEquals("one acceptance and one event for the first result", firstEffects, world.effectsOf(first))
        assertEquals("the duplicates leave count 1", LockoutRecord(1), process.memory)
        val second = checkNotNull(overlay.submitPin(MAIL))
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(second, correct = false)
        assertEquals("two verifier entries for two admissions", 2, world.entries())
        assertEquals("each wrong PIN keeps its own count", listOf(1, 2), overlay.wrongPinCounts())
        world.kill()
        val next = world.start()
        next.returnCheck(second, correct = true)
        assertEquals("an earlier process's ID grants nothing", emptyList<Purpose>(), overlay.sessions())
        assertEquals("the next process keeps count 2", LockoutRecord(2), next.memory)
    }

    @Test
    fun `H02 - four wrong PINs leave Ready with counts 1 to 4, and only the fifth triggers the lockout`() {
        CUT_RUNS.filter { it.pin == PinVariant.Wrong }.forEach { run ->
            val world = c2World()
            val process = world.start()
            val caller = ModelCaller(world, run.caller)
            val pins = (1..Policy.THRESHOLD).map { count ->
                val pin = checkNotNull(caller.submitPin(run.purpose)) { "$run: admission $count denied" }
                process.completeWrite(WriteEnd.ReturnTrue)
                val threshold = count == Policy.THRESHOLD
                val checking = if (threshold) Readiness.LockedOut else Readiness.Ready
                assertEquals("$run: $checking while check $count runs", checking, process.readiness())
                process.returnCheck(pin, correct = false)
                assertEquals("$run: $checking after wrong PIN $count", checking, process.readiness())
                pin
            }
            assertEquals("$run: five operations with counts 1 to 5", (1..5).toList(), caller.wrongPinCounts())
            val triggered = world.ledger.events<ModelEvent.LockoutTriggered>().map { it.operation }
            assertEquals("$run: LOCKOUT_TRIGGERED for the fifth result only", listOf(pins.last()), triggered)
            val entries = world.entries()
            assertNull("$run: no PIN admission while locked", caller.submitPin(run.purpose))
            assertNull("$run: no fingerprint prompt while locked", caller.requestFingerprint(run.purpose))
            assertEquals("$run: no verifier entry while locked", entries, world.entries())
            assertEquals("$run: memory keeps count 5", 5, process.memory?.count)
            assertEquals("$run: storage keeps count 5", 5, world.storedRecord?.count)
        }
    }

    @Test
    fun `X09 - a recreated screen gets no session from the prompt of the screen that it replaced`() {
        val world = c2World()
        val process = world.start()
        val oldScreen = ModelCaller(world, Caller.Overlay)
        val oldPrompt = checkNotNull(oldScreen.requestFingerprint(MAIL))
        val newScreen = ModelCaller(world, Caller.Overlay)
        val newPrompt = checkNotNull(newScreen.requestFingerprint(BANK))
        process.fingerprintSuccess(oldPrompt)
        assertEquals("the old screen gets no session", emptyList<Purpose>(), oldScreen.sessions())
        assertEquals("the new screen gets nothing from the old prompt", emptyList<Purpose>(), newScreen.sessions())
        process.fingerprintSuccess(newPrompt)
        process.fingerprintSuccess(newPrompt)
        assertEquals("one session for the new screen and its target", listOf(BANK), newScreen.sessions())
        assertEquals("still none for the old screen", emptyList<Purpose>(), oldScreen.sessions())
    }

    @Test
    fun `X11 - a credential replacement invalidates a pending prompt, and its success grants nothing`() {
        val world = c2World()
        val process = world.start()
        val overlay = ModelCaller(world, Caller.Overlay)
        val prompt = checkNotNull(overlay.requestFingerprint(MAIL))
        process.replaceCredentials()
        process.fingerprintSuccess(prompt)
        assertEquals("the old prompt grants no session", emptyList<Purpose>(), overlay.sessions())
        val next = checkNotNull(overlay.requestFingerprint(MAIL))
        assertEquals("the new prompt keeps the new credentials", 2, world.admissionOf(next).credentialGeneration)
        process.fingerprintSuccess(next)
        assertEquals("the new prompt grants its session", listOf(MAIL), overlay.sessions())
    }

    @Test
    fun `X11 - a credential replacement also invalidates a PIN operation, whose reservation stays consumed`() {
        listOf(false, true).forEach { checking ->
            val label = if (checking) "checking" else "reserving"
            val world = c2World()
            val process = world.start()
            val selfGate = ModelCaller(world, Caller.SelfGate)
            val pin = checkNotNull(selfGate.submitPin(SELF))
            if (checking) process.completeWrite(WriteEnd.ReturnTrue)
            process.replaceCredentials()
            assertFalse("$label: the PIN operation is invalidated", process.operation(pin).active)
            if (checking) process.returnCheck(pin, correct = true) else process.completeWrite(WriteEnd.ReturnTrue)
            assertEquals("$label: no session, reset, or event", emptyList<ModelEvent>(), world.effectsOf(pin))
            assertEquals("$label: the reservation stays consumed", LockoutRecord(1), process.memory)
            val next = checkNotNull(selfGate.submitPin(SELF))
            val credentialGeneration = world.admissionOf(next).credentialGeneration
            assertEquals("$label: the next operation has the new credentials", 2, credentialGeneration)
        }
    }

    private fun ModelWorld.admissionOf(operation: Int): ModelEvent.Admitted =
        ledger.events<ModelEvent.Admitted>().single { it.operation == operation }

    @Test
    fun `X10 - a PIN-change confirmation authorizes neither app access on the same target nor another caller`() {
        val world = c2World()
        val process = world.start()
        val selfGate = ModelCaller(world, Caller.SelfGate)
        val confirmation = checkNotNull(selfGate.submitPin(Purpose.PIN_CHANGE))
        process.completeWrite(WriteEnd.ReturnTrue)
        process.returnCheck(confirmation, correct = true)
        val pinChange = Purpose.PIN_CHANGE
        assertTrue("the PIN change is authorized", process.authorizes(confirmation, Caller.SelfGate, pinChange))
        assertFalse("no app access on the same target", process.authorizes(confirmation, Caller.SelfGate, SELF))
        assertFalse(
            "the confirmation authorizes no PIN change for another caller",
            process.authorizes(confirmation, Caller.Overlay, pinChange),
        )
        assertEquals("one session, for the PIN change", listOf(pinChange), selfGate.sessions())
        world.kill()
        val next = world.start()
        assertFalse(
            "the next process authorizes no PIN change from the earlier confirmation",
            next.authorizes(confirmation, Caller.SelfGate, pinChange),
        )
    }

    @Test
    fun `a fingerprint prompt for a PIN-change confirmation is denied, and its PIN is admitted`() {
        val world = c2World()
        world.start()
        val selfGate = ModelCaller(world, Caller.SelfGate)
        assertNull("no fingerprint prompt for the PIN change", selfGate.requestFingerprint(Purpose.PIN_CHANGE))
        val denial = ModelEvent.Denied(OperationKind.Fingerprint, Readiness.Ready, Caller.SelfGate, Purpose.PIN_CHANGE)
        assertEquals("one denial in Ready", listOf(denial), world.ledger.events<ModelEvent.Denied>())
        assertTrue("the PIN for the PIN change is admitted", selfGate.submitPin(Purpose.PIN_CHANGE) != null)
    }

    private companion object {
        val MAIL = Purpose.protectedApp("com.example.mail")
        val BANK = Purpose.protectedApp("com.example.bank")
        val SELF = Purpose.SELF
    }
}
