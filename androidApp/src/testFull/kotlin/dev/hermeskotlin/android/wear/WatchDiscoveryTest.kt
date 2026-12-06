package dev.hermeskotlin.android.wear

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchDiscoveryTest {
    @Test
    fun emptyStartupCapabilityDoesNotRetireConnectedStatusLink() = runTest {
        val advertised = mutableListOf<Set<String>>()
        val connected = mutableListOf<Set<String>>()
        WatchDiscovery(backgroundScope, {}, { emptySet() }, { setOf(WATCH) }, advertised::add, connected::add).start()
        runCurrent()

        assertEquals(listOf(emptySet<String>()), advertised)
        assertEquals(listOf(setOf(WATCH)), connected)
    }

    @Test
    fun failedStartupCapabilityDoesNotRetireConnectedStatusLink() = runTest {
        val advertised = mutableListOf<Set<String>>()
        val connected = mutableListOf<Set<String>>()
        WatchDiscovery(backgroundScope, {}, { error("capability query failed") }, { setOf(WATCH) },
            advertised::add, connected::add).start()
        runCurrent()

        assertEquals(emptyList<Set<String>>(), advertised)
        assertEquals(listOf(setOf(WATCH)), connected)
    }

    @Test
    fun onlySuccessfulNodeSnapshotCanReportAWatchDisconnected() = runTest {
        lateinit var onCapabilityChanged: (Set<String>) -> Unit
        var nodeQuery: () -> Set<String> = { setOf(WATCH) }
        val connected = mutableListOf<Set<String>>()
        WatchDiscovery(backgroundScope, { onCapabilityChanged = it }, { setOf(WATCH) }, { nodeQuery() }, {}, connected::add).start()
        runCurrent()

        nodeQuery = { error("node query failed") }
        onCapabilityChanged(emptySet())
        runCurrent()
        assertEquals(listOf(setOf(WATCH)), connected)

        nodeQuery = { emptySet() }
        onCapabilityChanged(emptySet())
        runCurrent()
        assertEquals(listOf(setOf(WATCH), emptySet()), connected)
    }

    @Test
    fun olderSnapshotsCannotEraseNewerLiveEvidence() = runTest {
        lateinit var onCapabilityChanged: (Set<String>) -> Unit
        val startupCapability = CompletableDeferred<Set<String>>()
        val firstNodes = CompletableDeferred<Set<String>>()
        var nodeQuery = 0
        val advertised = mutableListOf<Set<String>>()
        val connected = mutableListOf<Set<String>>()
        val discovery = WatchDiscovery(backgroundScope, { onCapabilityChanged = it }, { startupCapability.await() },
            { if (nodeQuery++ == 0) firstNodes.await() else setOf(WATCH) }, advertised::add, connected::add)
        discovery.start()
        runCurrent()

        discovery.statusFrom(WATCH)
        onCapabilityChanged(setOf(WATCH))
        startupCapability.complete(emptySet())
        firstNodes.complete(emptySet())
        runCurrent()

        assertEquals(listOf(setOf(WATCH)), advertised)
        assertEquals(listOf(setOf(WATCH), setOf(WATCH)), connected)
    }

    private companion object {
        const val WATCH = "watch"
    }
}
