package com.applock.security.p3model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * C1 readiness on the shared protocol model: cases X17, X18, X20, and X21 of the R-007 test plan, with the rules of
 * section 1 of the step 2 designs. These cases test the readiness that both admission designs share.
 */
class C1ReadinessModelTest {

    @Test
    fun `X17 - lost or invalid history gets one replacement payload, and Replacing lasts until a write returns true`() {
        listOf<RecordInput?>(null, RecordInput.Invalid).forEach { supplied ->
            val world = c2World(stored = if (supplied == null) null else C0)
            supplied?.let(world::supplyNextRead)
            val process = world.start()
            assertEquals("$supplied: Replacing", Readiness.Replacing, process.readiness())
            val replacement = LockoutRecord(11, Deadline(ModelClock.W0 + 1_800_000L, ModelClock.E0 + 1_800_000L, KNOWN))
            assertEquals("$supplied: count 11 and a 30 min lock", listOf(replacement), process.queuedWrites)
            assertNull("$supplied: no PIN admission while Replacing", process.submitPin())
            assertNull("$supplied: no fingerprint prompt while Replacing", process.requestFingerprint())
            process.completeWrite(WriteEnd.ReturnFalse)
            world.advance(1_000L)
            process.runRetry()
            assertEquals("$supplied: every retry writes the same payload", listOf(replacement), process.queuedWrites)
            process.completeWrite(WriteEnd.Throw)
            process.runRetry()
            process.completeWrite(WriteEnd.ReturnTrue)
            assertEquals("$supplied: LockedOut after the confirmation", Readiness.LockedOut, process.readiness())
            assertEquals("$supplied: the lock runs from the payload's creation", 1_799_000L, process.remainingMs())
            world.assertNoSecurityEvents("X17 $supplied")
        }
    }

    @Test
    fun `X17 - a replacement deadline survives a death only after the replacement commits`() {
        val runs = MatchedRuns(c2World(stored = null), c2World(stored = null))
        runs.inBoth { it.start() }
        runs.inRestarted { it.kill() }
        runs.inBoth { it.advance(5_000L) }
        val second = runs.inRestarted { it.start() }
        val world = runs.restarted
        val anchoredEnd = ModelClock.E0 + 5_000L + 1_800_000L
        assertEquals(
            "the new process anchors its replacement lock at its own start",
            anchoredEnd,
            second.queuedWrites.single().deadline?.elapsedUntil,
        )
        val comparison = runs.compare()
        assertD3(D3Verdict.Passed, setOf(Residual.LostReplacement), comparison)
        second.commitWrite()
        world.kill()
        world.advance(5_000L)
        val third = world.start()
        assertEquals("LockedOut under the stored replacement", Readiness.LockedOut, third.readiness())
        assertEquals("the third process enforces the stored deadline", 1_795_000L, third.remainingMs())
        assertEquals("no second replacement", emptyList<LockoutRecord>(), third.queuedWrites)
    }

    @Test
    fun `X18 and X20 - supplied inputs give the first matching row, and no replacement without configured inputs`() {
        val rows = listOf(
            Triple(Compatibility.Blocked, Credentials.Configured, Readiness.CompatibilityBlocked),
            Triple(Compatibility.CannotComplete, Credentials.Configured, Readiness.Unavailable),
            Triple(Compatibility.Pending, Credentials.Configured, Readiness.Loading),
            Triple(Compatibility.Compatible, Credentials.Invalid, Readiness.CredentialInvalid),
            Triple(Compatibility.Compatible, Credentials.ConfirmedEmpty, Readiness.SetupRequired),
            Triple(Compatibility.Compatible, Credentials.Pending, Readiness.Loading),
            Triple(Compatibility.Compatible, Credentials.CannotComplete, Readiness.Unavailable),
        )
        val endedLock = LockoutRecord(5, Deadline(ModelClock.W0, ModelClock.E0, KNOWN))
        rows.forEach { (compatibility, credentials, expected) ->
            listOf(null, C0, endedLock).forEach { stored ->
                val world = c2World(stored)
                val process = world.start(readRecord = false)
                process.supplyInputs(compatibility, credentials)
                process.readRecord()
                val label = "$compatibility, $credentials, record $stored"
                assertEquals("$label: readiness $expected", expected, process.readiness())
                assertNull("$label: no PIN admission", process.submitPin())
                assertNull("$label: no fingerprint prompt", process.requestFingerprint())
                val writes = process.queuedWrites
                assertEquals("$label: no replacement write and no expiry write", emptyList<LockoutRecord>(), writes)
            }
        }
        val unsupported = c2World()
        unsupported.supplyNextRead(RecordInput.Unsupported)
        val blocked = unsupported.start().readiness()
        assertEquals("an Unsupported record gives CompatibilityBlocked", Readiness.CompatibilityBlocked, blocked)
    }

    @Test
    fun `X21 - a known boot ID that matches B with u below S makes the record invalid while an expiry write is held`() {
        val stored = earlierBootLock(elapsedUntil = 130_000L)
        val world = c2World(stored, ModelClock(ModelClock.W0, 90_000L), boot = EARLIER_BOOT)
        val process = world.start(boot = BootId.Unknown)
        assertEquals("the expiry write is held", listOf(LockoutRecord(5)), process.queuedWrites)
        world.advance(1_000L)
        process.bootResult(EARLIER_BOOT)
        assertEquals("Replacing, because u = 91 s is below S = 100 s", Readiness.Replacing, process.readiness())
        assertEquals("the replacement waits behind the held write", 2, process.queuedWrites.size)
        assertNull("no PIN admission while Replacing", process.submitPin())
    }
}
