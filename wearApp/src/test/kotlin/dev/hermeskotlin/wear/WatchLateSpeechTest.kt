package dev.hermeskotlin.wear

import android.app.Application
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.os.Looper
import dev.hermeskotlin.wearlink.LateWatchClip
import dev.hermeskotlin.wearlink.LateWatchReady
import kotlinx.coroutines.async
import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplySpeech
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import dev.hermeskotlin.wearlink.ReplyUpdate
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WatchWakeSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowMediaPlayer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [RoutedLatePlayer::class])
class WatchLateSpeechTest {
    private val context = RuntimeEnvironment.getApplication()
    private val audio = shadowOf(context.getSystemService(AudioManager::class.java))
    private val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val clips = mutableListOf<ShadowMediaPlayer>()
    private var selection = 0
    private val player = SpeechOut(context) { _, _ -> selection++; true }
    private var current = true

    @Before fun setup() {
        audio.setOutputDevices(listOf(speaker))
        RoutedLatePlayer.platformOutput = speaker
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(600_000, -1) }
        ShadowMediaPlayer.setCreateListener { _, clip -> clips += clip }
    }

    @After fun stop() {
        player.release()
        scope.cancel()
        ShadowMediaPlayer.resetStaticState()
    }

    private fun ready(clip: ShadowMediaPlayer = clips.last()) {
        assertEquals(ShadowMediaPlayer.State.PREPARING, clip.state)
        clip.invokePreparedListener()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun offer(index: Int = 0, count: Int = 1, report: Int = 7, owner: CoroutineScope = scope,
                      permit: suspend () -> Boolean = { true }) {
        val route = assertNotNull(player.lateRoute())
        player.lateClip("late:ask:$report", index, count, "audio/wav", ByteArray(64), route, owner, { current }, permit)
    }

    /** The platform says where the muted player goes; until then it stays in its route check. */
    private fun routeReported() {
        RoutedLatePlayer.platformOutput = speaker
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
    }

    @Test fun onlyTheCurrentPairedOriginAndAdoptedChatCanQueueAudio() {
        val owner = WatchScope("https://gateway.example", "personal")
        val origin = LateWatchOrigin("phone", "ask", owner, WatchAudioRoute(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        val chat = WatchChatChoice("chat", null, scope = owner)
        val reply = ReplyUpdate("ask", ReplyPhase.Done, chatId = "chat", scope = owner)
        val turn = WatchTurn("ask", null, reply)
        val clip = LateWatchClip("ask", owner, "chat", 7, 0, 1, "audio/wav")
        val wire = assertNotNull(LateWatchClip.read(clip.write(byteArrayOf(5))))
        assertTrue(origin.matches("phone", "phone", wire.first, chat, turn))
        assertFalse(origin.matches("other", "phone", clip, chat, turn))
        assertFalse(origin.matches("phone", "other", clip, chat, turn))
        assertFalse(origin.matches("phone", "phone", clip.copy(askId = "prior"), chat, turn))
        assertFalse(origin.matches("phone", "phone", clip, chat.copy(id = "other"), turn))
        assertFalse(origin.matches("phone", "phone", clip, chat.copy(scope = owner.copy(profile = "other")), turn))
        assertFalse(origin.matches("phone", "phone", clip, chat, turn.copy(update = reply.copy(phase = ReplyPhase.Failed))))
    }

    private fun replyReceiver(): WatchLink {
        val store = WatchStore(context)
        val owner = WatchScope("https://gateway.example", "personal")
        store.setChat("chat", null, scope = owner)
        val link = WatchLink(context, store, player, scope, WatchRings(context))
        // Seed a current ask; the real serialized Reply receiver changes its phase and reserves playback.
        val turn = ReflectionHelpers.getField<MutableStateFlow<WatchTurn?>>(link, "_turn")
        turn.value = WatchTurn("ask", null, ReplyUpdate("ask", ReplyPhase.Working, chatId = "chat", scope = owner))
        return link
    }

    private fun WatchLink.immediate(state: ReplySpeech, seq: Int, text: String = "") {
        onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("ask", ReplyPhase.Done, chatId = "chat",
            scope = WatchScope("https://gateway.example", "personal"), seq = seq, speech = state, text = text)))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun readyRequestOvertakesDoneButOnlyAdoptedDoneReleasesTheLateChannel() {
        val link = replyReceiver()
        val owner = WatchScope("https://gateway.example", "personal")
        ReflectionHelpers.setField(link, "phoneNode", "phone")
        ReflectionHelpers.setField(link, "profileChecked", true)
        ReflectionHelpers.setField(link, "lateEpoch", "process:0:link")
        ReflectionHelpers.setField(link, "lateOrigin", LateWatchOrigin("phone", "ask", owner, assertNotNull(player.lateRoute())))
        val ready = LateWatchReady("ask", owner, "adopted", 2)
        val bytes = LateWatchClip("ask", owner, "adopted", 7, 0, 1, "audio/wav").write(ByteArray(64))
        val accepted = scope.async { link.onLateSpeechReady(WearJson.encode(ready), "phone") }
        val wrongPhone = scope.async { link.onLateSpeechReady(WearJson.encode(ready), "other") }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(wrongPhone.isCompleted && !wrongPhone.getCompleted())
        assertFalse(accepted.isCompleted)
        link.onLateSpeech(bytes, "phone") // No audio is retained before the accepted Done.
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("old", ReplyPhase.Done, chatId = "adopted",
            scope = owner, seq = 2)), "phone")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(accepted.isCompleted)
        assertTrue(clips.isEmpty())
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("ask", ReplyPhase.Done, chatId = "adopted",
            scope = owner, seq = 2)), "phone")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(accepted.isCompleted && accepted.getCompleted())
        assertTrue(clips.isEmpty(), "the earlier unadmitted channel was not retained")
        link.onLateSpeech(bytes, "phone")
        link.onLateSpeech(bytes, "phone")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ShadowMediaPlayer.State.PREPARING, clips.single().state)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aHiddenWakeRecordingHoldsOffLateReadinessAndTheAudibleStart() {
        val link = replyReceiver()
        val owner = WatchScope("https://gateway.example", "personal")
        ReflectionHelpers.setField(link, "phoneNode", "phone")
        ReflectionHelpers.setField(link, "profileChecked", true)
        ReflectionHelpers.setField(link, "lateEpoch", "process:0:link")
        ReflectionHelpers.setField(link, "lateOrigin", LateWatchOrigin("phone", "ask", owner, assertNotNull(player.lateRoute())))
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("ask", ReplyPhase.Done, chatId = "adopted",
            scope = owner, seq = 2)), "phone")
        shadowOf(Looper.getMainLooper()).idle()
        val readyRequest = WearJson.encode(LateWatchReady("ask", owner, "adopted", 2))
        val bytes = LateWatchClip("ask", owner, "adopted", 7, 0, 1, "audio/wav").write(ByteArray(64))

        // The hidden recorder on the adopted chat, told to the link as WatchWake tells the app's own.
        val store = ReflectionHelpers.getField<WatchStore>(link, "store")
        store.phoneScope = owner
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        var recording = CompletableDeferred<ByteArray?>()
        val hidden = WatchBackgroundCommandOwner(
            store = store,
            synchronizeProfile = { true },
            profileReset = { 0L },
            liveVoice = { false },
            callActive = { false },
            startLiveCall = { false },
            recordAudio = { recording.await() },
            submitAsk = { _, _, _ -> },
            canRecord = { true },
            deviceLocked = { false },
            standbyArmed = { true },
        )
        link.hiddenCapture = { hidden.pending.value }
        fun wakePhraseHeard() {
            recording = CompletableDeferred()
            scope.launch { hidden.dispatch(scope, 2_000) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(hidden.capturing.value, "fixture: the hidden recorder is open")
        }
        fun nothingSaid() {
            recording.complete(null)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(hidden.pending.value, "fixture: the unsent request is dropped")
        }

        // While it records, a later result is neither said to be ready nor queued.
        wakePhraseHeard()
        link.onLateSpeech(bytes, "phone")
        val asked = scope.async { link.onLateSpeechReady(readyRequest, "phone") }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(asked.isCompleted && !asked.getCompleted(), "a later result was said to be ready over the hidden recording")
        assertTrue(clips.isEmpty(), "a later result was queued over the hidden recording")

        // The request dropped unsent, later results are read again.
        nothingSaid()
        link.onLateSpeech(bytes, "phone")
        shadowOf(Looper.getMainLooper()).idle()
        val queued = clips.single()

        // One queued but not sounding yet when the recorder opens doesn't start over it.
        wakePhraseHeard()
        ready(queued)
        assertNotEquals(ShadowMediaPlayer.State.STARTED, queued.state, "a queued clip started over the hidden recording")
        assertFalse((queued as RoutedLatePlayer).audible)
        nothingSaid()
    }

    @Test fun aRetiredRecognitionCannotAdvanceTheNextInputOrdinal() {
        val link = WatchLink(context, WatchStore(context), player, scope, WatchRings(context))
        val retired = link.beginTalkCapture()
        link.endTalkCapture(retired)
        val active = link.beginTalkCapture()
        val before = ReflectionHelpers.getField<Long>(link, "inputOrder")
        assertNull(link.snapshotRecognizedInput(retired))
        assertEquals(before, ReflectionHelpers.getField<Long>(link, "inputOrder"))
        assertTrue(assertNotNull(link.snapshotRecognizedInput(active)).order > before)
    }

    @Test fun thePhonesOwnEndOfAnAskFreesTheHiddenWakeGuardThatTheWatchsTimeoutKeeps() {
        val link = replyReceiver()
        val owner = WatchScope("https://gateway.example", "personal")
        // As the watch's own timeout leaves a sent ask: failed here, with no word from the phone.
        ReflectionHelpers.getField<MutableStateFlow<WatchTurn?>>(link, "_turn").value =
            WatchTurn("ask", null, ReplyUpdate("ask", ReplyPhase.Failed, chatId = "chat", scope = owner))
        ReflectionHelpers.setField(link, "unsettledAsk", "ask")
        assertTrue(link.wakeTurnBusy(), "a timeout doesn't prove the request never ran on the phone")
        // The phone says the ask never began: its own end, which is what lets hidden wake go on.
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("ask", ReplyPhase.Failed, seq = 1,
            error = "Your phone didn't start this request. Ask again.")))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(link.wakeTurnBusy())
    }

    @Test fun aRefusalWithNoChatOrScopeSettlesOnlyItsOwnAskAndLeavesTheSelectedChat() {
        val link = replyReceiver()
        val owner = WatchScope("https://gateway.example", "personal")
        ReflectionHelpers.setField(link, "unsettledAsk", "ask")
        // Another chat was picked (a ring answered) while the ask stayed on screen.
        val store = ReflectionHelpers.getField<WatchStore>(link, "store")
        store.setChat("ring-chat", "Ring", scope = owner)
        // A refusal of some other ask settles nothing here.
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("other", ReplyPhase.Failed, seq = 1, error = "refused")))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(link.wakeTurnBusy())
        assertEquals(ReplyPhase.Working, link.turn.value?.update?.phase)
        // Its own, as the phone sends it: the ask ends, and the selection stays where it was put.
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("ask", ReplyPhase.Failed, seq = 1, error = "refused")))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(link.wakeTurnBusy())
        assertEquals(ReplyPhase.Failed, link.turn.value?.update?.phase)
        assertEquals("ring-chat", store.chat.value.id)
    }

    @Test fun theHiddenWakeGuardLetsGoOnceTheRepliesVoiceHasEnded() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        assertTrue(link.wakeTurnBusy(), "the reply's voice is still to come")
        link.onSpeech(WearPaths.speechPath("ask", 0, 2, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        val first = clips.single()
        ready(first)
        assertEquals(ShadowMediaPlayer.State.STARTED, first.state)
        assertTrue(link.wakeTurnBusy(), "the reply is being read")
        first.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(link.wakeTurnBusy(), "its second clip is still to come")
        link.onSpeech(WearPaths.speechPath("ask", 1, 2, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, clips.size)
        val second = clips.last()
        ready(second)
        assertTrue(link.wakeTurnBusy())
        second.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(player.speaking.value)
        assertEquals(ReplySpeech.Coming, link.turn.value?.update?.speech, "fixture: nothing tells the turn its voice has ended")
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut after the reply had been read to its end")
    }

    @Test fun theHiddenWakeGuardLetsGoWhenTheRepliesVoiceNeverComes() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        assertTrue(link.wakeTurnBusy())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut for a voice that never came")
    }

    @Test fun theHiddenWakeGuardLetsGoWhenTheRestOfTheRepliesVoiceIsLost() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        link.onSpeech(WearPaths.speechPath("ask", 0, 2, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        val first = clips.single()
        ready(first)
        first.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(link.wakeTurnBusy(), "its second clip may still come")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(player.speaking.value)
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut for a clip that never came")
    }

    @Test fun theHiddenWakeGuardLetsGoWhenTheRepliesVoiceIsStopped() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        link.onSpeech(WearPaths.speechPath("ask", 0, 2, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        ready(clips.single())
        assertTrue(link.wakeTurnBusy())
        player.stop() // What silencing the reply does to its voice; the turn on screen stays as it was.
        assertEquals(ReplySpeech.Coming, link.turn.value?.update?.speech)
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut after the reply's voice was stopped")
    }

    @Test fun aLaterResultBeingGotReadyOrReadHoldsTheHiddenWakeGuardShut() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Off, seq = 1) // The reply itself has no voice: only the later result is in the way.
        assertFalse(link.wakeTurnBusy())
        val answer = CompletableDeferred<Boolean>()
        offer { answer.await() }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        assertFalse(player.speaking.value, "fixture: nothing is heard yet")
        assertTrue(link.wakeTurnBusy(), "hidden wake could open while a later result was being got ready")
        answer.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(clip.audible)
        assertTrue(link.wakeTurnBusy(), "hidden wake could open while a later result was read")
        clip.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut after the later result had been read")
        // One the phone refuses is let go, and the guard with it.
        offer(report = 8) { false }
        ready(clips.last())
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut after a later result was refused")
    }

    /**
     * The hidden recorder, told to [link] as the app's wake tells its own: it doesn't open over a voice that sounds or
     * is awaited, and the link knows of the request it holds until that is sent or dropped.
     */
    private fun hiddenRecorder(link: WatchLink, recording: CompletableDeferred<ByteArray?>,
                               synchronize: suspend () -> Boolean = { true }): WatchBackgroundCommandOwner {
        val store = ReflectionHelpers.getField<WatchStore>(link, "store")
        store.phoneScope = WatchScope("https://gateway.example", "personal")
        store.setWake(WatchWakeSettings(enabled = true, phrases = "nova"))
        store.setBackgroundWake(true)
        val hidden = WatchBackgroundCommandOwner(
            store = store,
            synchronizeProfile = synchronize,
            profileReset = { 0L },
            liveVoice = { false },
            callActive = { false },
            startLiveCall = { false },
            recordAudio = { recording.await() },
            submitAsk = { _, _, _ -> },
            canRecord = { true },
            deviceLocked = { false },
            standbyArmed = { true },
            busy = { player.speaking.value || link.wakeTurnBusy() },
        )
        link.hiddenCapture = { hidden.pending.value }
        return hidden
    }

    @Test fun aRepliesVoiceThatOnlyComesWhileTheHiddenRecorderHoldsARequestIsNotReadOverIt() {
        val link = replyReceiver()
        val recording = CompletableDeferred<ByteArray?>()
        val hidden = hiddenRecorder(link, recording)
        link.immediate(ReplySpeech.Coming, seq = 1)
        // No clip for longer than the player waits: the voice is given up on, and hidden wake may open.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(link.wakeTurnBusy(), "fixture: hidden wake may open")
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(hidden.capturing.value, "fixture: the hidden recorder is open")

        // The reply's first clip arrives only now.
        link.onSpeech(WearPaths.speechPath("ask", 0, 2, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(clips.isEmpty(), "a reply's delayed clip was taken for reading while the hidden recorder held the microphone")
        assertFalse(player.speaking.value)
        assertTrue(hidden.capturing.value, "a clip that isn't read disturbed the hidden recording")
        assertFalse(link.wakeTurnBusy())

        // The recorder lets go with nothing said. What is left of that voice doesn't start now, nor hold the guard shut.
        recording.complete(null)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value, "fixture: the unsent request is dropped")
        link.onSpeech(WearPaths.speechPath("ask", 1, 2, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(clips.isEmpty(), "the rest of a voice whose start was dropped was taken for reading")
        assertFalse(player.speaking.value)
        assertFalse(link.wakeTurnBusy(), "half a voice that can't be read kept hidden wake shut")
    }

    @Test fun theWatchsOwnVoiceForAReplyDoesNotStartWhileTheHiddenRecorderHoldsARequest() {
        val link = replyReceiver()
        val recording = CompletableDeferred<ByteArray?>()
        val hidden = hiddenRecorder(link, recording)
        link.immediate(ReplySpeech.Coming, seq = 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(hidden.capturing.value, "fixture: the hidden recorder is open")
        val engine = ShadowTextToSpeech.getLastTextToSpeechInstance()
        // The gateway's voice failed after all, and the phone says so only now.
        link.immediate(ReplySpeech.Unavailable, seq = 2, text = "Set.")
        assertSame(engine, ShadowTextToSpeech.getLastTextToSpeechInstance(), "the watch's own voice was started over the hidden recording")
        assertFalse(player.speaking.value)
        assertTrue(hidden.capturing.value)
        recording.complete(null)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value)
    }

    @Test fun aRepliesClipInTimeSoundsAtOnceAndTheHiddenRecorderDoesNotOpenOverIt() {
        val link = replyReceiver()
        val hidden = hiddenRecorder(link, CompletableDeferred<ByteArray?>())
        link.immediate(ReplySpeech.Coming, seq = 1)
        link.onSpeech(WearPaths.speechPath("ask", 0, 1, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        val clip = clips.single()
        ready(clip)
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state, "a clip that came in time was held back")
        assertTrue(player.speaking.value)
        // The other way round: nothing is recorded while it is read.
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value, "the hidden recorder opened over a reply being read")
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state)
    }

    @Test fun aRepliesDelayedClipIsStillReadWhenTheHiddenRecorderIsIdleAndKeepsItFromOpening() {
        val link = replyReceiver()
        val hidden = hiddenRecorder(link, CompletableDeferred<ByteArray?>())
        link.immediate(ReplySpeech.Coming, seq = 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(link.wakeTurnBusy(), "fixture: the voice was given up on")
        link.onSpeech(WearPaths.speechPath("ask", 0, 1, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        val clip = clips.single()
        // From the moment it is taken, before it is heard, nothing is recorded over it.
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value, "the hidden recorder opened over a reply's clip being got ready")
        ready(clip)
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        assertTrue(link.wakeTurnBusy())
        clip.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(link.wakeTurnBusy())
    }

    @Test fun theWatchsOwnVoiceStartingUpKeepsTheHiddenRecorderShutUntilItHasBeenSaid() {
        val link = replyReceiver()
        val hidden = hiddenRecorder(link, CompletableDeferred<ByteArray?>())
        link.immediate(ReplySpeech.Coming, seq = 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(link.wakeTurnBusy(), "fixture: the gateway's voice was given up on")
        // The phone says only now that the gateway's voice failed: the watch's own voice starts up.
        link.immediate(ReplySpeech.Unavailable, seq = 2, text = "Set.")
        val engine = shadowOf(assertNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        assertFalse(player.speaking.value, "fixture: nothing is said yet")
        assertTrue(link.wakeTurnBusy(), "hidden wake could open while the watch's own voice was starting up")
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value, "the hidden recorder opened while the watch's own voice was starting up")

        // Started up, it says the reply. The guard holds while it does, and lets go once it has ended.
        val guardWhileSaid = mutableListOf<Boolean>()
        scope.launch { player.speaking.collect { if (it) { guardWhileSaid.add(link.wakeTurnBusy()) } } }
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Set.", engine.lastSpokenText)
        assertEquals(listOf(true), guardWhileSaid, "the guard let go while the watch's own voice was saying the reply")
        assertFalse(player.speaking.value)
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut after the watch's own voice had ended")
        assertFalse(hidden.pending.value)
    }

    @Test fun anOwnVoiceThatStartsUpWhileHiddenWakeStillChecksThePhoneKeepsTheRecorderFromOpening() {
        val link = replyReceiver()
        val phoneChecked = CompletableDeferred<Boolean>()
        val hidden = hiddenRecorder(link, CompletableDeferred<ByteArray?>()) { phoneChecked.await() }
        link.immediate(ReplySpeech.Coming, seq = 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        // Hidden wake has heard its phrase and is checking the phone's profile before it records.
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value, "fixture: still checking, nothing is recorded yet")
        // Meanwhile the phone says the gateway's voice failed, and the watch's own voice starts up.
        link.immediate(ReplySpeech.Unavailable, seq = 2, text = "Set.")
        val engine = shadowOf(assertNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        phoneChecked.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value, "the hidden recorder opened while the watch's own voice was starting up")
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Set.", engine.lastSpokenText)
        assertFalse(hidden.pending.value)
    }

    @Test fun theWatchsOwnVoiceThatNeverStartsUpIsGivenUpOnAndNotSaidOverALaterHiddenRecording() {
        val link = replyReceiver()
        val recording = CompletableDeferred<ByteArray?>()
        val hidden = hiddenRecorder(link, recording)
        link.immediate(ReplySpeech.Coming, seq = 1)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        link.immediate(ReplySpeech.Unavailable, seq = 2, text = "Set.")
        val engine = shadowOf(assertNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        assertTrue(link.wakeTurnBusy(), "hidden wake could open while the watch's own voice was starting up")
        // The engine doesn't answer for as long as a clip is waited for.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(link.wakeTurnBusy(), "hidden wake stayed shut for a voice that never started up")
        scope.launch { hidden.dispatch(scope, 2_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(hidden.capturing.value, "hidden wake could not record after the voice was given up on")
        // It answers after all, with the recorder open: what was given up on is not said any more.
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(engine.lastSpokenText, "a voice that was given up on was said over the hidden recording")
        assertFalse(player.speaking.value)
        assertTrue(hidden.capturing.value)
        recording.complete(null)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(hidden.pending.value)
    }

    @Test fun anEngineThatFailedToStartEarlierHoldsNeitherHiddenWakeNorLaterResultsForGood() {
        val link = replyReceiver()
        val owner = WatchScope("https://gateway.example", "personal")
        link.immediate(ReplySpeech.Unavailable, seq = 1, text = "Set.")
        val engine = shadowOf(assertNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        engine.onInitListener.onInit(TextToSpeech.ERROR)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(link.wakeTurnBusy(), "fixture: nothing is owed once the engine has failed")
        // The next request's reply is for the watch's own voice too. The engine is there and will never be ready.
        ReflectionHelpers.getField<MutableStateFlow<WatchTurn?>>(link, "_turn").value =
            WatchTurn("next", null, ReplyUpdate("next", ReplyPhase.Working, chatId = "chat", scope = owner))
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("next", ReplyPhase.Done, chatId = "chat", scope = owner,
            seq = 1, speech = ReplySpeech.Unavailable, text = "Done.")))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(link.wakeTurnBusy(), "hidden wake could open while a reply still waited for the watch's own voice")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertFalse(link.wakeTurnBusy(), "a voice that can't start up kept hidden wake shut for good")
        offer()
        assertEquals(1, clips.size, "a later result waited for good behind a voice that can't start up")
    }

    @Test fun aReadingAskedForFromHistoryKeepsHiddenWakeShutWhileItsVoiceStartsUpAndIsSaid() {
        val link = WatchLink(context, WatchStore(context), player, scope, WatchRings(context))
        assertFalse(link.wakeTurnBusy())
        player.say("history:1", "An earlier reply.") // As the history screen's read aloud asks.
        val engine = shadowOf(assertNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        assertTrue(link.wakeTurnBusy(), "hidden wake could open while a reading asked for by hand was starting up")
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("An earlier reply.", engine.lastSpokenText)
        assertFalse(link.wakeTurnBusy())
    }

    @Test fun doneComingReservesThePlayerUntilTheSlowImmediateClipFinishes() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        assertEquals(ReplySpeech.Coming, link.turn.value?.update?.speech)
        offer()
        assertTrue(clips.isEmpty(), "a late clip prepared before the reserved immediate clip")
        link.onSpeech(WearPaths.speechPath("ask", 0, 1, "audio/wav"), ByteArray(64))
        shadowOf(Looper.getMainLooper()).idle()
        val immediate = clips.single()
        ready(immediate)
        assertEquals(ShadowMediaPlayer.State.STARTED, immediate.state)
        immediate.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, clips.size)
        ready()
        assertEquals(ShadowMediaPlayer.State.STARTED, clips.last().state)
    }

    @Test fun comingThenUnavailableKeepsTheLateClipUntilTheStockFallbackFinishes() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        assertEquals(ReplySpeech.Coming, link.turn.value?.update?.speech)
        offer()
        assertTrue(clips.isEmpty(), "a late clip prepared while the fallback result was still pending")
        link.immediate(ReplySpeech.Unavailable, seq = 2, text = "Set.")
        val tts = shadowOf(assertNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        assertTrue(clips.isEmpty(), "fallback has not initialized yet")
        tts.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Set.", tts.lastSpokenText)
        assertEquals(1, clips.size)
        ready()
        assertEquals(ShadowMediaPlayer.State.STARTED, clips.single().state)
    }

    @Test fun lostFirstClipReservationExpiresWithoutDroppingTheEligibleLateClip() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Coming, seq = 1)
        offer()
        assertTrue(clips.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        ready()
        assertTrue((clips.single() as RoutedLatePlayer).audible)
    }

    @Test fun olderAndroidCannotAuthorizeLateAudioWithMoreThanOnePossibleOutput() {
        val headphones = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES).build()
        audio.setOutputDevices(listOf(speaker, headphones))
        assertTrue(player.canPlay(), "ordinary output stays supported")
        assertEquals(null, player.lateRoute(), "a primary output is not a complete routing report on this Android version")
    }

    @Test fun preferredRouteAcceptanceAloneDoesNotMakeWrongOutputAudible() {
        RoutedLatePlayer.platformOutput = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES).build()
        offer()
        ready()
        assertEquals(1, selection, "platform accepted the requested speaker")
        assertFalse((clips.single() as RoutedLatePlayer).audible, "wrong routed device received a nonzero-gain start")
    }

    @Test fun aClipDoesNotStartWithoutAFreshPhonePermit() {
        val permit = CompletableDeferred<Boolean>()
        offer { permit.await() }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        // Muted on its route by now, which is found before the phone is asked: nothing of it is heard.
        assertFalse(clip.audible)
        permit.complete(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        assertFalse(clip.audible)
    }

    @Test fun localTextBeforeThePhonesAnswerRefusesEvenAnOldPositivePermit() {
        val permit = CompletableDeferred<Boolean>()
        offer { permit.await() }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        current = false
        player.textInput()
        permit.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        assertFalse(clip.audible)
    }

    @Test fun losingTheExpectedRouteBeforeStartDoesNotChooseAnotherOutput() {
        offer()
        val clip = clips.single()
        audio.setOutputDevices(emptyList())
        ready(clip)
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        assertEquals(0, selection)
    }

    @Test fun textLetsTheSoundingLateClipFinishButDropsItsNextClip() {
        offer(count = 2)
        val first = clips.single()
        ready(first)
        assertEquals(ShadowMediaPlayer.State.STARTED, first.state)
        assertTrue((first as RoutedLatePlayer).audible, "the verified route must be unmuted before asserting text preserves it")
        assertEquals(1, selection)
        offer(index = 1, count = 2)
        current = false
        player.textInput()
        assertEquals(ShadowMediaPlayer.State.STARTED, first.state)
        first.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, clips.size)
        assertFalse(player.speaking.value)
    }

    @Test fun immediateClipStillStartsWithoutLateAuthorization() {
        player.clip("ask", 0, 1, "audio/wav", ByteArray(64))
        val first = clips.single()
        ready(first)
        assertEquals(ShadowMediaPlayer.State.STARTED, first.state)
        assertEquals(0, selection)
    }

    @Test fun aClipWhoseTicketNewerPhoneInputRetiredDuringTheMutedRouteCheckNeverSounds() {
        // The phone's start handler as this clip's request reaches it: yes while the request is still the latest input,
        // no once newer input on the phone has retired it.
        var latest = true
        RoutedLatePlayer.platformOutput = null
        offer { latest }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state, "fixture: the muted player is finding its route")
        assertFalse(clip.audible)
        latest = false // Text is sent on the phone meanwhile.
        routeReported()
        assertFalse(clip.audible, "a clip sounded although newer phone input had retired its ticket during the route check")
        assertFalse(player.speaking.value)
    }

    @Test fun thePhoneIsAskedOnlyOnceTheMutedPlayerIsOnItsRouteAndThenTheClipSounds() {
        var asked = 0
        RoutedLatePlayer.platformOutput = null
        offer { asked++; true }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        assertEquals(0, asked, "the phone was asked before the route was known: its answer can be out of date by the time the clip sounds")
        routeReported()
        assertEquals(1, asked)
        assertTrue(clip.audible)
        assertTrue(player.speaking.value)
    }

    @Test fun aClipShorterThanThePhonesAnswerIsStillReadFromItsStartOnce() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(1_000, -1) }
        val answer = CompletableDeferred<Boolean>()
        offer { answer.await() }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertFalse(clip.audible)
        answer.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(clip.audible, "the clip ran out unheard while the phone was asked")
        assertTrue(player.speaking.value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_100))
        assertFalse(player.speaking.value, "the clip was not read to its end")
        assertEquals(1, clips.size)
    }

    @Test fun aYesThatComesAfterItsClipWasStoppedSoundsNeitherItNorTheClipThatFollowed() {
        val stale = CompletableDeferred<Boolean>()
        offer { stale.await() }
        val stopped = clips.single() as RoutedLatePlayer
        ready(stopped)
        player.stop() // As silencing the watch or picking another chat does.
        val own = CompletableDeferred<Boolean>()
        offer(report = 8) { own.await() }
        assertEquals(2, clips.size)
        val next = clips.last() as RoutedLatePlayer
        ready(next)
        stale.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(stopped.audible, "an answer that came after its clip was stopped let it sound")
        assertFalse(next.audible, "another clip's answer let this one sound")
        own.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(next.audible)
        assertFalse(stopped.audible)
    }

    @Test fun aPhoneThatDoesNotAnswerInTimeIsARefusalAndItsLateYesSoundsNothing() {
        val answer = CompletableDeferred<Boolean>()
        // As the link asks: the phone has five seconds.
        offer { withTimeoutOrNull(5_000) { answer.await() } == true }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "the player was not let go when the phone didn't answer")
        answer.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(clip.audible)
        assertFalse(player.speaking.value)
    }

    @Test fun theSameClipDeliveredAgainIsNeitherQueuedTwiceNorReadTwice() {
        // The phone grants each clip's start once.
        var granted = false
        var asked = 0
        val once: suspend () -> Boolean = {
            asked++
            val first = !granted
            granted = true
            first
        }
        offer(permit = once)
        offer(permit = once) // Again while the first copy is being got ready.
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        assertTrue(clip.audible)
        offer(permit = once) // And again while it sounds.
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, clips.size)
        assertEquals(1, asked)
        clip.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        offer(permit = once) // Once more after it has ended: only the phone can tell it was read.
        assertEquals(2, clips.size)
        val again = clips.last() as RoutedLatePlayer
        ready(again)
        assertEquals(2, asked)
        assertFalse(again.audible, "the same clip was read twice")
        assertFalse(player.speaking.value)
    }

    @Test fun theClipsOfOneReadingAreAskedForInOrderEachWhenItsOwnTurnComes() {
        val asked = mutableListOf<Int>()
        offer(index = 0, count = 2) { asked += 0; true }
        offer(index = 1, count = 2) { asked += 1; true }
        val first = clips.single() as RoutedLatePlayer
        ready(first)
        assertEquals(listOf(0), asked)
        assertTrue(first.audible)
        first.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, clips.size)
        val second = clips.last() as RoutedLatePlayer
        ready(second)
        assertEquals(listOf(0, 1), asked)
        assertTrue(second.audible)
        second.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(player.speaking.value)
        assertEquals(2, clips.size)
    }

    @Test fun newerPhoneInputAfterTheAnswerLeavesTheSoundingClipAndRefusesTheNext() {
        var latest = true
        offer(index = 0, count = 2) { latest }
        offer(index = 1, count = 2) { latest }
        val first = clips.single() as RoutedLatePlayer
        ready(first)
        assertTrue(first.audible)
        latest = false // Text on the phone once it has answered for the first clip, which sounds by now.
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ShadowMediaPlayer.State.STARTED, first.state, "newer input cut a clip that was already sounding")
        assertTrue(player.speaking.value)
        first.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, clips.size)
        val second = clips.last() as RoutedLatePlayer
        ready(second)
        assertFalse(second.audible, "the next clip sounded after newer phone input")
        assertFalse(player.speaking.value)
    }

    @Test fun afterThePhonesYesOnlyTheMutedRewindIsWaitedForAndInputTakenThenNoLongerStopsThatClip() {
        var latest = true
        var asked = 0
        offer { asked++; latest }
        val clip = clips.single() as RoutedLatePlayer
        clip.setSeekDelay(-1) // The rewind ends when the test says so.
        ready(clip)
        assertEquals(1, asked)
        assertFalse(clip.audible, "the clip sounded before it was back at its start")
        // The stated limit of one request: the phone has answered, and what it takes from here on stops the next clip.
        latest = false
        clip.invokeSeekCompleteListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(clip.audible)
        assertEquals(1, asked)
    }

    @Test fun aRewindThatDoesNotEndInTimeLetsThePermittedClipGoUnheard() {
        offer()
        val clip = clips.single() as RoutedLatePlayer
        clip.setSeekDelay(-1)
        ready(clip)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "the player was kept although its rewind never ended")
        assertFalse(clip.audible)
        assertFalse(player.speaking.value)
    }

    @Test fun aStartWhoseRequestIsCancelledLetsTheMutedPlayerGoAndTheNextClipIsStillRead() {
        val answer = CompletableDeferred<Boolean>()
        offer { answer.await() }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state, "fixture: muted on its route, waiting for the phone")
        answer.cancel() // The request itself is cancelled; nobody stopped the voice.
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "the muted player was left running after its request was cancelled")
        assertFalse(clip.audible)
        assertFalse(player.voiceDue, "a start that was cancelled still counts as a later result being got ready")
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("reply-") }, "its file was left behind")
        offer(report = 8)
        assertEquals(2, clips.size)
        val next = clips.last() as RoutedLatePlayer
        ready(next)
        assertTrue(next.audible, "the next clip could no longer be read")
        assertFalse(clip.audible)
    }

    @Test fun aStartWhoseOwnerIsCancelledLetsTheMutedPlayerGoAlsoWhenItNeverBegan() {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val answer = CompletableDeferred<Boolean>()
        offer(owner = owner) { answer.await() }
        val clip = clips.single() as RoutedLatePlayer
        ready(clip)
        assertEquals(ShadowMediaPlayer.State.STARTED, clip.state, "fixture: muted on its route, waiting for the phone")
        owner.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state, "the muted player was left running after its owner was cancelled")
        assertFalse(player.voiceDue, "a start that was cancelled still counts as a later result being got ready")
        answer.complete(true) // Too late for a start that is over.
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(clip.audible)

        // A clip whose owner is gone before its player is ready never begins its start, and is let go as well.
        offer(report = 8, owner = owner)
        assertEquals(2, clips.size)
        val unbegun = clips.last() as RoutedLatePlayer
        ready(unbegun)
        assertFalse(player.voiceDue, "a start that never began left its player behind")
        assertFalse(unbegun.audible)

        offer(report = 9)
        assertEquals(3, clips.size)
        val next = clips.last() as RoutedLatePlayer
        ready(next)
        assertTrue(next.audible, "the next clip could no longer be read")
    }

    @Test fun aClipThatCannotBeKeptLeavesNothingQueuedAlsoWhenItRepeatsTheReadingThatJustEnded() {
        val link = replyReceiver()
        link.immediate(ReplySpeech.Off, seq = 1) // The reply has no voice of its own: only later results are in play.
        offer()
        val read = clips.single() as RoutedLatePlayer
        ready(read)
        assertTrue(read.audible)
        read.invokeCompletionListener()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(link.wakeTurnBusy(), "fixture: read to its end, nothing is owed")

        // For a moment the watch can keep no clip: where its cache directory was, there is a file.
        val cache = context.cacheDir
        assertTrue(cache.deleteRecursively() && cache.createNewFile(), "fixture: the cache directory could not be replaced")
        offer(report = 9) // A clip of another later result.
        assertFalse(player.voiceDue, "a clip of another result that could not be kept left something queued")
        offer() // The clip that was just read, come again.
        assertTrue(cache.delete() && cache.mkdirs(), "fixture: the cache directory could not be put back")
        assertEquals(1, clips.size, "fixture: neither clip could be kept, so neither got a player")
        assertFalse(player.voiceDue, "a repeated clip that could not be kept left its reading queued with nothing in it")
        assertFalse(link.wakeTurnBusy(), "hidden wake stays shut for a later result that isn't there")

        // A further later result is read at once.
        offer(report = 8)
        assertEquals(2, clips.size, "a later result waited behind a reading with nothing in it")
        val next = clips.last() as RoutedLatePlayer
        ready(next)
        assertTrue(next.audible)
    }

    @Test fun aLateClipFromAnotherPhoneAskChatOrOwnerIsNotQueuedNorOneWhoseOriginWasReplacedStarted() {
        val link = replyReceiver()
        val owner = WatchScope("https://gateway.example", "personal")
        val route = assertNotNull(player.lateRoute())
        ReflectionHelpers.setField(link, "phoneNode", "phone")
        ReflectionHelpers.setField(link, "profileChecked", true)
        ReflectionHelpers.setField(link, "lateEpoch", "process:0:link")
        ReflectionHelpers.setField(link, "lateOrigin", LateWatchOrigin("phone", "ask", owner, route))
        link.onMessage(WearPaths.REPLY, WearJson.encode(ReplyUpdate("ask", ReplyPhase.Done, chatId = "adopted",
            scope = owner, seq = 2)), "phone")
        shadowOf(Looper.getMainLooper()).idle()
        val clip = LateWatchClip("ask", owner, "adopted", 7, 0, 1, "audio/wav")
        link.onLateSpeech(clip.write(ByteArray(64)), "other-phone")
        link.onLateSpeech(clip.copy(askId = "earlier").write(ByteArray(64)), "phone")
        link.onLateSpeech(clip.copy(chatId = "elsewhere").write(ByteArray(64)), "phone")
        link.onLateSpeech(clip.copy(scope = owner.copy(profile = "other")).write(ByteArray(64)), "phone")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(clips.isEmpty(), "a clip that isn't this request's own was queued")
        link.onLateSpeech(clip.write(ByteArray(64)), "phone")
        shadowOf(Looper.getMainLooper()).idle()
        val queued = clips.single() as RoutedLatePlayer
        // The same request again, as a newer Talk request makes it: what was queued for the earlier one doesn't start.
        ReflectionHelpers.setField(link, "lateOrigin", LateWatchOrigin("phone", "ask", owner, route))
        ready(queued)
        assertNotEquals(ShadowMediaPlayer.State.STARTED, queued.state, "a clip queued for a replaced origin was started")
        assertFalse(queued.audible)
    }
}

@Implements(MediaPlayer::class)
class RoutedLatePlayer : ShadowMediaPlayer() {
    private var gain = 1f // Android's unmodified player starts at normal volume.
    var audible = false
        private set

    @Implementation
    override fun start() {
        super.start()
        if (gain > 0) audible = true
    }

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        super.setVolume(left, right)
        gain = maxOf(left, right)
        if (state == State.STARTED && gain > 0) audible = true
    }

    @Implementation
    fun getRoutedDevice(): AudioDeviceInfo? = if (state == State.STARTED) platformOutput else null

    companion object { var platformOutput: AudioDeviceInfo? = null }
}
