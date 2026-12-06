package dev.hermeskotlin.android.pebble

import android.app.Application
import dev.hermeskotlin.android.notify.notifyModule
import dev.hermeskotlin.android.wear.wearModule
import dev.hermeskotlin.android.wear.wearPlatformModule
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.ui.di.sharedModules
import dev.hermeskotlin.wearlink.LateWatchReady
import dev.hermeskotlin.wearlink.WatchScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The relay talks to every watch through [RoutingOutbox]. Whatever [WatchOutbox] offers a Wear OS watch has to
 * reach the Wear OS outbox through it: a call left to the interface's default answers "no" without asking the watch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RoutingOutboxTest {

    /** Stands in for the Wear OS Data Layer outbox: says yes to everything and keeps what it was asked. */
    private class RecordingWear : WatchOutbox {
        val calls = mutableListOf<String>()
        val readiness = mutableListOf<Pair<String, LateWatchReady>>()

        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            calls += "send"
            return true
        }

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
            calls += "stream"
            return true
        }

        override suspend fun watchReachable(node: String): Boolean {
            calls += "watchReachable"
            return true
        }

        override suspend fun lateReplyReady(node: String, ready: LateWatchReady): Boolean {
            calls += "lateReplyReady"
            readiness += node to ready
            return true
        }
    }

    private val ready = LateWatchReady("ask-1", WatchScope("gateway.example"), "stored-1", 7)

    @After
    fun tearDown() {
        stopKoin()
    }

    private fun routing(wear: WatchOutbox): RoutingOutbox {
        val koin = startKoin {
            androidContext(RuntimeEnvironment.getApplication())
            modules(sharedModules + notifyModule + wearModule + wearPlatformModule)
        }.koin
        return RoutingOutbox(wear, koin.get<PebbleOutbox>())
    }

    @Test
    fun aWearWatchIsAskedWhetherItsReplyIsReadyForALateReading() = runBlocking {
        val wear = RecordingWear()
        val outbox = routing(wear)

        assertTrue("the Wear OS outbox's answer is the answer", outbox.lateReplyReady("wear-node", ready))
        assertEquals(listOf("wear-node" to ready), wear.readiness)
    }

    @Test
    fun aPebbleIsNeverAskedForALateReading() = runBlocking {
        val wear = RecordingWear()
        val outbox = routing(wear)

        assertFalse(outbox.lateReplyReady(PebbleOutbox.NODE_PREFIX + "watch-1", ready))
        assertFalse(outbox.watchReachable(PebbleOutbox.NODE_PREFIX + "watch-1"))
        assertEquals(emptyList<String>(), wear.calls)
    }

    @Test
    fun everythingAWearWatchCanBeAskedGoesToTheWearOutbox() = runBlocking {
        val wear = RecordingWear()
        val outbox = routing(wear)

        assertTrue(outbox.send("wear-node", "/herald/status", ByteArray(0)))
        assertTrue(outbox.stream("wear-node", "/herald/speech", ByteArray(0)))
        assertTrue(outbox.watchReachable("wear-node"))
        assertTrue(outbox.lateReplyReady("wear-node", ready))
        assertEquals(listOf("send", "stream", "watchReachable", "lateReplyReady"), wear.calls)
    }
}
