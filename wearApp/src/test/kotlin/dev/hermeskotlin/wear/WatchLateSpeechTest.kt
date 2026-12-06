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

    private fun offer(index: Int = 0, count: Int = 1, permit: suspend () -> Boolean = { true }) {
        val route = assertNotNull(player.lateRoute())
        player.lateClip("late:ask:7", index, count, "audio/wav", ByteArray(64), route, scope, { current }, permit)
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
        val clip = clips.single()
        ready(clip)
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        permit.complete(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        assertEquals(0, selection)
    }

    @Test fun localTextBeforeThePhonesAnswerRefusesEvenAnOldPositivePermit() {
        val permit = CompletableDeferred<Boolean>()
        offer { permit.await() }
        val clip = clips.single()
        ready(clip)
        current = false
        player.textInput()
        permit.complete(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(ShadowMediaPlayer.State.STARTED, clip.state)
        assertEquals(0, selection)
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
