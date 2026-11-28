package org.krost.unidrive.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.hydration.PauseGate
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

/** gkrost/unidrive-cli#1083: the provider's push channel is told about every pause and resume, in order. */
class RemoteChangeChannelPauseTest {
    @Test
    fun `the provider is told pause then resume in the order they happened`() =
        runBlocking {
            val told = CopyOnWriteArrayList<Boolean>()
            val done = CompletableDeferred<Unit>()
            val provider =
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CloudProvider::class.java)) { _, method, args ->
                    if (method.name == "onRemoteChangePaused") {
                        told += args[0] as Boolean
                        if (told.size == 3) done.complete(Unit)
                    }
                    null
                } as CloudProvider
            val gate = PauseGate()
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                RemoteChangeChannelPause.attach(provider, gate, scope)

                gate.pause("user", auto = false)
                gate.resume()
                gate.pause("quota", auto = true)
                withTimeout(5_000) { done.await() }

                assertEquals(listOf(true, false, true), told.toList())
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }

    @Test
    fun `a pause that landed before attach closes the channel`() =
        runBlocking {
            val told = CopyOnWriteArrayList<Boolean>()
            val done = CompletableDeferred<Unit>()
            val provider =
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CloudProvider::class.java)) { _, method, args ->
                    if (method.name == "onRemoteChangePaused") {
                        told += args[0] as Boolean
                        done.complete(Unit)
                    }
                    null
                } as CloudProvider
            val gate = PauseGate()
            gate.pause("user", auto = false)
            val scope = CoroutineScope(Dispatchers.Default)
            try {
                RemoteChangeChannelPause.attach(provider, gate, scope)
                withTimeout(5_000) { done.await() }

                assertEquals(listOf(true), told.toList())
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }
}
