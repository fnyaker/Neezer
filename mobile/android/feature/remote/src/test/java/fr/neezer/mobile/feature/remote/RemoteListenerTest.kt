package fr.neezer.mobile.feature.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import uniffi.nz_ffi.RemotePhase

/**
 * Audit findings 16 and 17 for the remote control, on the JVM: the listener a
 * model leaves in Rust, the sheet's first reads kept off Main, and a status
 * pushed from Rust's thread never writing back over a tap.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteListenerTest {
    private val dispatcher = StandardTestDispatcher()

    /**
     * 100 remote buttons drawn, opened and gone (the player sheet opened 100
     * times) leave 0 listeners. The old model had no way out: each one stayed
     * in the core's list — 100 after 100 openings, each holding a dead model and
     * each called on every status.
     */
    @Test
    fun `a hundred buttons drawn and gone leave no listener`() = runTest(dispatcher) {
        val service = FakeRemoteService()
        var peak = 0
        repeat(100) {
            val model = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { _, _ -> })
            model.open()
            runCurrent()
            model.resumeHostAtStart()
            runCurrent()
            peak = maxOf(peak, service.liveListeners)
            model.close()
            model.dispose()
        }
        assertEquals("100 buttons, 0 listeners left", 0, service.liveListeners)
        assertEquals("one listener per live model, even subscribed from two paths", 1, peak)

        // A disposed model hears nothing; a live one hears the change once.
        val gone = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { _, _ -> })
        val kept = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { _, _ -> })
        gone.resumeHostAtStart()
        kept.resumeHostAtStart()
        runCurrent()
        gone.dispose()
        service.push(FakeRemoteService.statusOf(role = "controlled", who = "Contrôlé par Léa"))
        // It read the status once at subscription (it was idle), and heard nothing after.
        assertEquals("", gone.state.value.status?.who)
        assertEquals("Contrôlé par Léa", kept.state.value.status?.who)
        kept.dispose()
        assertEquals(0, service.liveListeners)
    }

    /**
     * #518: the owner's player passed a title the friend tapped. Two models listen
     * (the player bar's button and the controller screen): the sentence is toasted
     * ONCE per new count, not once per model, and a repeat of the count is silent.
     */
    @Test
    fun `the owners give up is toasted once whatever listens`() = runTest(dispatcher) {
        RemoteFaults.reset()
        val service = FakeRemoteService()
        val said = mutableListOf<String>()
        val bar = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { text, _ -> said += text })
        val screen = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { text, _ -> said += text })
        bar.resumeHostAtStart()
        screen.resumeHostAtStart()
        runCurrent()
        val sentence = "YouTube est injoignable depuis le serveur : titre passé"
        val grant = FakeRemoteService.grant()
        fun live(faults: Long) = FakeRemoteService.statusOf(
            role = "controller", grant = grant, phase = RemotePhase.LIVE, online = true,
            fault = sentence.takeIf { faults > 0 }, faults = faults,
        )
        service.push(live(0))
        assertEquals("nothing passed, nothing said", emptyList<String>(), said)
        service.push(live(1))
        assertEquals("said once, by one of the two", listOf(sentence), said)
        service.push(live(1))
        assertEquals("the same count again is not news", 1, said.size)
        service.push(live(2))
        assertEquals("the next give-up is said", 2, said.size)
        bar.dispose()
        screen.dispose()
        RemoteFaults.reset()
    }

    /**
     * MOBILEKT07-13: Rust pushes a status only on change, so a model subscribing AFTER
     * the host settled never heard it. It now reads the status once on subscription:
     * a friend already driving shows on a fresh model that no listener ever called.
     */
    @Test
    fun `a model subscribing after the status settled reads it once`() = runTest(dispatcher) {
        val service = FakeRemoteService()
        service.status = FakeRemoteService.statusOf(
            role = "controlled",
            who = "Contrôlé par Léa",
            controllers = listOf(RemoteControllerStub()),
        )
        val model = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { _, _ -> })
        assertEquals(null, model.state.value.status)
        model.resumeHostAtStart()
        runCurrent()
        assertEquals(1, model.state.value.status?.controllers?.size)
        assertEquals("Contrôlé par Léa", model.state.value.status?.who)
        model.dispose()
    }

    /**
     * **RemoteModel:133 off Main.** The sheet's first reads — the subscription,
     * the levels, the durations and the remembered links — each cross JNI and
     * take locks the remote thread holds while it publishes. They used to run on
     * the scope's thread (Main in the app); now all 4 run on the io pool, 0 on
     * Main, and the sheet still paints the levels and the links.
     */
    @Test
    fun `the sheet's first reads run off the main thread`() = runBlocking {
        val main = Executors.newSingleThreadExecutor { Thread(it, "nz-test-main") }
        val io = Executors.newSingleThreadExecutor { Thread(it, "nz-test-io") }
        val scope = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher())
        try {
            val service = FakeRemoteService(links = mutableListOf(FakeRemoteService.link(id = "a")))
            service.cached += FakeRemoteService.link(id = "kept")
            val model = RemoteModel(service, scope, io = io.asCoroutineDispatcher(), writes = scope, toast = { _, _ -> })
            model.open()
            withTimeout(10_000) {
                model.state.first { it.linksLoaded && it.levels.isNotEmpty() && it.durations.isNotEmpty() }
            }
            model.close()
            model.dispose()
            val calls = service.readThreads.toList()
            assertEquals(
                "subscribe, levels, durations, cachedLinks: $calls",
                setOf("subscribe", "levels", "durations", "cachedLinks"),
                calls.map { it.substringBefore('@') }.toSet(),
            )
            assertEquals("reads on Main: $calls", 0, calls.count { it.endsWith("@nz-test-main") })
            assertEquals(listOf("a"), model.state.value.links.map { it.id })
        } finally {
            scope.cancel()
            main.shutdownNow()
            io.shutdownNow()
        }
    }

    /**
     * A status pushed from Rust's thread never writes back over a tap: 2 000
     * label edits on this thread, each checked after two more pushes landed,
     * while another thread pushes statuses without pause — 0 lost.
     */
    @Test
    fun `a status from a background thread never loses a tap`() = runTest(dispatcher) {
        val service = FakeRemoteService()
        val model = RemoteModel(service, backgroundScope, io = dispatcher, writes = backgroundScope, toast = { _, _ -> })
        model.resumeHostAtStart()
        runCurrent()
        val pushes = AtomicInteger()
        val stop = AtomicBoolean(false)
        val rust = Thread {
            var n = 0
            while (!stop.get()) {
                service.push(FakeRemoteService.statusOf(role = "controlled", who = "Contrôlé par ${n++ % 7}"))
                pushes.incrementAndGet()
            }
        }
        rust.start()
        var lost = 0
        try {
            repeat(2_000) { round ->
                model.setLabel("Léa $round")
                val seen = pushes.get()
                while (pushes.get() < seen + 2 && rust.isAlive) Thread.onSpinWait()
                if (model.state.value.label != "Léa $round") lost++
            }
        } finally {
            stop.set(true)
            rust.join()
        }
        assertEquals("taps lost to a racing push, of 2 000", 0, lost)
        assertTrue("the pushes landed too", model.state.value.status?.who?.startsWith("Contrôlé par") == true)
        model.dispose()
    }
}
