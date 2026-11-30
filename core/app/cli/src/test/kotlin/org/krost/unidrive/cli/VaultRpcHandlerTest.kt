package org.krost.unidrive.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.sync.GuessBackoff
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The wire shapes of `vault.unlock` and `vault.lock` (issue#796): the param refusals, the wrong
 * passphrase's refusal (with the failure delay, no real wait here), the phase transitions through
 * the gate, the no-vault answer, and that the passphrase is scrubbed and never carried anywhere.
 */
class VaultRpcHandlerTest {
    private fun obj(reply: String): JsonObject = Json.parseToJsonElement(reply) as JsonObject

    private fun errorOf(reply: String): String = (obj(reply)["error"] as JsonPrimitive).content

    private fun lockedGate(): VaultGate = VaultGate.lockedStart("no source")

    private fun handler(
        gate: VaultGate?,
        dropped: AtomicBoolean? = null,
        delayed: AtomicLong? = null,
        outcome: (CharArray) -> VaultUnlockOutcome = { VaultUnlockOutcome.BadPassphrase },
    ): VaultRpcHandler =
        VaultRpcHandler(
            gate?.let { VaultDaemon(it, outcome, dropped) },
            failureDelayMs = 250,
            delayFn = { delayed?.set(it) },
        )

    /** A [DaemonVault] whose attempt answers [outcome] and whose drop records into [dropped]. */
    private fun VaultDaemon(
        gate: VaultGate,
        outcome: (CharArray) -> VaultUnlockOutcome,
        dropped: AtomicBoolean?,
    ): DaemonVault =
        DaemonVault(
            gate = gate,
            unlockAttempt = outcome,
            dropData = { dropped?.set(true) },
        )

    @Test
    fun `unlock refuses a missing or non-string passphrase`() = runBlocking {
        val handler = handler(lockedGate())
        assertEquals("missing_passphrase", errorOf(handler.unlockVerb("""{"verb":"vault.unlock"}""")))
        assertEquals("invalid_passphrase", errorOf(handler.unlockVerb("""{"verb":"vault.unlock","passphrase":12}""")))
    }

    @Test
    fun `a wrong passphrase is refused after the failure delay and never lands in the reply`() = runBlocking {
        val gate = lockedGate()
        val delayed = AtomicLong(-1)
        val secret = "the-typed-passphrase"
        val handler = handler(gate, delayed = delayed)
        val reply = handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"$secret"}""")
        assertEquals(250L, delayed.get(), "the refusal delays, like the handshake failure")
        assertEquals("vault_bad_passphrase", errorOf(reply))
        assertFalse(reply.contains(secret), "the reply must not carry the passphrase")
        assertTrue(gate.locked, "a wrong passphrase does not unlock")
    }

    @Test
    fun `wrong passphrases in a row grow the delay up to 30 s and a right one resets it`() = runBlocking {
        val gate = lockedGate()
        val waits = mutableListOf<Long>()
        val handler =
            VaultRpcHandler(
                VaultDaemon(gate, { pass -> if (String(pass) == GOOD) VaultUnlockOutcome.Ok(emptyMap()) else VaultUnlockOutcome.BadPassphrase }, null),
                delayFn = { waits += it },
            )
        repeat(9) { assertEquals("vault_bad_passphrase", errorOf(handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"guess$it"}"""))) }
        assertEquals(listOf(250L, 500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), waits)
        assertEquals("""{"ok":true}""", handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"$GOOD"}"""))
        assertEquals(9, waits.size, "the right passphrase answers without a delay")
        handler.lockVerb()
        handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"wrong"}""")
        assertEquals(250L, waits.last(), "the success reset the streak")
    }

    @Test
    fun `a right passphrase answers without any delay`() = runBlocking {
        val delayed = AtomicLong(-1)
        val handler = handler(lockedGate(), delayed = delayed) { VaultUnlockOutcome.Ok(emptyMap()) }
        assertEquals("""{"ok":true}""", handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"$GOOD"}"""))
        assertEquals(-1L, delayed.get(), "no delay on the success path")
    }

    @Test
    fun `the vault rewrite verbs share the growing delay with vault unlock`() = runBlocking {
        val gate = VaultGate.unlocked()
        val waits = mutableListOf<Long>()
        val vault =
            DaemonVault(
                gate = gate,
                unlockAttempt = { VaultUnlockOutcome.BadPassphrase },
                dropData = {},
                internxtProfile = "work",
                rewrite = { _, _ -> VaultUnlockOutcome.BadPassphrase },
            )
        val handler = VaultRpcHandler(vault, delayFn = { waits += it })
        handler.internxtPasswordClearVerb("""{"passphrase":"a"}""")
        handler.internxtPasswordSetVerb("""{"passphrase":"b","email":"e@x","password":"p"}""")
        handler.lockVerb()
        handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"c"}""")
        assertEquals(listOf(250L, 500L, 1_000L), waits)
    }

    /** Wrong guesses sent at once over [count] connections through [guess]: how many were checked while the first one's delay runs. */
    private suspend fun checkedDuringFirstDelay(
        count: Int,
        checks: AtomicInteger,
        release: CompletableDeferred<Unit>,
        delays: Channel<Long>,
        guess: suspend (Int) -> String,
    ): Int =
        coroutineScope {
            val guesses = List(count) { async { guess(it) } }
            assertEquals(250L, delays.receive())
            repeat(20) { yield() }
            val checked = checks.get()
            release.complete(Unit)
            guesses.awaitAll().forEach { assertEquals("vault_bad_passphrase", errorOf(it)) }
            assertEquals(count, checks.get())
            checked
        }

    @Test
    fun `parallel wrong unlock guesses on several connections are checked one at a time`() = runBlocking {
        val checks = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val delays = Channel<Long>(Channel.UNLIMITED)
        val handler =
            VaultRpcHandler(
                VaultDaemon(lockedGate(), { checks.incrementAndGet(); VaultUnlockOutcome.BadPassphrase }, null),
                delayFn = { delays.send(it); release.await() },
            )
        val checked = checkedDuringFirstDelay(3, checks, release, delays) { handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"guess$it"}""") }
        assertEquals(1, checked, "the other connections' guesses wait for the first one's delay")
    }

    @Test
    fun `parallel wrong vault rewrite guesses on several connections are checked one at a time`() = runBlocking {
        val checks = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val delays = Channel<Long>(Channel.UNLIMITED)
        val vault =
            DaemonVault(
                gate = VaultGate.unlocked(),
                unlockAttempt = { VaultUnlockOutcome.BadPassphrase },
                dropData = {},
                internxtProfile = "work",
                rewrite = { _, _ -> checks.incrementAndGet(); VaultUnlockOutcome.BadPassphrase },
            )
        val handler = VaultRpcHandler(vault, delayFn = { delays.send(it); release.await() })
        val checked = checkedDuringFirstDelay(3, checks, release, delays) { handler.internxtPasswordClearVerb("""{"passphrase":"guess$it"}""") }
        assertEquals(1, checked, "the other connections' guesses wait for the first one's delay")
    }

    @Test
    fun `a guess after a delay cut short waits out what is left of it before its check`() = runBlocking {
        var nanos = 0L
        val order = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val backoff =
            GuessBackoff(
                delayFn = {
                    order += "wait $it"
                    if (!entered.isCompleted) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                },
                nowNanos = { nanos },
            )
        val handler = VaultRpcHandler(VaultDaemon(lockedGate(), { order += "check"; VaultUnlockOutcome.BadPassphrase }, null), backoff = backoff)
        val first = launch { handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"a"}""") }
        entered.await()
        nanos += 100 * 1_000_000L
        first.cancelAndJoin() // the guesser hung up during its delay
        handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"b"}""")
        assertEquals(listOf("check", "wait 250", "wait 150", "check", "wait 500"), order)
    }

    @Test
    fun `a failed vault read is a fixed refusal without the exception text`() = runBlocking {
        val handler = handler(lockedGate()) { VaultUnlockOutcome.Failed("damaged file at C:/x/vault.enc") }
        val reply = handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"p"}""")
        assertEquals("vault_unlock_failed", errorOf(reply))
        assertFalse(reply.contains("damaged"), "the detail stays in the log, not the reply")
    }

    @Test
    fun `the first unlock moves a waiting daemon out of WAITING`() = runBlocking {
        val gate = lockedGate()
        val handler = handler(gate) { pass -> if (String(pass) == GOOD) VaultUnlockOutcome.Ok(emptyMap()) else VaultUnlockOutcome.BadPassphrase }
        assertEquals("""{"ok":true}""", handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"$GOOD"}"""))
        assertEquals(VaultGate.Phase.UNLOCKED, gate.phase)
        assertFalse(gate.locked)
    }

    @Test
    fun `an unlock after a lock resumes the dependents`() = runBlocking {
        val gate = lockedGate()
        gate.markUnlocked()
        val dropped = AtomicBoolean(false)
        val callbacks = AtomicInteger(0)
        val handler = handler(gate, outcome = { VaultUnlockOutcome.Ok(emptyMap()) }, dropped = dropped)
        handler.onLocked = { callbacks.incrementAndGet() }
        handler.onResumed = { callbacks.incrementAndGet() }
        assertEquals("""{"ok":true}""", handler.lockVerb())
        assertEquals(VaultGate.Phase.LOCKED_RUNNING, gate.phase)
        assertTrue(dropped.get())
        assertEquals(1, callbacks.get(), "onLocked paused the dependents")
        assertEquals("""{"ok":true}""", handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"p"}"""))
        assertEquals(VaultGate.Phase.UNLOCKED, gate.phase)
        assertEquals(2, callbacks.get(), "onResumed resumed them")
    }

    @Test
    fun `unlocking an unlocked daemon answers already_unlocked and checks nothing`() = runBlocking {
        var attempts = 0
        val handler =
            handler(VaultGate.unlocked()) {
                attempts++
                VaultUnlockOutcome.Ok(emptyMap())
            }
        assertEquals("already_unlocked", errorOf(handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"whatever"}""")))
        assertEquals(0, attempts, "the attempt is not even made")
    }

    @Test
    fun `locking a waiting or locked daemon is a no-op that answers ok`() = runBlocking {
        val gate = lockedGate()
        val dropped = AtomicBoolean(false)
        val handler = handler(gate, outcome = { VaultUnlockOutcome.Ok(emptyMap()) }, dropped = dropped)
        assertEquals("""{"ok":true}""", handler.lockVerb())
        assertEquals(VaultGate.Phase.WAITING, gate.phase)
        assertFalse(dropped.get(), "nothing runs yet, nothing to drop or pause")
        assertEquals("""{"ok":true}""", handler.lockVerb(), "idempotent")
    }

    @Test
    fun `locking an unlocked daemon drops the data and pauses`() = runBlocking {
        val gate = VaultGate.unlocked()
        val dropped = AtomicBoolean(false)
        val locked = AtomicInteger(0)
        val handler = handler(gate, outcome = { VaultUnlockOutcome.Ok(emptyMap()) }, dropped = dropped)
        handler.onLocked = { locked.incrementAndGet() }
        assertEquals("""{"ok":true}""", handler.lockVerb())
        assertEquals(VaultGate.Phase.LOCKED_RUNNING, gate.phase)
        assertTrue(dropped.get())
        assertEquals(1, locked.get())
        assertTrue(gate.locked)
    }

    @Test
    fun `a daemon without a vault answers both verbs vault_absent`() = runBlocking {
        val handler = handler(null)
        assertEquals("vault_absent", errorOf(handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"p"}""")))
        assertEquals("vault_absent", errorOf(handler.lockVerb()))
    }

    @Test
    fun `the passphrase chars are scrubbed after the attempt`() = runBlocking {
        val gate = lockedGate()
        val attemptSaw = AtomicReference<CharArray>()
        val attemptArray = AtomicReference<CharArray>()
        val handler =
            handler(gate) { pass ->
                attemptSaw.set(pass.copyOf())
                attemptArray.set(pass)
                VaultUnlockOutcome.BadPassphrase
            }
        handler.unlockVerb("""{"verb":"vault.unlock","passphrase":"typed-secret"}""")
        assertTrue(String(attemptSaw.get()) == "typed-secret", "the attempt saw the passphrase")
        assertEquals("\u0000".repeat("typed-secret".length), String(attemptArray.get()), "scrubbed after use")
    }

    companion object {
        private const val GOOD = "right-passphrase"
    }
}
