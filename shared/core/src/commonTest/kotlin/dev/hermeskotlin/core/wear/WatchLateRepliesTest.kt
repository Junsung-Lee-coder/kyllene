package dev.hermeskotlin.core.wear

import dev.hermeskotlin.core.auth.AuthApi
import dev.hermeskotlin.core.auth.NativeSession
import dev.hermeskotlin.core.auth.NativeTokens
import dev.hermeskotlin.core.auth.PersistentCookiesStorage
import dev.hermeskotlin.core.auth.VerifiedAccounts
import dev.hermeskotlin.core.bots.BotChats
import dev.hermeskotlin.core.bots.BotsApi
import dev.hermeskotlin.core.chat.ChatHost
import dev.hermeskotlin.core.chat.ChatMessage
import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.connection.ConnectionState
import dev.hermeskotlin.core.gateway.GatewayRepository
import dev.hermeskotlin.core.gateway.SavedGateway
import dev.hermeskotlin.core.profiles.ProfileStore
import dev.hermeskotlin.core.rpc.FakeGateway
import dev.hermeskotlin.core.rpc.json
import dev.hermeskotlin.core.sessions.SessionsApi
import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.core.settings.SettingsStore
import dev.hermeskotlin.core.storage.InMemoryKeyValueStore
import dev.hermeskotlin.core.voice.AudioApi
import dev.hermeskotlin.core.voice.LatestVoiceReplies
import dev.hermeskotlin.core.voice.SpeechPlayer
import dev.hermeskotlin.core.voice.SpokenAudio
import dev.hermeskotlin.wearlink.LateWatchClip
import dev.hermeskotlin.wearlink.LateWatchReady
import dev.hermeskotlin.wearlink.PhoneStatus
import dev.hermeskotlin.wearlink.RecordedAsk
import dev.hermeskotlin.wearlink.WatchInput
import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplySpeech
import dev.hermeskotlin.wearlink.ReplyUpdate
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import io.ktor.client.engine.mock.toByteArray
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Late background completions after a Watch Talk ask on the real [WatchRelay], [ChatSession] and [FakeGateway].
 * Exercises the recorded watch ask path (proven spoken via recording payload) and checks that later autonomous
 * wake finals and standalone scheduled cron notes are voiced and streamed to the originating watch when phone
 * `readBackgroundCompletions` is on and the watch allows speech, while unmarked plain text, default-off settings
 * and watch speech-off stay silent for later completions without regressing immediate replies.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WatchLateRepliesTest {

    private class Packet(val node: String, val path: String, val data: ByteArray)

    private class RecordingOutbox : WatchOutbox {
        val messages = MutableStateFlow<List<Packet>>(emptyList())
        val streams = MutableStateFlow<List<Packet>>(emptyList())

        override suspend fun send(node: String, path: String, data: ByteArray): Boolean {
            messages.update { it + Packet(node, path, data) }
            return true
        }

        var readyAck: CompletableDeferred<Boolean>? = null
        val readyRequest = CompletableDeferred<LateWatchReady>()
        override suspend fun lateReplyReady(node: String, ready: LateWatchReady): Boolean {
            if (node != "watch-1") return false
            readyRequest.complete(ready)
            return readyAck?.await() ?: true
        }

        var reachable = true
        override suspend fun watchReachable(node: String): Boolean = reachable && node == "watch-1"

        override suspend fun stream(node: String, path: String, data: ByteArray): Boolean {
            streams.update { it + Packet(node, path, data) }
            return true
        }

        fun replies(): List<ReplyUpdate> = messages.value
            .filter { it.path == WearPaths.REPLY }
            .mapNotNull { WearJson.decode<ReplyUpdate>(it.data) }
    }

    /** Holds the gateway's next answer to whose session this is: [entered] once it is asked, answered on [release]. */
    private class HeldAccountCheck {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    private class Rig(
        val relay: WatchRelay,
        val gateway: FakeGateway,
        val outbox: RecordingOutbox,
        val speakBodies: MutableStateFlow<List<String>>,
        val latest: LatestVoiceReplies,
        val phonePlays: MutableStateFlow<Int>,
        val account: MutableStateFlow<String?>,
        val laterSynthesisGate: CompletableDeferred<Unit>?,
        val laterSynthesisEntered: CompletableDeferred<Unit>,
        val phoneAtStart: CompletableDeferred<Unit>,
        val phoneReady: CompletableDeferred<Unit>?,
        val phoneFinished: CompletableDeferred<Unit>,
        val settings: SettingsStore,
        val transcriptionEntered: CompletableDeferred<Unit>,
        val transcriptionCount: MutableStateFlow<Int>,
        val transcribe: CompletableDeferred<Unit>?,
        val immediateEntered: CompletableDeferred<Unit>,
        val finishImmediateTts: CompletableDeferred<Unit>?,
        val freshAuthEntered: CompletableDeferred<Unit>,
        val finishFreshAuth: CompletableDeferred<Unit>?,
        val heldAccountCheck: MutableStateFlow<HeldAccountCheck?>,
        val setHistory: (String) -> Unit,
    )

    private val watchNode = "watch-1"
    private val watchScope = WatchScope(FakeGateway.URL.value, "rin")
    private val prompt6 = """{"id":6,"role":"user","content":"Remind me in 15 minutes"}"""
    private val ack7 = """{"id":7,"role":"assistant","content":"Set."}"""

    private fun rows(vararg row: String) = """{"session_id":"stored-1","messages":[${row.joinToString(",")}]}"""

    private fun stamped(type: String, admission: String, generation: Long, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"rt1","admission_id":"$admission",""" +
            """"authority_epoch":1,"execution_generation":$generation,"payload":$payload}}"""

    private fun cronNote(id: Long, body: String, producer: String = "cron"): String {
        val text = "Cronjob Response: reminder\n(job_id: 0a1b2c3d4e5f)\n-------------\n\n$body"
        return """{"id":$id,"role":"user","content":${JsonPrimitive(text)},"display_kind":"internal_notification",""" +
            """"display_metadata":{"completion_note":[${JsonPrimitive("""["$producer","local:chat","u$id"]""")}]}}"""
    }

    private suspend fun TestScope.rig(readBackground: Boolean = true, holdLater: Boolean = false, holdPhone: Boolean = false, holdTranscribe: Boolean = false,
                                      holdImmediateTts: Boolean = false, fallback: Boolean = false, cold: Boolean = false,
                                      holdFreshAuth: Boolean = false): Rig {
        val store = InMemoryKeyValueStore()
        var history = rows()
        val speakBodies = MutableStateFlow<List<String>>(emptyList())
        val phonePlays = MutableStateFlow(0)
        val account = MutableStateFlow<String?>("u1")
        val laterSynthesisGate = if (holdLater) CompletableDeferred<Unit>() else null
        val laterSynthesisEntered = CompletableDeferred<Unit>()
        val phoneAtStart = CompletableDeferred<Unit>()
        val phoneReady = if (holdPhone) CompletableDeferred<Unit>() else null
        val phoneFinished = CompletableDeferred<Unit>()
        val transcriptionEntered = CompletableDeferred<Unit>()
        val transcriptionCount = MutableStateFlow(0)
        val transcribe = if (holdTranscribe) CompletableDeferred<Unit>() else null
        val immediateEntered = CompletableDeferred<Unit>()
        val finishImmediateTts = if (holdImmediateTts) CompletableDeferred<Unit>() else null
        val freshAuthEntered = CompletableDeferred<Unit>()
        val finishFreshAuth = if (holdFreshAuth) CompletableDeferred<Unit>() else null
        val heldAccountCheck = MutableStateFlow<HeldAccountCheck?>(null)
        var accountChecks = 0
        val gateway = FakeGateway(backgroundScope, reconnects = true).apply {
            ready = { """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""" }
            answer = { call ->
                when (call.method) {
                    "session.create" -> """{"session_id":"rt1","stored_session_id":"stored-1","execution_generation":1,"message_count":0,"messages":[],"info":{}}"""
                    "session.resume" -> """{"session_id":"rt1","running":false,"execution_generation":1}"""
                    "prompt.submit" -> """{"admission_id":"own","status":"queued","authority_epoch":1}"""
                    else -> "{}"
                }
            }
            http = { request ->
                when (request.url.encodedPath) {
                    "/api/auth/me" -> {
                        // The first request binds the account at ingress; park the refresh after the prompt is sent.
                        if (++accountChecks == 2 && holdFreshAuth) {
                            freshAuthEntered.complete(Unit)
                            finishFreshAuth!!.await()
                        }
                        heldAccountCheck.value?.let { held ->
                            held.entered.complete(Unit)
                            held.release.await()
                        }
                        json("""{"user_id":${account.value?.let(::JsonPrimitive)},"provider":"github"}""")
                    }
                    "/api/audio/transcribe" -> {
                        transcriptionCount.update { it + 1 }
                        transcriptionEntered.complete(Unit)
                        transcribe?.await()
                        json("""{"ok":true,"transcript":"Remind me in 15 minutes"}""")
                    }
                    "/api/audio/speak" -> {
                        val text = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                            .jsonObject.getValue("text").jsonPrimitive.content
                        speakBodies.update { it + text }
                        if (text == "Set.") {
                            immediateEntered.complete(Unit)
                            finishImmediateTts?.await()
                        } else {
                            laterSynthesisEntered.complete(Unit)
                            laterSynthesisGate?.await()
                        }
                        if (text == "Set." && fallback) json("{}", io.ktor.http.HttpStatusCode.BadRequest) else json("""{"data_url":"data:audio/mpeg;base64,AAAA","mime_type":"audio/mpeg"}""")
                    }
                    "/api/audio/tts-lease" -> json("""{"ok":true}""")
                    "/api/sessions/stored-1/messages" -> json(history)
                    else -> json("""{"ok":true}""")
                }
            }
            if (!cold) start(awaitConnected = true)
        }
        val tokens = NativeTokens(store).apply { set(FakeGateway.URL, NativeSession("access", "refresh")) }
        val auth = AuthApi(gateway.client, PersistentCookiesStorage(store), tokens)
        val gateways = GatewayRepository(store).apply { save(SavedGateway(FakeGateway.URL.value)) }
        val profiles = ProfileStore(store).apply { set(FakeGateway.URL, "rin") }
        val sessions = SessionsApi(gateway.client)
        val audio = AudioApi(gateway.client)
        val host = ChatHost(gateway.connection, sessions, backgroundScope)
        val bots = BotsApi(gateway.connection)
        val settings = SettingsStore(store, backgroundScope).apply {
            update { it.copy(readBackgroundCompletions = readBackground) }
            settings.first { it?.readBackgroundCompletions == readBackground }
        }
        val outbox = RecordingOutbox()
        val player = object : SpeechPlayer {
            override suspend fun play(audio: SpokenAudio) { phonePlays.update { it + 1 } }
            override suspend fun playIf(audio: SpokenAudio, mayStart: () -> Boolean): Boolean {
                phoneAtStart.complete(Unit)
                try {
                    phoneReady?.await()
                    if (!mayStart()) return false
                    play(audio)
                    return true
                } finally { phoneFinished.complete(Unit) }
            }
        }
        val accounts = VerifiedAccounts(gateway.connection, auth::me)
        val latest = LatestVoiceReplies(audio, player, backgroundScope,
            enabled = { settings.settings.value?.readBackgroundCompletions == true },
            account = accounts::owner, watchAccount = accounts::freshOwner)
        val relay = WatchRelay(
            gateways = gateways,
            auth = auth,
            profiles = profiles,
            connection = gateway.connection,
            sessions = sessions,
            audio = audio,
            host = host,
            appScope = backgroundScope,
            outbox = outbox,
            bots = bots,
            botChats = BotChats(bots),
            settings = settings,
            latestReplies = latest,
        )
        return Rig(relay, gateway, outbox, speakBodies, latest, phonePlays, account, laterSynthesisGate,
            laterSynthesisEntered, phoneAtStart, phoneReady, phoneFinished, settings,
            transcriptionEntered, transcriptionCount, transcribe, immediateEntered, finishImmediateTts,
            freshAuthEntered, finishFreshAuth, heldAccountCheck) { history = it }
    }

    /** Completes the originating watch ask on a brand-new chat (`stored-1`) and verifies its immediate reply. */
    private suspend fun TestScope.askAndFinishImmediate(
        rig: Rig,
        askId: String,
        recording: ByteArray?,
        text: String = "",
        speak: Boolean = true,
        recognized: Boolean = false,
        epoch: String = rig.latest.phoneEpoch(watchNode),
        inputOrder: Long = 1,
        marked: Boolean = true,
    ): ChatSession {
        val ask = WatchAsk(
            id = askId,
            text = text,
            chatId = null,
            speak = speak,
            audioType = if (recording != null) "audio/wav" else null,
            scope = watchScope,
            input = if (marked) WatchInput(epoch, inputOrder) else null,
            recognizedSpeech = recognized,
        )
        rig.relay.ask(watchNode, ask, recording)
        val session = rig.relay.session.filterNotNull().first()
        session.state.first { it.running && it.storedSessionId == "stored-1" }
        runCurrent()
        rig.gateway.socket.push(stamped("message.start", "own", 2, "{}"))
        rig.gateway.socket.push(stamped("message.complete", "own", 2, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
        rig.relay.busy.first { !it }
        val done = rig.outbox.replies().lastOrNull { it.askId == askId && it.phase == ReplyPhase.Done }
        assertNotNull(done, "originating watch ask must deliver ReplyPhase.Done")
        assertEquals("Set.", done.text)
        assertEquals("stored-1", done.chatId)
        if (speak) {
            assertEquals(ReplySpeech.Coming, done.speech)
            assertEquals(listOf("Set."), rig.speakBodies.value)
            val immediatePath = WearPaths.speechPath(askId, 0, 1, "audio/mpeg")
            assertTrue(
                rig.outbox.streams.value.any { it.node == watchNode && it.path == immediatePath },
                "immediate reply clip must be streamed to the originating watch",
            )
        } else {
            assertEquals(ReplySpeech.Off, done.speech)
            assertEquals(emptyList<String>(), rig.speakBodies.value)
            assertTrue(rig.outbox.streams.value.isEmpty())
        }
        return session
    }

    private fun Rig.beginRecorded(epoch: String = latest.phoneEpoch(watchNode), order: Long = 1, dispatchEpoch: String? = null) {
        val ask = WatchAsk("review", scope = watchScope, audioType = "audio/wav", input = WatchInput(epoch, order, dispatchEpoch))
        val (received, audio) = checkNotNull(RecordedAsk.read(RecordedAsk.write(ask, byteArrayOf(1))))
        relay.ask(watchNode, received, audio)
    }

    private suspend fun Rig.refreshedPhoneEpoch(): String {
        relay.status(watchNode, requestId = "reconnect")
        return checkNotNull(outbox.messages.first { rows -> rows.any { it.path == WearPaths.STATUS } }
            .first { it.path == WearPaths.STATUS }.let { WearJson.decode<PhoneStatus>(it.data)?.lateEpoch })
    }

    private suspend fun TestScope.waitForTurn(s: Rig): ChatSession = s.relay.session.filterNotNull().first().also {
        it.state.first { state -> state.running && state.storedSessionId == "stored-1" }
        runCurrent()
    }

    private fun Rig.completeTurn() {
        gateway.socket.push(stamped("message.start", "own", 2, "{}"))
        gateway.socket.push(stamped("message.complete", "own", 2, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
    }

    private suspend fun TestScope.changeAuthority(s: Rig, pairing: Boolean) {
        if (pairing) {
            s.outbox.reachable = false
            s.relay.lateWatches(emptySet())
            runCurrent()
            s.outbox.reachable = true
            s.relay.lateWatches(setOf(watchNode))
            s.latest.phoneEpoch(watchNode)
        } else {
            s.settings.update { it.copy(readBackgroundCompletions = false) }
            s.settings.settings.first { it?.readBackgroundCompletions == false }
            runCurrent()
            s.settings.update { it.copy(readBackgroundCompletions = true) }
            s.settings.settings.first { it?.readBackgroundCompletions == true }
            runCurrent()
        }
    }

    private suspend fun TestScope.retiredWhileTurnRuns(pairing: Boolean, beforeArm: Boolean) {
        val s = rig(holdTranscribe = beforeArm)
        try {
            s.beginRecorded()
            val session = if (beforeArm) {
                s.transcriptionEntered.await()
                check(s.latest.armedChat == null)
                changeAuthority(s, pairing)
                s.transcribe!!.complete(Unit)
                waitForTurn(s)
            } else {
                val active = waitForTurn(s)
                check(s.latest.armedChat === active) { "fixture failed to arm the original request" }
                changeAuthority(s, pairing)
                check(s.latest.armedChat == null) { "fixture failed to retire the first arm" }
                active
            }
            s.completeTurn()
            s.relay.busy.first { !it }
            check(s.outbox.replies().any { it.askId == "review" && it.phase == ReplyPhase.Done && it.text == "Set." })
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals(listOf(WearPaths.speechPath("review", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path },
                "retired Watch provenance must never arm for that request again")
        } finally { s.relay.close() }
    }

    @Test fun linkReturnCannotRearmARequestRetiredAfterFirstArm() = runTest(timeout = 10.seconds) {
        retiredWhileTurnRuns(pairing = true, beforeArm = false)
    }

    @Test fun linkReturnCannotArmARequestRetiredWhileStillTranscribing() = runTest(timeout = 10.seconds) {
        retiredWhileTurnRuns(pairing = true, beforeArm = true)
    }

    @Test fun settingReenabledCannotRearmARequestRetiredAfterFirstArm() = runTest(timeout = 10.seconds) {
        retiredWhileTurnRuns(pairing = false, beforeArm = false)
    }

    @Test fun settingReenabledCannotArmARequestRetiredWhileStillTranscribing() = runTest(timeout = 10.seconds) {
        retiredWhileTurnRuns(pairing = false, beforeArm = true)
    }

    @Test fun staleLinkStampAfterReconnectKeepsTheOrdinaryAskButNeverArms() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            changeAuthority(s, pairing = true)
            val fresh = s.refreshedPhoneEpoch()
            s.beginRecorded(epoch = old, order = 2, dispatchEpoch = fresh)
            runCurrent()
            assertEquals(1, s.gateway.sent("prompt.submit").size, "stale late-link stamp must not drop the ordinary ask")
            val session = waitForTurn(s)
            s.completeTurn()
            s.relay.busy.first { !it }
            assertTrue(s.outbox.replies().any { it.askId == "review" && it.phase == ReplyPhase.Done && it.text == "Set." })
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals(listOf(WearPaths.speechPath("review", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
        } finally { s.relay.close() }
    }

    @Test fun anOldRecordingReleasedAfterReconnectCannotReplaceTheActiveNewLinkAsk() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            val oldAsk = WatchAsk("old-recording", chatId = "old-chat", scope = watchScope,
                audioType = "audio/wav", input = WatchInput(old, 1))
            // Capture this frame before the break; finish delivering its existing channel after the new Ask is active.
            val oldFrame = RecordedAsk.write(oldAsk, byteArrayOf(1, 2, 3, 4))
            s.relay.expect()
            changeAuthority(s, pairing = true)
            s.beginRecorded(epoch = s.latest.phoneEpoch(watchNode), order = 2)
            val active = waitForTurn(s)
            check(s.transcriptionCount.value == 1 && s.gateway.sent("prompt.submit").size == 1)
            check(s.latest.armedChat === active && active.state.value.running)

            val (received, audio) = checkNotNull(RecordedAsk.read(oldFrame))
            s.relay.ask(watchNode, received, audio)
            runCurrent()
            assertEquals(1, s.transcriptionCount.value, "a retired upload must be refused before speech transcription")
            assertEquals(1, s.gateway.sent("prompt.submit").size)
            assertTrue(s.relay.session.value === active && active.state.value.running, "the active Ask may not be replaced or interrupted")
            assertTrue(s.latest.armedChat === active, "the old recording may not replace the slot")
            assertTrue(s.outbox.replies().none { it.askId == oldAsk.id })

            s.completeTurn()
            s.relay.busy.first { !it }
            assertTrue(s.outbox.replies().any { it.askId == "review" && it.phase == ReplyPhase.Done && it.text == "Set." })
            deliverWake(s, active, "15 minutes have passed.")
            assertEquals("review", s.offered().askId)
        } finally { s.relay.close() }
    }

    @Test fun dispatchUsesTheConfirmedLinkWithoutRebasingOldOrderOrRepeatingAnAsk() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            changeAuthority(s, pairing = true)
            val fresh = s.refreshedPhoneEpoch()
            s.beginRecorded(epoch = fresh, order = 10, dispatchEpoch = fresh)
            val active = waitForTurn(s)
            check(s.transcriptionCount.value == 1 && s.latest.armedChat === active)
            listOf(WatchInput(old, 11, old), WatchInput(old, 9, fresh), WatchInput(fresh, 10, fresh)).forEachIndexed { i, input ->
                val stale = WatchAsk("obsolete-$i", chatId = "old-chat", scope = watchScope, audioType = "audio/wav", input = input)
                val (received, audio) = checkNotNull(RecordedAsk.read(RecordedAsk.write(stale, byteArrayOf(1))))
                s.relay.ask(watchNode, received, audio)
            }
            runCurrent()
            assertEquals(1, s.transcriptionCount.value, "old link, rebased lower ordinal and duplicate ordinal all fail before ASR")
            assertEquals(1, s.gateway.sent("prompt.submit").size)
            assertTrue(s.relay.session.value === active && s.latest.armedChat === active)
            s.completeTurn()
            s.relay.busy.first { !it }
            deliverWake(s, active, "15 minutes have passed.")
            assertEquals("review", s.offered().askId)
        } finally { s.relay.close() }
    }

    @Test fun anAskStampedForALinkRetiredOnTheWayIsToldItFailedAndNothingIsDispatched() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            // The watch committed this recording on the old link; that link is gone before its channel is read.
            s.relay.expect()
            changeAuthority(s, pairing = true)
            s.beginRecorded(epoch = old)
            s.relay.busy.first { !it }
            runCurrent()
            val told = s.outbox.replies().filter { it.askId == "review" }
            assertEquals(listOf(ReplyPhase.Failed), told.map { it.phase }, "a refused ask ends with its own reply, once: the watch waits on nothing else")
            assertEquals(1, told.single().seq, "newer than the watch's own first state of the ask")
            assertNotNull(told.single().error)
            assertEquals(null, told.single().scope, "it ends the ask and names nothing the watch could adopt")
            assertEquals(0, s.transcriptionCount.value, "refused before speech transcription")
            assertEquals(0, s.gateway.sent("prompt.submit").size)
            assertEquals(null, s.relay.session.value)
            assertEquals(null, s.latest.armedChat)
            assertTrue(s.outbox.streams.value.isEmpty())
        } finally { s.relay.close() }
    }

    @Test fun anAskWhoseLinkRetiresBeforeItsTurnBeginsIsToldItFailed() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            // Read off its channel on the current link; the watch drops off before the relay starts its turn.
            s.beginRecorded()
            s.relay.lateWatches(emptySet())
            s.relay.busy.first { !it }
            runCurrent()
            val told = s.outbox.replies().filter { it.askId == "review" }
            assertEquals(listOf(ReplyPhase.Failed), told.map { it.phase })
            assertEquals(0, s.transcriptionCount.value)
            assertEquals(0, s.gateway.sent("prompt.submit").size)
            assertEquals(null, s.latest.armedChat)
        } finally { s.relay.close() }
    }

    @Test fun onlyARefusedAskTheWatchStillWaitsOnIsToldAndTheActiveAskGoesOn() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            changeAuthority(s, pairing = true)
            val fresh = s.refreshedPhoneEpoch()
            s.beginRecorded(epoch = fresh, order = 10, dispatchEpoch = fresh)
            val active = waitForTurn(s)
            // Asked after the active one but stamped for the retired link: the watch waits on it. A lower ordinal was
            // asked past on the watch too, and the active ask's own ordinal is that ask again: neither is owed a word.
            listOf("newer" to WatchInput(old, 11, old), "older" to WatchInput(old, 9, fresh), "repeat" to WatchInput(fresh, 10, fresh)).forEach { (id, input) ->
                val stale = WatchAsk(id, chatId = "old-chat", scope = watchScope, audioType = "audio/wav", input = input)
                val (received, audio) = checkNotNull(RecordedAsk.read(RecordedAsk.write(stale, byteArrayOf(1))))
                s.relay.ask(watchNode, received, audio)
            }
            runCurrent()
            val told = s.outbox.replies().filter { it.askId != "review" }
            assertEquals(listOf("newer"), told.map { it.askId })
            assertEquals(ReplyPhase.Failed, told.single().phase)
            assertEquals(null, told.single().chatId, "a refusal may not move the watch back to the chat it was asked in")
            assertEquals(null, told.single().scope)
            assertEquals(1, s.transcriptionCount.value, "none of them reaches speech transcription")
            assertTrue(s.relay.session.value === active && active.state.value.running, "the active ask may not be replaced or interrupted")
            assertTrue(s.outbox.replies().none { it.askId == "review" && it.phase == ReplyPhase.Failed })
            s.completeTurn()
            s.relay.busy.first { !it }
            assertTrue(s.outbox.replies().any { it.askId == "review" && it.phase == ReplyPhase.Done && it.text == "Set." })
        } finally { s.relay.close() }
    }

    @Test fun anAskOvertakenByATextNoticeBeforeItWasSentEndsOnItsOwnSequence() = runTest(timeout = 10.seconds) {
        val s = rig(holdTranscribe = true)
        try {
            s.beginRecorded()
            s.transcriptionEntered.await()
            // The watch typed something newer, and that text's own ask never arrives.
            s.relay.textInput(watchNode, WatchInput(s.latest.phoneEpoch(watchNode), 2))
            s.transcribe!!.complete(Unit)
            s.relay.busy.first { !it }
            runCurrent()
            val told = s.outbox.replies().filter { it.askId == "review" }
            assertEquals(ReplyPhase.Failed, told.last().phase, "an ask given up before it was sent ends with its own reply")
            assertEquals(1, told.count { it.phase == ReplyPhase.Failed })
            assertTrue(told.size > 1, "fixture: it had already told the watch it was transcribing")
            assertEquals((1..told.size).toList(), told.map { it.seq }, "on the ask's own sequence, after what it told before")
            assertEquals(null, told.last().chatId)
            assertEquals(null, told.last().scope)
            assertEquals(0, s.gateway.sent("prompt.submit").size, "nothing of it went to the gateway")
            assertEquals(null, s.latest.armedChat)
        } finally { s.relay.close() }
    }

    @Test fun aFrameThatComesAgainAfterItsAskWasDispatchedIsNeverToldItFailed() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val ask = WatchAsk("review", scope = watchScope, audioType = "audio/wav", input = WatchInput(s.latest.phoneEpoch(watchNode), 1))
            val frame = RecordedAsk.write(ask, byteArrayOf(1))
            fun deliver() {
                val (received, audio) = checkNotNull(RecordedAsk.read(frame))
                s.relay.ask(watchNode, received, audio)
            }
            deliver()
            waitForTurn(s)
            check(s.gateway.sent("prompt.submit").size == 1) { "fixture: the ask was dispatched" }
            // Its link retires and loses its clock; then another watch's ask takes the relay's turn.
            s.relay.lateWatches(emptySet())
            s.relay.ask("watch-2", WatchAsk("other", "hello", scope = watchScope))
            runCurrent()
            // The same frame again. Nothing shows this ask never ran, so nothing may be said of it: a refusal would
            // settle on the watch a request the gateway may still be answering.
            deliver()
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(s.outbox.replies().none { it.askId == "review" && (it.phase == ReplyPhase.Failed || it.phase == ReplyPhase.Done) },
                "a repeated frame of a dispatched ask was given an end")
        } finally { s.relay.close() }
    }

    @Test fun aWatchThatRestartedItsOrdinalsIsStillToldOfAnAskItsFreshLinkNeverTook() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            // Before the watch reboots: an ask at a high ordinal is taken and answered on its first link.
            askAndFinishImmediate(s, "before-reboot", byteArrayOf(1), inputOrder = 1_000_000)
            // It reboots: that link retires, a fresh one is stamped, and the watch's ordinals start low again.
            changeAuthority(s, pairing = true)
            val fresh = s.latest.phoneEpoch(watchNode)
            val ask = WatchAsk("after-reboot", scope = watchScope, audioType = "audio/wav", input = WatchInput(fresh, 7))
            val (received, audio) = checkNotNull(RecordedAsk.read(RecordedAsk.write(ask, byteArrayOf(1))))
            // The fresh link retires in turn before the recording's channel is read.
            s.relay.expect()
            changeAuthority(s, pairing = true)
            s.relay.ask(watchNode, received, audio)
            s.relay.busy.first { !it }
            runCurrent()
            val told = s.outbox.replies().filter { it.askId == "after-reboot" }
            assertEquals(listOf(ReplyPhase.Failed), told.map { it.phase },
                "what an earlier link took, at ordinals from before the reboot, says nothing of this link's ask")
            assertEquals(null, told.single().chatId)
            assertEquals(null, told.single().scope)
            assertEquals(1, s.transcriptionCount.value, "only the ask from before the reboot was ever transcribed")
            assertEquals(1, s.gateway.sent("prompt.submit").size)
        } finally { s.relay.close() }
    }

    @Test fun aFrameWhoseLinkIsNoLongerOnRecordGetsNoWord() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val first = s.latest.phoneEpoch(watchNode)
            // The watch comes and goes until what was kept of its first link has been dropped.
            repeat(17) {
                s.relay.lateWatches(emptySet())
                s.latest.phoneEpoch(watchNode)
            }
            s.relay.expect()
            s.beginRecorded(epoch = first)
            s.relay.busy.first { !it }
            runCurrent()
            assertTrue(s.outbox.replies().none { it.askId == "review" },
                "nothing shows whether that link ever took this ask, so nothing may be said of it")
            assertEquals(0, s.transcriptionCount.value)
            assertEquals(0, s.gateway.sent("prompt.submit").size)
        } finally { s.relay.close() }
    }

    @Test fun aFreshAskWithTheNewLinkStampCanArmAfterReconnect() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            changeAuthority(s, pairing = true)
            val refreshed = s.latest.phoneEpoch(watchNode)
            assertFalse(old == refreshed)
            val session = askAndFinishImmediate(s, "fresh-link", byteArrayOf(1), epoch = refreshed)
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals("fresh-link", s.offered().askId)
        } finally { s.relay.close() }
    }

    @Test fun explicitRetirementBeforeFirstArmDoesNotCancelTheOrdinaryReply() = runTest(timeout = 10.seconds) {
        val s = rig(holdTranscribe = true)
        try {
            s.beginRecorded()
            s.transcriptionEntered.await()
            s.relay.retireLateSpeech(watchNode, "review")
            s.transcribe!!.complete(Unit)
            val session = waitForTurn(s)
            s.completeTurn()
            s.relay.busy.first { !it }
            assertTrue(s.outbox.replies().any { it.phase == ReplyPhase.Done && it.text == "Set." })
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals(listOf(WearPaths.speechPath("review", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
        } finally { s.relay.close() }
    }

    private suspend fun TestScope.immediateGoesFirst(fallback: Boolean) {
        val s = rig(holdImmediateTts = true, fallback = fallback)
        try {
            s.beginRecorded()
            val session = waitForTurn(s)
            s.completeTurn()
            s.immediateEntered.await()
            check(s.outbox.replies().any { it.phase == ReplyPhase.Done && it.speech == ReplySpeech.Coming })
            deliverWake(s, session, "15 minutes have passed.")
            assertTrue(s.outbox.streams.value.isEmpty(), "late offer beat the still-pending immediate reply or fallback")
            s.finishImmediateTts!!.complete(Unit)
            s.relay.busy.first { !it }
            if (fallback) assertTrue(s.outbox.replies().any { it.speech == ReplySpeech.Unavailable })
            else assertEquals(WearPaths.speechPath("review", 0, 1, "audio/mpeg"), s.outbox.streams.value.first().path)
            s.offered()
        } finally { s.relay.close() }
    }

    @Test fun slowImmediateClipIsOfferedBeforeItsLateResult() = runTest(timeout = 10.seconds) { immediateGoesFirst(false) }
    @Test fun slowImmediateFallbackIsAnnouncedBeforeItsLateResult() = runTest(timeout = 10.seconds) { immediateGoesFirst(true) }

    @Test fun connectedButUnadvertisedNumberedWatchStillGetsItsOrdinaryReply() = runTest(timeout = 10.seconds) {
        val s = rig(readBackground = false)
        s.outbox.reachable = false // optional late capability, not ordinary connectivity
        try {
            val epoch = s.refreshedPhoneEpoch()
            s.relay.lateWatches(setOf(watchNode)) // confirmed connected node snapshot
            askAndFinishImmediate(s, "connected", byteArrayOf(1), epoch = epoch)
            assertEquals(1, s.transcriptionCount.value)
            assertEquals(1, s.gateway.sent("prompt.submit").size)
            assertEquals(null, s.latest.armedChat)
        } finally { s.relay.close() }
    }

    @Test fun sendingDoneDoesNotPermitAnIndependentChannelUntilTheWatchAdoptsIt() = runTest(timeout = 10.seconds) {
        val s = rig()
        val ack = CompletableDeferred<Boolean>()
        s.outbox.readyAck = ack
        try {
            val session = askAndFinishImmediate(s, "delayed-done", byteArrayOf(1))
            val done = s.outbox.replies().last { it.phase == ReplyPhase.Done }
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals(LateWatchReady(done.askId, watchScope, "stored-1", done.seq), s.outbox.readyRequest.await())
            assertFalse(s.outbox.streams.value.any { it.path == WearPaths.LATE_SPEECH })
            ack.complete(true)
            assertEquals("delayed-done", s.offered().askId)
            assertEquals(1, s.outbox.streams.value.count { it.path == WearPaths.LATE_SPEECH })
        } finally { s.relay.close() }
    }

    @Test fun anOlderWatchWithoutTheReadyAckStillGetsItsOrdinaryReply() = runTest(timeout = 10.seconds) {
        val s = rig()
        s.outbox.readyAck = CompletableDeferred()
        try {
            val session = askAndFinishImmediate(s, "older-watch", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals("older-watch", s.outbox.readyRequest.await().askId)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(listOf("Set."), s.speakBodies.value)
            assertEquals(listOf(WearPaths.speechPath("older-watch", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
            assertEquals(0, s.phonePlays.value)
        } finally { s.relay.close() }
    }

    @Test fun theOwnedTerminalBeforeSubmitAckNeedsNoSecondRunningTransition() = runTest(timeout = 10.seconds) {
        val s = rig()
        val prompt = CompletableDeferred<FakeGateway.Call>()
        val normal = s.gateway.answer
        s.gateway.answer = { call ->
            if (call.method == "prompt.submit") {
                prompt.complete(call)
                null
            } else normal(call)
        }
        try {
            s.beginRecorded()
            val submit = prompt.await()
            val chat = s.relay.session.filterNotNull().first()
            s.setHistory(rows(prompt6, ack7))
            s.completeTurn()
            chat.state.first { state -> !state.running && state.messages.any { it is ChatMessage.Assistant && it.text == "Set." } }
            assertTrue(s.outbox.replies().none { it.phase == ReplyPhase.Done })
            submit.socket.push(submit.reply("""{"admission_id":"own","status":"queued","authority_epoch":1}"""))
            runCurrent()
            assertEquals("Set.", s.outbox.replies().last { it.phase == ReplyPhase.Done }.text)
            assertEquals(listOf(WearPaths.speechPath("review", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
        } finally { s.relay.close() }
    }

    @Test fun aSameAccountReconnectMidTurnStillEndsTheAcceptedAskAsAnOrdinaryReply() = runTest(timeout = 10.seconds) {
        val s = rig()
        val normal = s.gateway.answer
        try {
            s.beginRecorded()
            val chat = waitForTurn(s)
            // The same account's gateway still runs the accepted turn; only the exact receipt is lost with the socket.
            s.gateway.answer = { call ->
                if (call.method == "session.resume") """{"session_id":"rt1","running":true,"execution_generation":1}""" else normal(call)
            }
            s.setHistory(rows(prompt6))
            s.gateway.socket.serverClose(1006)
            chat.state.first { it.runtimeSessionId == "rt1" && s.gateway.sockets.size == 2 && it.running }
            runCurrent()
            assertTrue(s.outbox.replies().none { it.askId == "review" && it.phase == ReplyPhase.Failed },
                "a lost receipt must not fail a turn that is still running")
            assertTrue(s.relay.busy.value, "the ask stays active while its accepted turn runs")

            s.setHistory(rows(prompt6, ack7))
            s.completeTurn()
            s.relay.busy.first { !it }
            val done = s.outbox.replies().last { it.askId == "review" && it.phase == ReplyPhase.Done }
            assertEquals("Set.", done.text)
            assertEquals("stored-1", done.chatId)
            assertEquals(ReplySpeech.Coming, done.speech)
            val immediatePath = WearPaths.speechPath("review", 0, 1, "audio/mpeg")
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })

            deliverWake(s, chat, "15 minutes have passed.")
            assertEquals(listOf("Set."), s.speakBodies.value, "an uncertain receipt is never late speech permission")
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })
            assertFalse(s.outbox.readyRequest.isCompleted, "no Done adoption is offered for late audio")
        } finally { s.relay.close() }
    }

    @Test fun aLostReceiptNeverReadsAnotherPromptsReplyAsTheAsk() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            s.beginRecorded()
            waitForTurn(s)
            // Reattached, the turn is over and the chat's newest prompt and reply are someone else's.
            s.setHistory(rows(prompt6, """{"id":8,"role":"user","content":"Something else"}""",
                """{"id":9,"role":"assistant","content":"Other."}"""))
            s.gateway.socket.serverClose(1006)
            s.relay.busy.first { !it }
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Done })
            assertEquals("Couldn't confirm the reply.", replies.last().error)
            assertTrue(replies.none { it.text.contains("Other.") }, "another prompt's reply is never this ask's")
            assertEquals(emptyList<String>(), s.speakBodies.value)
            assertTrue(s.outbox.streams.value.isEmpty())
        } finally { s.relay.close() }
    }

    private val staleReply = """{"id":7,"role":"assistant","content":"Stale."}"""

    /** A queued admission settled as cancelled before it ran: its own id, no execution generation. */
    private fun cancelledQueued(admission: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt1","admission_id":"$admission",""" +
            """"authority_epoch":1,"payload":{"admission_id":"$admission","outcome":"cancelled","status":"cancelled"}}}"""

    /** Queued ends pushed before the ACK: twice the pre-ACK receipt cap, so the exact receipt must overflow. */
    private val preAckFlood = 16

    /**
     * The recorded ask is admitted ("own") while another turn ("other") runs, and more queued ends arrive before its
     * ACK than the exact receipt keeps, so the receipt is Overflow: the relay follows it as an ordinary dispatched turn.
     */
    private suspend fun TestScope.queuedBehindAnotherTurn(s: Rig): ChatSession {
        val prompt = CompletableDeferred<FakeGateway.Call>()
        val normal = s.gateway.answer
        s.gateway.answer = { call ->
            if (call.method == "prompt.submit" && !prompt.isCompleted) {
                prompt.complete(call)
                null
            } else normal(call)
        }
        s.beginRecorded()
        val submit = prompt.await()
        val chat = s.relay.session.filterNotNull().first()
        s.gateway.socket.push(stamped("message.start", "other", 2, "{}"))
        chat.state.first { it.running }
        // A bounded flood of distinct queued ends before the ACK, well past the protocol's pre-ACK cap (8 today):
        // once over the cap the receipt stays Overflow, so the exact cap value does not matter here.
        repeat(preAckFlood) { s.gateway.socket.push(cancelledQueued("gone-$it")) }
        runCurrent()
        submit.socket.push(submit.reply("""{"admission_id":"own","status":"queued","authority_epoch":1}"""))
        runCurrent()
        assertEquals(null, s.latest.armedChat, "fixture: an uncertain receipt retires late speech at once")
        assertTrue(chat.state.value.running, "fixture: the turn ahead still runs")
        return chat
    }

    private fun Rig.assertStillAnswering(why: String) {
        val replies = outbox.replies().filter { it.askId == "review" }
        assertTrue(replies.none { it.phase == ReplyPhase.Done || it.phase == ReplyPhase.Failed }, why)
        assertTrue(replies.none { it.text.contains("Other.") || it.text.contains("Stale.") }, "another turn's reply is never this ask's")
        assertTrue(relay.busy.value, "the ask stays active: $why")
        assertEquals(emptyList<String>(), speakBodies.value)
        assertTrue(outbox.streams.value.isEmpty())
    }

    @Test fun anUncertainQueuedAskOutlivesTheTurnAheadAndEndsOnlyWithItsOwnFinal() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val chat = queuedBehindAnotherTurn(s)
            s.gateway.socket.push(stamped("message.complete", "other", 2, """{"admission_id":"other","text":"Other.","status":"complete"}"""))
            chat.state.first { !it.running }
            advanceTimeBy(5_000)
            runCurrent()
            s.assertStillAnswering("the turn ahead's end is not this ask's")

            s.gateway.socket.push(stamped("message.start", "own", 3, "{}"))
            chat.state.first { it.running }
            advanceTimeBy(16_000)
            runCurrent()
            s.assertStillAnswering("its own turn may run past the start wait")

            s.gateway.socket.push(stamped("message.complete", "own", 3, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
            s.relay.busy.first { !it }
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Failed })
            assertTrue(replies.none { it.text.contains("Other.") }, "the turn ahead's reply is never this ask's")
            val done = replies.single { it.phase == ReplyPhase.Done }
            assertEquals("Set.", done.text)
            assertEquals(ReplySpeech.Coming, done.speech)
            val immediatePath = WearPaths.speechPath("review", 0, 1, "audio/mpeg")
            assertEquals(listOf("Set."), s.speakBodies.value)
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })
            assertEquals(1, s.gateway.sent("prompt.submit").size)

            deliverWake(s, chat, "15 minutes have passed.")
            assertEquals(listOf("Set."), s.speakBodies.value, "an ordinary fallback never creates late speech")
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })
            assertFalse(s.outbox.readyRequest.isCompleted, "no Done adoption is offered for late audio")
        } finally { s.relay.close() }
    }

    @Test fun anUncertainAskStreamsNoChatWordsAndEndsOnceWithItsOwnFinal() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val chat = queuedBehindAnotherTurn(s)
            s.gateway.socket.push(stamped("message.complete", "other", 2, """{"admission_id":"other","text":"Other.","status":"complete"}"""))
            chat.state.first { !it.running }
            s.gateway.socket.push(stamped("message.start", "own", 3, "{}"))
            s.gateway.socket.push(stamped("message.delta", "own", 3, """{"text":"Own words"}"""))
            chat.state.first { state -> state.messages.any { it is ChatMessage.Assistant && it.text.contains("Own words") } }
            advanceTimeBy(1_000)
            runCurrent()
            // Even its own turn's words wait for its final: the chat's turn as shown is never provably its own.
            assertTrue(s.outbox.replies().none { it.askId == "review" && it.text.contains("Own words") },
                "an uncertain ask streams no chat text")

            // Its own end is missed in the chat; the next turn starts and streams into the open reply.
            s.gateway.socket.push(stamped("message.start", "next", 4, "{}"))
            s.gateway.socket.push(stamped("message.delta", "next", 4, """{"text":" Foreign words"}"""))
            chat.state.first { state -> state.messages.any { it is ChatMessage.Assistant && it.text.contains("Foreign words") } }
            advanceTimeBy(1_000)
            runCurrent()
            val waiting = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(waiting.none { it.text.contains("Own words") || it.text.contains("Foreign words") },
                "no chat words while uncertain, its own or another turn's")
            assertTrue(waiting.all { it.activity == null }, "no chat steps while uncertain")
            assertEquals(ReplyPhase.Working, waiting.last().phase, "where the chat stands is still told")
            s.assertStillAnswering("another turn's start is not this ask's end")

            // Its own final, told by its identity, is the one reply it ends with.
            s.gateway.socket.push(stamped("message.complete", "own", 3, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
            s.relay.busy.first { !it }
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Failed })
            assertTrue(replies.none { it.text.contains("Own words") || it.text.contains("Foreign words") || it.text.contains("Other.") })
            val done = replies.single { it.phase == ReplyPhase.Done }
            assertEquals("Set.", done.text)
            assertEquals(ReplySpeech.Coming, done.speech)
            assertEquals(listOf("Set."), s.speakBodies.value)
            assertEquals(listOf(WearPaths.speechPath("review", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
            assertEquals(1, s.gateway.sent("prompt.submit").size)
        } finally { s.relay.close() }
    }

    @Test fun anUncertainQueuedAskCancelledBeforeItRanEndsWithoutTheTurnAheadsReply() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val chat = queuedBehindAnotherTurn(s)
            s.gateway.socket.push(stamped("message.complete", "other", 2, """{"admission_id":"other","text":"Other.","status":"complete"}"""))
            chat.state.first { !it.running }
            runCurrent()
            s.assertStillAnswering("the turn ahead's end is not this ask's")

            s.gateway.socket.push(cancelledQueued("own"))
            s.relay.busy.first { !it }
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Failed })
            assertTrue(replies.none { it.text.contains("Other.") })
            val done = replies.single { it.phase == ReplyPhase.Done }
            assertEquals("", done.text)
            assertEquals(ReplySpeech.Off, done.speech)
            assertEquals(emptyList<String>(), s.speakBodies.value)
            assertTrue(s.outbox.streams.value.isEmpty())
        } finally { s.relay.close() }
    }

    @Test fun stoppingAnUncertainQueuedAskLeavesNothingForTheTurnsThatFollow() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            queuedBehindAnotherTurn(s)
            s.relay.stop("review")
            s.relay.busy.first { !it }
            runCurrent()
            s.gateway.socket.push(stamped("message.complete", "other", 2, """{"admission_id":"other","text":"Other.","status":"complete"}"""))
            s.gateway.socket.push(stamped("message.start", "own", 3, "{}"))
            s.gateway.socket.push(stamped("message.complete", "own", 3, """{"admission_id":"own","text":"Set.","status":"complete"}"""))
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Done || it.phase == ReplyPhase.Failed }, "a stopped ask is told nothing more")
            assertTrue(replies.none { it.text.contains("Other.") || it.text.contains("Set.") })
            assertFalse(s.relay.busy.value)
            assertEquals(emptyList<String>(), s.speakBodies.value)
            assertTrue(s.outbox.streams.value.isEmpty())
            assertEquals(1, s.gateway.sent("prompt.submit").size)
        } finally { s.relay.close() }
    }

    @Test fun aLostBubbleNeverReadsAnOlderIdenticalPromptsReplyAsTheAsk() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            s.beginRecorded()
            waitForTurn(s)
            // Reattached, the just-dispatched bubble is gone: the newest stored prompt has the same words, but it is an
            // older one, with its own reply, and nothing correlates either with this send.
            s.setHistory(rows(prompt6, staleReply))
            s.gateway.socket.serverClose(1006)
            s.relay.busy.first { !it }
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Done })
            assertEquals(1, replies.count { it.phase == ReplyPhase.Failed })
            assertEquals("Couldn't confirm the reply.", replies.last().error)
            assertTrue(replies.none { it.text.contains("Stale.") }, "an older identical prompt's reply is never this ask's")
            assertEquals(emptyList<String>(), s.speakBodies.value)
            assertTrue(s.outbox.streams.value.isEmpty())
            assertEquals(1, s.gateway.sent("prompt.submit").size)
        } finally { s.relay.close() }
    }

    @Test fun aSameAccountReconnectOverAnOlderIdenticalPromptEndsWithTheAsksOwnFinal() = runTest(timeout = 10.seconds) {
        val s = rig()
        val normal = s.gateway.answer
        try {
            s.beginRecorded()
            val chat = waitForTurn(s)
            s.gateway.answer = { call ->
                if (call.method == "session.resume") """{"session_id":"rt1","running":true,"execution_generation":1}""" else normal(call)
            }
            s.setHistory(rows(prompt6, staleReply))
            s.gateway.socket.serverClose(1006)
            chat.state.first { it.runtimeSessionId == "rt1" && s.gateway.sockets.size == 2 && it.running }
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            s.assertStillAnswering("the older identical prompt's reply does not end this ask")

            s.completeTurn()
            s.relay.busy.first { !it }
            val replies = s.outbox.replies().filter { it.askId == "review" }
            assertTrue(replies.none { it.phase == ReplyPhase.Failed })
            assertTrue(replies.none { it.text.contains("Stale.") })
            val done = replies.single { it.phase == ReplyPhase.Done }
            assertEquals("Set.", done.text)
            assertEquals(ReplySpeech.Coming, done.speech)
            val immediatePath = WearPaths.speechPath("review", 0, 1, "audio/mpeg")
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })
            assertEquals(1, s.gateway.sent("prompt.submit").size)

            deliverWake(s, chat, "15 minutes have passed.")
            assertEquals(listOf("Set."), s.speakBodies.value, "an uncertain receipt is never late speech permission")
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })
            assertFalse(s.outbox.readyRequest.isCompleted)
        } finally { s.relay.close() }
    }

    @Test fun immediateAndLateFinalsCanArriveDuringTheFreshAccountCheck() = runTest(timeout = 10.seconds) {
        finalsDuringFreshAccountCheck(keepAccount = true)
    }

    @Test fun bufferedFinalCannotSpeakWhenTheFreshAccountCheckRefusesIt() = runTest(timeout = 10.seconds) {
        finalsDuringFreshAccountCheck(keepAccount = false)
    }

    private suspend fun TestScope.finalsDuringFreshAccountCheck(keepAccount: Boolean) {
        val s = rig(holdFreshAuth = true)
        val result = "15 minutes have passed."
        try {
            s.beginRecorded()
            val chat = waitForTurn(s)
            s.freshAuthEntered.await()
            s.completeTurn()
            deliverWake(s, chat, result)
            val immediatePath = WearPaths.speechPath("review", 0, 1, "audio/mpeg")
            val auth = checkNotNull(s.finishFreshAuth)
            assertFalse(auth.isCompleted)
            assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path },
                "the immediate reply must finish even while fresh late authority is suspended")
            assertEquals("Set.", s.outbox.replies().last { it.phase == ReplyPhase.Done }.text)
            assertEquals(listOf("Set."), s.speakBodies.value, "buffered delivery is not permission to synthesize")
            if (!keepAccount) s.account.value = "other"
            auth.complete(Unit)
            runCurrent()
            if (keepAccount) {
                assertEquals("review", s.offered().askId)
                assertEquals(listOf("Set.", result), s.speakBodies.value)
            } else {
                assertEquals(null, s.latest.armedChat)
                assertEquals(listOf("Set."), s.speakBodies.value)
                assertEquals(listOf(immediatePath), s.outbox.streams.value.map { it.path })
            }
        } finally { s.relay.close() }
    }

    /** Pushes a live autonomous wake final and waits for [session] to publish it on [ChatSession.laterTurns]. */
    private suspend fun TestScope.deliverWake(rig: Rig, session: ChatSession, body: String) {
        val observed = MutableStateFlow<List<ChatSession.LaterTurn>>(emptyList())
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.laterTurns.collect { turn -> observed.update { it + turn } }
        }
        try {
            rig.gateway.socket.push(
                stamped("message.start", "wake1", 4, """{"display_kind":"process_complete","display_text":"Process finished","text":"(internal)"}"""),
            )
            rig.gateway.socket.push(
                stamped("message.complete", "wake1", 4, """{"admission_id":"wake1","text":${JsonPrimitive(body)},"status":"complete"}"""),
            )
            observed.first { list -> list.any { it is ChatSession.LaterTurn.Final && it.body == body && it.kind == ChatSession.LaterTurn.Kind.Wake } }
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
        } finally {
            collector.cancel()
        }
    }

    /** Pushes a standalone scheduled cron completion note and waits for [session] to publish it on [ChatSession.laterTurns]. */
    private suspend fun TestScope.deliverCronNote(rig: Rig, session: ChatSession, body: String) {
        val observed = MutableStateFlow<List<ChatSession.LaterTurn>>(emptyList())
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.laterTurns.collect { turn -> observed.update { it + turn } }
        }
        try {
            rig.setHistory(rows(prompt6, ack7, cronNote(8, "Pattern matched.", producer = "watch_match"), cronNote(9, body)))
            rig.gateway.socket.push(stamped("message.start", "cron1", 4, "{}"))
            rig.gateway.socket.push(stamped("message.complete", "cron1", 4, """{"admission_id":"cron1","text":"","status":"complete"}"""))
            observed.first { list -> list.any { it is ChatSession.LaterTurn.Final && it.body == body && it.kind == ChatSession.LaterTurn.Kind.CronNote } }
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun recordedWatchTalkReadsLaterWakeFinalOnOriginatingWatch() = runTest(timeout = 10.seconds) {
        val s = rig(readBackground = true, cold = true)
        try {
            assertEquals(ConnectionState.Idle, s.gateway.connection.state.value)
            val session = askAndFinishImmediate(s, askId = "ask-1", recording = byteArrayOf(1, 2, 3, 4))
            val immediateClipPath = WearPaths.speechPath("ask-1", 0, 1, "audio/mpeg")

            deliverWake(s, session, "15 minutes have passed.")

            assertEquals(
                listOf("Set.", "15 minutes have passed."),
                s.speakBodies.value,
                "a late autonomous wake final after a recorded Watch Talk ask must be voiced for the originating watch",
            )
            assertTrue(
                s.outbox.streams.value.any { it.node == watchNode && it.path != immediateClipPath },
                "a late autonomous wake final must stream voice audio to the originating watch node (streams=${s.outbox.streams.value.map { it.node to it.path }})",
            )
        } finally {
            s.relay.close()
        }
    }

    @Test
    fun recordedWatchTalkReadsLaterCronNoteOnOriginatingWatch() = runTest(timeout = 10.seconds) {
        val s = rig(readBackground = true)
        try {
            val session = askAndFinishImmediate(s, askId = "ask-cron", recording = byteArrayOf(1, 2, 3, 4))
            val immediateClipPath = WearPaths.speechPath("ask-cron", 0, 1, "audio/mpeg")

            deliverCronNote(s, session, "15 minutes have passed.")

            assertEquals(
                listOf("Set.", "15 minutes have passed."),
                s.speakBodies.value,
                "a late scheduled cron note after a recorded Watch Talk ask must be voiced for the originating watch",
            )
            assertTrue(
                s.outbox.streams.value.any { it.node == watchNode && it.path != immediateClipPath },
                "a late scheduled cron note must stream voice audio to the originating watch node (streams=${s.outbox.streams.value.map { it.node to it.path }})",
            )
        } finally {
            s.relay.close()
        }
    }

    @Test
    fun typedWatchAskDoesNotArmLateWakeFinal() = runTest(timeout = 10.seconds) {
        val s = rig(readBackground = true)
        try {
            val session = askAndFinishImmediate(
                s,
                askId = "ask-typed",
                recording = null,
                text = "Remind me in 15 minutes",
                marked = false,
            )

            deliverWake(s, session, "15 minutes have passed.")

            assertEquals(listOf("Set."), s.speakBodies.value, "unmarked plain text watch ask must not arm late reading")
            assertEquals(1, s.outbox.streams.value.size, "no late clip may be streamed for a typed watch ask")
        } finally {
            s.relay.close()
        }
    }

    private suspend fun Rig.offered(): LateWatchClip {
        val packets = outbox.streams.first { s -> s.any { it.path == WearPaths.LATE_SPEECH } }
        val packet = packets.single { it.path == WearPaths.LATE_SPEECH }
        assertEquals(watchNode, packet.node)
        assertEquals(0, phonePlays.value, "a Watch result must not use the Phone player")
        return assertNotNull(LateWatchClip.read(packet.data)).first
    }

    @Test
    fun recognizedWatchAskUsesSameWireRouteAndPhonePermitsOnlyTheExactClipOnce() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "recognized", null, "Remind me in 15 minutes", recognized = true)
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            assertEquals(watchScope, clip.scope)
            assertEquals("stored-1", clip.chatId)
            assertFalse(s.relay.allowLateSpeech("other-watch", clip))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip.copy(askId = "other")))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip.copy(chatId = "other")))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip.copy(scope = watchScope.copy(profile = "other"))))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip.copy(report = 99)))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip.copy(count = 2)))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip.copy(mimeType = "audio/wav")))
            assertTrue(s.relay.allowLateSpeech(watchNode, clip))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip), "retry must not authorize a second start")
        } finally { s.relay.close() }
    }

    @Test
    fun phoneTextAfterOfferRefusesTheWatchStart() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            s.latest.textInput()
            assertFalse(s.relay.allowLateSpeech(watchNode, clip))
        } finally { s.relay.close() }
    }

    // Two sentences, each too long to share the first clip with the other.
    private val twoClips =
        "The first check finished without a single failure and every part of it was written down for later reading. " +
            "The second check found two things that should be looked at again before anyone relies on what it reported."

    private suspend fun Rig.offeredClips(count: Int): List<LateWatchClip> =
        outbox.streams.first { s -> s.count { it.path == WearPaths.LATE_SPEECH } >= count }
            .filter { it.path == WearPaths.LATE_SPEECH }
            .map { assertNotNull(LateWatchClip.read(it.data)).first }

    @Test
    fun phoneTextTakenWhileTheWatchStartIsStillBeingCheckedRefusesIt() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            // The watch's request has arrived, and the phone is asking the gateway whose session this is.
            val held = HeldAccountCheck()
            s.heldAccountCheck.value = held
            val answer = async { s.relay.allowLateSpeech(watchNode, clip) }
            held.entered.await()
            s.heldAccountCheck.value = null
            s.latest.textInput()
            held.release.complete(Unit)
            assertFalse(answer.await(), "a start was granted although text was taken before the phone answered")
            assertFalse(s.relay.allowLateSpeech(watchNode, clip))
        } finally { s.relay.close() }
    }

    @Test
    fun phoneTextAfterAGrantedStartRefusesTheNextClipOfThatReading() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, twoClips)
            val (first, second) = s.offeredClips(2)
            assertEquals(listOf(0 to 2, 1 to 2), listOf(first.index to first.count, second.index to second.count))
            assertEquals(first.report, second.report)
            // The phone has answered for the first clip: on the watch it sounds by now, or is about to.
            assertTrue(s.relay.allowLateSpeech(watchNode, first))
            s.latest.textInput()
            assertFalse(s.relay.allowLateSpeech(watchNode, second), "the next clip was granted after newer phone input")
            assertFalse(s.relay.allowLateSpeech(watchNode, first))
        } finally { s.relay.close() }
    }

    @Test
    fun theClipsOfOneReadingAreGrantedOnceEachAndNeverAnEarlierOneAfterALater() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, twoClips)
            val (first, second) = s.offeredClips(2)
            assertFalse(s.relay.allowLateSpeech(watchNode, first.copy(index = 2)), "a clip outside its reading")
            assertFalse(s.relay.allowLateSpeech(watchNode, first.copy(report = first.report + 1)), "a reading never offered")
            assertTrue(s.relay.allowLateSpeech(watchNode, first))
            assertFalse(s.relay.allowLateSpeech(watchNode, first), "the same start asked for again")
            assertTrue(s.relay.allowLateSpeech(watchNode, second))
            assertFalse(s.relay.allowLateSpeech(watchNode, second), "the same start asked for again")
            assertFalse(s.relay.allowLateSpeech(watchNode, first), "an earlier clip after a later one")
        } finally { s.relay.close() }
    }

    @Test
    fun aStartAskedForAfterTheSettingWentOffAndOnAgainIsRefused() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            changeAuthority(s, pairing = false)
            assertEquals(null, s.latest.armedChat)
            assertFalse(s.relay.allowLateSpeech(watchNode, clip), "a clip offered under the earlier opt-in was granted")
        } finally { s.relay.close() }
    }

    @Test
    fun watchTextAtRelayBeforeFailedOrMissingAskRefusesTheWatchStart() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            s.relay.textInput(watchNode, WatchInput(s.latest.phoneEpoch(watchNode), 2))
            assertFalse(s.relay.allowLateSpeech(watchNode, clip))
        } finally { s.relay.close() }
    }

    @Test
    fun phoneTextDuringSynthesisNeverStreamsTheLateClip() = runTest(timeout = 10.seconds) {
        val s = rig(holdLater = true)
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            s.laterSynthesisEntered.await()
            s.latest.textInput()
            s.laterSynthesisGate!!.complete(Unit)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(listOf(WearPaths.speechPath("record", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
        } finally { s.relay.close() }
    }

    @Test
    fun phoneTextOvertakesTheRecordingUploadWithoutChangingItsImmediateReply() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val old = s.latest.phoneEpoch(watchNode)
            s.latest.textInput()
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1), epoch = old)
            assertEquals(null, s.latest.armedChat)
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals(listOf("Set."), s.speakBodies.value)
            assertEquals(1, s.outbox.streams.value.size)
        } finally { s.relay.close() }
    }

    @Test
    fun newerWatchTextOvertakesAnOlderRecordingBeforeItsChannelCloses() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val epoch = s.latest.phoneEpoch(watchNode)
            s.relay.textInput(watchNode, WatchInput(epoch, 2))
            s.relay.ask(watchNode, WatchAsk("older", scope = watchScope, input = WatchInput(epoch, 1)), byteArrayOf(1))
            runCurrent()
            assertEquals(null, s.relay.session.value)
            assertEquals(0, s.gateway.sent("prompt.submit").size)
            assertEquals(null, s.latest.armedChat)
            assertTrue(s.outbox.streams.value.isEmpty())
        } finally { s.relay.close() }
    }

    @Test
    fun watchOfferStillRequiresSameAccountAndPairAtStart() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            s.account.value = null
            assertFalse(s.relay.allowLateSpeech(watchNode, clip))
            s.account.value = "u2"
            assertFalse(s.relay.allowLateSpeech(watchNode, clip))
            s.account.value = "u1"
            val oldLink = s.latest.phoneEpoch(watchNode)
            s.relay.lateWatches(emptySet())
            s.relay.lateWatches(setOf(watchNode))
            val newLink = s.latest.phoneEpoch(watchNode)
            assertFalse(oldLink == newLink)
            assertFalse(s.relay.allowLateSpeech(watchNode, clip), "reconnect may not resurrect the old slot")
            assertEquals(null, s.latest.watchInput(watchNode, WatchInput(oldLink, 7), text = false), "late upload from the old link")
        } finally { s.relay.close() }
    }

    @Test
    fun watchTextAtRelayClosesThePhonePlayersActualStartGate() = runTest(timeout = 10.seconds) {
        val s = rig(holdPhone = true)
        try {
            val session = askAndFinishImmediate(s, "typed-origin", null, "Remind me in 15 minutes")
            val phone = s.latest.voiceInput()
            s.latest.follow(session, FakeGateway.URL, "rin", phone)
            deliverWake(s, session, "15 minutes have passed.")
            s.phoneAtStart.await()
            s.relay.textInput(watchNode, WatchInput(s.latest.phoneEpoch(watchNode), 2))
            s.phoneReady!!.complete(Unit)
            s.phoneFinished.await()
            assertEquals(0, s.phonePlays.value)
            assertFalse(s.latest.isLatest(phone))
        } finally { s.relay.close() }
    }

    @Test
    fun oldWatchRecordingWithNoInputStampKeepsItsImmediateVoiceOnly() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "old-watch", byteArrayOf(1), marked = false)
            deliverWake(s, session, "15 minutes have passed.")
            assertEquals(listOf("Set."), s.speakBodies.value)
            assertEquals(listOf(WearPaths.speechPath("old-watch", 0, 1, "audio/mpeg")), s.outbox.streams.value.map { it.path })
        } finally { s.relay.close() }
    }

    @Test
    fun aNewerPhoneVoiceTicketReplacesWatchAuthorityInTheSameSlot() = runTest(timeout = 10.seconds) {
        val s = rig()
        try {
            val session = askAndFinishImmediate(s, "record", byteArrayOf(1))
            deliverWake(s, session, "15 minutes have passed.")
            val clip = s.offered()
            val phone = s.latest.voiceInput()
            s.latest.follow(session, FakeGateway.URL, "rin", phone)
            assertEquals(session, s.latest.armedChat)
            assertFalse(s.relay.allowLateSpeech(watchNode, clip))
            assertTrue(s.latest.isLatest(phone))
        } finally { s.relay.close() }
    }

    @Test
    fun recordedWatchAskWithSettingOffKeepsImmediateReplyAndSilencesLateFinal() = runTest(timeout = 10.seconds) {
        assertFalse(AppSettings().readBackgroundCompletions, "reading background results aloud must stay off by default")
        val s = rig(readBackground = false)
        try {
            val session = askAndFinishImmediate(s, askId = "ask-off", recording = byteArrayOf(1, 2, 3, 4))

            deliverWake(s, session, "15 minutes have passed.")

            assertEquals(listOf("Set."), s.speakBodies.value, "setting OFF must keep late watch finals silent")
            assertEquals(1, s.outbox.streams.value.size, "setting OFF must not stream late watch clips")
        } finally {
            s.relay.close()
        }
    }

    @Test
    fun recordedWatchAskWithWatchSpeechOffKeepsBothImmediateAndLateSilent() = runTest(timeout = 10.seconds) {
        val s = rig(readBackground = true)
        try {
            val session = askAndFinishImmediate(s, askId = "ask-muted", recording = byteArrayOf(1, 2, 3, 4), speak = false)

            deliverWake(s, session, "15 minutes have passed.")

            assertEquals(emptyList<String>(), s.speakBodies.value, "watch speech OFF must not synthesize late finals")
            assertTrue(s.outbox.streams.value.isEmpty(), "watch speech OFF must not stream late clips")
        } finally {
            s.relay.close()
        }
    }
}
