package dev.hermeskotlin.wear

import android.content.Context
import android.os.SystemClock
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import dev.hermeskotlin.wearlink.CALL_EVENT_TYPES
import dev.hermeskotlin.wearlink.InOrder
import dev.hermeskotlin.wearlink.CallEnd
import dev.hermeskotlin.wearlink.CallEvents
import dev.hermeskotlin.wearlink.CallPhase
import dev.hermeskotlin.wearlink.CallStart
import dev.hermeskotlin.wearlink.CallUpdate
import dev.hermeskotlin.wearlink.ChatList
import dev.hermeskotlin.wearlink.ChatListRequest
import dev.hermeskotlin.wearlink.HistoryRequest
import dev.hermeskotlin.wearlink.LateWatchClip
import dev.hermeskotlin.wearlink.LateWatchReady
import dev.hermeskotlin.wearlink.WatchInput
import dev.hermeskotlin.wearlink.HistoryPage
import dev.hermeskotlin.wearlink.HistoryPager
import dev.hermeskotlin.wearlink.shouldLoadHistory
import dev.hermeskotlin.wearlink.PhoneStatus
import dev.hermeskotlin.wearlink.PhoneStatusRequest
import dev.hermeskotlin.wearlink.RecordedAsk
import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.ReplySpeech
import dev.hermeskotlin.wearlink.ReplyUpdate
import dev.hermeskotlin.wearlink.RingEnd
import dev.hermeskotlin.wearlink.RingOn
import dev.hermeskotlin.wearlink.WatchRing
import dev.hermeskotlin.wearlink.WatchAsk
import dev.hermeskotlin.wearlink.WatchScope
import dev.hermeskotlin.wearlink.WatchChat
import dev.hermeskotlin.wearlink.WatchBot
import dev.hermeskotlin.wearlink.WatchStop
import dev.hermeskotlin.wearlink.WearCapabilities
import dev.hermeskotlin.wearlink.WearJson
import dev.hermeskotlin.wearlink.WearPaths
import dev.hermeskotlin.wearlink.DefaultCallTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import dev.hermeskotlin.wearlink.WAKE_CLAIM_TIMEOUT_MS
import dev.hermeskotlin.wearlink.WakeClaim

/** One ask and where its turn stands: [asked] is what was typed or recognized here (null until the phone transcribes). */
data class WatchTurn(val askId: String, val asked: String?, val update: ReplyUpdate) {
    val running: Boolean get() = update.phase != ReplyPhase.Done && update.phase != ReplyPhase.Failed
    val said: String? get() = asked ?: update.heard
}

enum class CallStage {
    /** Opening the microphone and making the offer. */
    Starting,

    /** The phone is getting the voice model's answer, then the call connects. */
    Connecting,
    Live,
    Ended,
}

/**
 * A live voice call and where it stands: [caption] the latest words (the voice's when [captionIsVoice]), [thinking]
 * while Hermes works on a request ([working]: the tool), [speaking] while the voice talks, [level] your voice.
 */
data class WatchCallState(
    val id: String,
    val stage: CallStage,
    val caption: String? = null,
    val captionIsVoice: Boolean = false,
    val thinking: Boolean = false,
    val working: String? = null,
    val error: String? = null,
    val muted: Boolean = false,
    val speaking: Boolean = false,
    val level: Float = 0f,
    /** When it went live, on [android.os.SystemClock.elapsedRealtime], for the time on the call. */
    val liveSince: Long? = null,
) {
    val active: Boolean get() = stage != CallStage.Ended
}

/** How the phone stands, for what the watch can offer. */
enum class PhoneState {
    Unknown,

    /** No phone is connected to the watch. */
    NotConnected,

    /** A phone is connected, but without Herald (or with one too old to answer). */
    NoHerald,

    /** Herald is there, signed in to no gateway. */
    SignedOut,

    /** Herald is signed in, but not connected to its gateway right now; an ask waits for it a little. */
    Reconnecting,

    /** Herald gave up on its gateway (a setting or the server is wrong); asking won't help until that's fixed. */
    Unreachable,

    Ready,
}

/**
 * The watch's side of the companion: it sends what's asked to Herald on the phone, and turns what comes back into
 * [turn], [chats] and [phone]. It lives as long as the app, so updates that arrive with the screen off (through
 * [WatchListenerService]) are there when it's looked at again.
 *
 * In a debug build on a watch with no phone at all (an emulator not paired), [FakePhone] answers instead.
 */
class WatchLink(
    private val context: Context,
    private val store: WatchStore,
    private val speech: SpeechOut,
    private val scope: CoroutineScope,
    private val rings: WatchRings,
) {
    private val messages = Wearable.getMessageClient(context)
    private val channels = Wearable.getChannelClient(context)
    private val capabilities = Wearable.getCapabilityClient(context)
    private val nodes = Wearable.getNodeClient(context)
    /** One of the watch's own lines, in its language, for what the link tells the screen. */
    private fun say(id: Int): String = context.getString(id)
    private val notConnected get() = say(R.string.wear_phone_not_connected_detail)

    private val fake = if (BuildConfig.DEBUG) FakePhone(scope) { path, data -> onMessage(path, data) } else null

    private val _turn = MutableStateFlow<WatchTurn?>(null)
    val turn: StateFlow<WatchTurn?> = _turn.asStateFlow()

    private val _chats = MutableStateFlow<ChatList?>(null)
    val chats: StateFlow<ChatList?> = _chats.asStateFlow()

    private val historyPager = HistoryPager()
    private val _history = MutableStateFlow<HistoryPage?>(null)
    val history: StateFlow<HistoryPage?> = _history.asStateFlow()
    private val _historyLoading = MutableStateFlow(false)
    val historyLoading: StateFlow<Boolean> = _historyLoading.asStateFlow()
    private var historyJob: Job? = null
    private var historySupported = false
    private var historyOperation: String? = null

    private fun clearHistory() {
        historyOperation = null
        historyJob?.cancel()
        historyPager.reset()
        _history.value = null
        _historyLoading.value = false
    }

    private fun matchHistorySelection() {
        val choice = store.chat.value
        if (historyPager.select(choice.scope, choice.id, choice.botProfile)) clearHistory()
    }

    fun loadHistory(onEntry: Boolean) {
        matchHistorySelection()
        if (_history.value.shouldLoadHistory(onEntry)) readHistory(replacePending = onEntry)
    }

    /** Reloads the saved transcript; no ask, call or speech request is sent. */
    fun readHistory(older: Boolean = false, replacePending: Boolean = false) {
        matchHistorySelection()
        if (_historyLoading.value && !replacePending) return
        historyPager.cancelPending()
        historyJob?.cancel()
        val operation = UUID.randomUUID().toString()
        historyOperation = operation
        historyJob = scope.launch(main) {
            _historyLoading.value = true
            try {
                if (!profileChecked && !synchronizeProfile()) {
                    // Say why even before a first page: the screen would otherwise only offer Refresh.
                    val choice = store.chat.value
                    val here = choice.scope ?: store.phoneScope ?: WatchScope("")
                    _history.value = _history.value?.copy(error = notConnected, failureCode = null)
                        ?: HistoryPage(HistoryRequest("", here, store.phoneScope ?: here, choice.id, choice.botProfile), error = notConnected)
                    return@launch
                }
                val choice = store.chat.value
                val owner = choice.scope ?: return@launch
                val browsing = store.phoneScope ?: return@launch
                val offset = if (older) _history.value?.nextOffset ?: return@launch else 0
                val request = HistoryRequest(UUID.randomUUID().toString(), owner, browsing, choice.id, choice.botProfile, offset)
                historyPager.begin(request)
                _history.value = historyPager.page
                if (!historySupported) {
                    receiveHistory(HistoryPage(request, error = say(R.string.wear_history_update)))
                    return@launch
                }
                val problem = send(WearPaths.HISTORY, WearJson.encode(request)) { historyPager.loading && store.chat.value == choice }
                if (problem != null) receiveHistory(HistoryPage(request, error = problem))
                else {
                    delay(30_000)
                    receiveHistory(HistoryPage(request, error = say(R.string.wear_history_timeout)))
                }
            } finally {
                if (historyOperation == operation) _historyLoading.value = false
            }
        }
    }

    private fun receiveHistory(page: HistoryPage) {
        val choice = store.chat.value
        if (!profileChecked || page.request.scope != choice.scope || page.request.browserScope != store.phoneScope ||
            page.request.botProfile != choice.botProfile || page.request.chatId != choice.id) return
        if (historyPager.accept(page)) {
            _history.value = historyPager.page
            _historyLoading.value = false
        }
    }

    private val _phone = MutableStateFlow(PhoneState.Unknown)
    val phone: StateFlow<PhoneState> = _phone.asStateFlow()

    private val _liveVoice = MutableStateFlow(false)
    @Volatile private var botChats = false
    private var safeBackgroundWake = false
    private var remoteWakeBusy = false

    internal suspend fun synchronizeWakeProfile(): Boolean = synchronizeProfile() && safeBackgroundWake && !remoteWakeBusy

    /** The phone's gateway talks live, so the watch can hold a voice call instead of sending what it heard. */
    val liveVoice: StateFlow<Boolean> = _liveVoice.asStateFlow()

    private val _call = MutableStateFlow<WatchCallState?>(null)
    val call: StateFlow<WatchCallState?> = _call.asStateFlow()

    // The call's state is the main thread's alone: the screen, the phone's messages and the call itself meet there.
    private val main = Dispatchers.Main.immediate
    private var watchCall: WatchCall? = null
    private var callJob: Job? = null
    private var callUpdateSeq = 0
    private var callEventsSeq = 0
    private var callSends = InOrder<CallEvents> {}
    private var callSendGap: Job? = null

    private var watchdog: Job? = null
    private var askJob: Job? = null
    private val _profileReset = MutableStateFlow(0L)
    val profileReset: StateFlow<Long> = _profileReset.asStateFlow()
    @Volatile private var phoneNode: String? = store.phoneNode
    private var statusRequest: Pair<String, CompletableDeferred<Boolean>>? = null
    private var latestStatus: String? = null
    private var listRequest: String? = null
    private var profileChecked = false
    private var profileSync = false
    private var lateEpoch: String? = null
    private var lateOrigin: LateWatchOrigin? = null
    // The turn flow moves before chat adoption and immediate-audio reservation; it is not a Done acknowledgement.
    private val adoptedLateDone = MutableStateFlow<LateWatchReady?>(null)
    private var capture: Long? = null
    /**
     * The hidden wake recorder holds a request it hasn't sent yet ([WatchBackgroundCommandOwner.pending]), as
     * [WatchWake] tells: as during a Talk capture, no later result is said to be ready or starts sounding over it.
     * Nor does a reply's own voice that only comes then, given up on long enough for hidden wake to have opened.
     */
    internal var hiddenCapture: () -> Boolean = { false }
    private var inputOrder = 0L

    init {
        capabilities.addListener({ info ->
            scope.launch(main) {
                val origin = lateOrigin ?: return@launch
                if (info.nodes.none { it.id == origin.node }) forgetLate()
            }
        }, WearCapabilities.PHONE)
    }

    private fun nextInput(): Long {
        inputOrder = maxOf(inputOrder + 1, SystemClock.elapsedRealtimeNanos())
        return inputOrder
    }

    internal fun beginTalkCapture(): Long {
        quiet()
        return nextInput().also { capture = it }
    }

    internal fun ownsTalkCapture(generation: Long): Boolean = capture == generation

    internal fun endTalkCapture(generation: Long) {
        if (capture == generation) capture = null
    }

    private fun forgetLate() {
        val origin = lateOrigin ?: return
        lateOrigin = null
        sendLateControl(origin.node, WearPaths.LATE_SPEECH, WearJson.encode(WatchStop(origin.askId)))
    }

    private fun sendLateControl(node: String, path: String, data: ByteArray) {
        scope.launch(main) {
            try {
                withTimeoutOrNull(5_000) {
                    if (phoneNow() == node) messages.sendMessage(node, path, data).await()
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* The local gate already closed. */ }
        }
    }

    fun setSpeak(on: Boolean) {
        store.setSpeak(on)
        if (!on) forgetLate()
    }

    /** Checks the phone's browsing profile before the watch uses its remembered selection. */
    suspend fun synchronizeProfile(): Boolean = withContext(main) {
        statusRequest?.let { return@withContext it.second.await() }
        val id = UUID.randomUUID().toString()
        val waiting = CompletableDeferred<Boolean>()
        statusRequest = id to waiting
        latestStatus = id
        // profileChecked stays as it is: the screen checks every 30 s, and a page asked for before that must still
        // land. A changed profile resets the watch (resetProfile), which clears what came from the old one.
        scope.launch(main) {
            try {
                val chat = store.chat.value
                val problem = send(WearPaths.STATUS, WearJson.encode(
                    PhoneStatusRequest(chat.botProfile, id, chat.scope, store.accent.value?.revision),
                )) { statusRequest?.first == id }
                if (problem != null) {
                    if (statusRequest?.first == id) {
                        profileChecked = false
                        lateEpoch = null
                        forgetLate()
                        _chats.value = null
                    }
                } else if (withTimeoutOrNull(20_000) { waiting.await() } == null && statusRequest?.first == id) {
                    profileChecked = false
                    lateEpoch = null
                    forgetLate()
                    _phone.value = PhoneState.NoHerald
                    _chats.value = null
                }
            } finally {
                if (statusRequest?.first == id) statusRequest = null
                waiting.complete(false)
            }
        }
        waiting.await()
    }

    private fun resetProfile(next: WatchScope?) {
        clearHistory()
        lateEpoch = null
        capture = null
        stop()
        endCall()
        dismissCall()
        watchdog?.cancel()
        _turn.value = null
        _liveVoice.value = false
        _chats.value = null
        listRequest = null
        store.setChat(null, null, scope = next)
        store.phoneScope = next
        store.phoneNode = phoneNode
        _profileReset.value++
    }

    /** The ask whose voice was stopped here: its clips still arriving are dropped. */
    @Volatile private var silenced: String? = null

    /** The phone sent wake phrase settings, so it has a wake phrase of its own, and answers claims. */
    @Volatile private var phoneWake = false
    private var wakeClaim: Pair<String, CompletableDeferred<Boolean>>? = null

    /**
     * The watch heard its wake phrase; may it start? The phone answers for both devices, so one utterance starts
     * once. No answer in time: an older phone (it never sent wake settings, so it has no wake phrase to clash with) lets
     * it start; a newer one's silence doesn't, and nothing is asked again.
     */
    suspend fun claimWake(): Boolean = withContext(main) {
        val id = "watch-" + UUID.randomUUID()
        val answer = CompletableDeferred<Boolean>()
        wakeClaim = id to answer
        try {
            if (send(WearPaths.WAKE_CLAIM, WearJson.encode(WakeClaim(id))) != null) return@withContext false
            withTimeoutOrNull(WAKE_CLAIM_TIMEOUT_MS) { answer.await() } ?: !phoneWake
        } finally {
            if (wakeClaim?.first == id) wakeClaim = null
        }
    }

    init {
        // Earbuds gone mid-reply silence it, here and on the phone making its clips; never on the watch's speaker.
        speech.onOutputLost = ::quiet
    }

    /** Unmarked strings are text; the OS recognizer and recorder have separate entry points. */
    fun ask(text: String) = ask(text, audio = null, audioType = null, recognized = false)

    // A profile refresh can suspend after the recognizer returned. Do not give the older speech a newer Phone stamp.
    private fun snapshotTalkInput(): WatchInput = WatchInput(lateEpoch.orEmpty(), nextInput())

    internal fun snapshotRecognizedInput(captureId: Long): WatchInput? =
        if (ownsTalkCapture(captureId)) snapshotTalkInput() else null

    internal fun askRecognized(text: String, captureId: Long, input: WatchInput) {
        if (ownsTalkCapture(captureId) && input.order == inputOrder) ask(text, audio = null, audioType = null, recognized = true, input = input)
    }

    internal fun askRecorded(audio: ByteArray, audioType: String, captureId: Long) {
        if (ownsTalkCapture(captureId) && audio.isNotEmpty()) ask(null, audio, audioType, recognized = false)
    }

    private fun ask(text: String?, audio: ByteArray?, audioType: String?, recognized: Boolean,
                    input: WatchInput = snapshotTalkInput()) {
        val spoken = recognized || audio != null
        if (text.isNullOrBlank() && !spoken) return
        capture = null
        val originNode = phoneNode
        val originalStamp = input.takeUnless { it.phoneEpoch.isBlank() }
        if (spoken) {
            forgetLate()
            speech.stop()
        } else {
            lateOrigin = null
            speech.textInput()
            // Not dependent on the typed request arriving or succeeding. The matching ask also carries this input.
            if (originalStamp != null && originNode != null) sendLateControl(originNode, WearPaths.TEXT_INPUT, WearJson.encode(originalStamp))
        }
        dismissCall()
        val id = UUID.randomUUID().toString()
        val chat = store.chat.value
        val ask = WatchAsk(id, text.orEmpty().trim(), chat.id, speak = store.speak.value && speech.canPlay(), audioType = audioType,
            botProfile = chat.botProfile, scope = chat.scope, recognizedSpeech = recognized)
        val route = speech.lateRoute()
        if (spoken && ask.speak && originalStamp != null && route != null && originNode != null && chat.scope != null) {
            lateOrigin = LateWatchOrigin(originNode, id, chat.scope, route)
        }
        _turn.value = WatchTurn(id, text?.trim(), ReplyUpdate(id, if (audio != null) ReplyPhase.Transcribing else ReplyPhase.Sending, chatId = chat.id, title = chat.title))
        if (chat.botProfile != null && !botChats) return fail(id, say(R.string.wear_update_for_bots))
        val generation = _profileReset.value
        askJob?.cancel()
        askJob = scope.launch(main) {
            if (!synchronizeProfile()) return@launch fail(id, notConnected)
            fun stillThisInput() = generation == _profileReset.value && profileChecked && _turn.value?.askId == id && input.order == inputOrder
            if (!stillThisInput()) return@launch
            if (chat.scope != null && !profileSync) return@launch fail(id, say(R.string.wear_update_for_profiles))
            // The refreshed status can authorize ordinary transport on a new link, not late speech for an old Send.
            // Freeze the complete frame before the channel opens; no retry or refresh can rebind these bytes.
            val confirmed = lateEpoch
            val confirmedLink = confirmed?.substringAfterLast(':')
            if (originalStamp?.phoneEpoch?.substringAfterLast(':') != confirmedLink && lateOrigin?.askId == id) forgetLate()
            val packet = ask.copy(input = confirmed?.let { input.copy(dispatchEpoch = it) })
            fun canSend() = stillThisInput() && lateEpoch?.substringAfterLast(':') == confirmedLink
            val bot = chat.botProfile != null
            val committing = { unsettledAsk = id }
            val sent = if (audio != null) stream(WearPaths.recordingPath(id, bot), RecordedAsk.write(packet, audio), ::canSend, committing)
                else send(if (bot) WearPaths.BOT_ASK else WearPaths.ASK, WearJson.encode(packet), ::canSend, committing)
            if (sent != null) fail(id, sent)
        }
        watchForAnswer(id)
    }

    private fun watchForAnswer(id: String) {
        watchdog?.cancel()
        watchdog = scope.launch {
            delay(ANSWER_WITHIN_MS)
            val now = _turn.value
            if (now != null && now.askId == id && now.update.seq == 0 && now.running) {
                _phone.value = PhoneState.NoHerald
                fail(id, NO_HERALD.text(context))
            }
        }
    }

    /** Hidden wake never uses quiet(): even a pending reply can make quiet send STOP. */
    // UI timeout or changing the displayed chat doesn't prove a submitted request stopped on the Phone.
    private var unsettledAsk: String? = null
    // "Coming" stays on the turn for good, so the voice itself says when it's over: ended, never come or stopped.
    // A later result holds it shut too, from before it is heard: hidden wake must not open over one being got ready.
    internal fun wakeTurnBusy(): Boolean = unsettledAsk != null || speech.lateReading ||
        _turn.value?.let { it.running || it.update.speech == ReplySpeech.Coming && speech.replyVoiceDue(it.askId) } == true

    private fun verifiedWakeTarget(chat: WatchChatChoice): Boolean = profileChecked && profileSync && safeBackgroundWake && !remoteWakeBusy &&
        store.chat.value == chat && (chat.botProfile == null || botChats) &&
        store.phoneScope?.let(chat::isVerifiedWakeTarget) == true

    internal suspend fun submitWakeAsk(audio: ByteArray, current: () -> Boolean, committed: () -> Unit) {
        val chat = store.chat.value
        val generation = _profileReset.value
        val node = phoneNode ?: return
        fun maySend() = current() && generation == _profileReset.value && node == phoneNode &&
            !wakeTurnBusy() && _call.value?.active != true && !speech.speaking.value && verifiedWakeTarget(chat)
        if (!maySend()) return
        val id = UUID.randomUUID().toString()
        val ask = WatchAsk(id, "", chat.id, speak = store.speak.value && speech.canPlay(), audioType = WatchRecorder.MIME_TYPE,
            botProfile = chat.botProfile, scope = chat.scope, backgroundWake = true)
        var dispatched = false
        val sent = stream(WearPaths.recordingPath(id, chat.botProfile != null), RecordedAsk.write(ask, audio), ::maySend) {
            // On Main, after the final check and just before handing the bytes to the transport.
            dispatched = true
            unsettledAsk = id
            committed()
            dismissCall()
            _turn.value = WatchTurn(id, null, ReplyUpdate(id, ReplyPhase.Transcribing, chatId = chat.id, title = chat.title))
            watchForAnswer(id)
        }
        if (sent != null && dispatched) fail(id, sent)
    }

    /** Stops the running turn, and the voice reading a reply. */
    fun stop() {
        askJob?.cancel()
        quiet()
        val now = _turn.value ?: return
        if (!now.running) return
        // The phone stops telling once it stops the turn: what came so far stays as the reply.
        _turn.update { it?.takeIf { t -> t.askId == now.askId }?.copy(update = now.update.copy(phase = ReplyPhase.Done, activity = null)) ?: it }
    }

    /**
     * Silences the reply: what plays stops, and clips still on their way are dropped. The phone is told while it
     * may still be making them, so it stops (and lets its connection go).
     */
    fun quiet() {
        forgetLate()
        speech.stop()
        val now = _turn.value ?: return
        silenced = now.askId
        if (now.running || now.update.speech == ReplySpeech.Coming) {
            scope.launch(main) {
                if (send(WearPaths.STOP, WearJson.encode(WatchStop(now.askId))) == null && unsettledAsk == now.askId) {
                    unsettledAsk = null
                }
            }
        }
    }

    /**
     * Starts a live voice call in the chat: the watch makes the WebRTC call, the phone gets the voice model's
     * answer and runs the conversation. Needs the microphone permission.
     */
    private var defaultRequest: Pair<String, CompletableDeferred<DefaultCallTarget>>? = null
    private var resolvedDefault: String? = null

    suspend fun resolveDefaultCall(): DefaultCallTarget {
        if (!synchronizeProfile()) return DefaultCallTarget("", error = notConnected)
        if (!profileSync) return DefaultCallTarget("", error = say(R.string.wear_update_for_profiles))
        endCall()
        dismissCall()
        val id = UUID.randomUUID().toString()
        val waiting = CompletableDeferred<DefaultCallTarget>()
        defaultRequest = id to waiting
        return try {
            send(WearPaths.DEFAULT_CALL, WearJson.encode(id))?.let { return DefaultCallTarget(id, error = it) }
            val result = withTimeout(20_000) { waiting.await() }
            val owner = result.scope
            if (result.error == null && (owner == null || owner.gateway != store.phoneScope?.gateway || result.botProfile != null && owner.profile != result.botProfile)) {
                return DefaultCallTarget(id, error = say(R.string.wear_call_target_changed))
            }
            if (result.error == null) {
                store.setChat(result.chatId, result.title, result.botProfile, result.scope)
                matchHistorySelection()
                resolvedDefault = id
            }
            result
        } finally {
            if (defaultRequest?.first == id) defaultRequest = null
        }
    }

    private fun cancelDefault() {
        defaultRequest?.second?.cancel()
        defaultRequest = null
        resolvedDefault = null
    }

    fun startCall(defaultRequestId: String? = null) {
        startCall(defaultRequestId, null)
    }

    private var wakeCallId: String? = null
    private var unsentWakeCall: String? = null
    internal val hasUnsentWakeCall: Boolean get() = unsentWakeCall != null
    internal val hasWakeCall: Boolean get() = wakeCallId != null

    internal fun cancelUnsentWakeCall() {
        unsentWakeCall?.let { finishCall(it, null) }
    }

    internal fun startWakeCall(current: () -> Boolean): Boolean = startCall(null, current)

    private fun startCall(defaultRequestId: String?, wakeAuthority: (() -> Boolean)?): Boolean {
        if (_call.value?.active == true) return false
        val chat = store.chat.value
        val node = phoneNode
        if (wakeAuthority != null && (node == null || !wakeAuthority() || !verifiedWakeTarget(chat) ||
                wakeTurnBusy() || speech.speaking.value)) return false
        val id = UUID.randomUUID().toString()
        if (wakeAuthority == null) quiet() else {
            if (!HeraldWatch.of(context).wakeStandby.retainCall(id) { endCall() }) return false
            unsentWakeCall = id
            wakeCallId = id
        }
        callUpdateSeq = 0
        callEventsSeq = 0
        callSends = InOrder { batch -> watchCall?.let { call -> batch.events.forEach(call::send) } }
        _turn.value = null
        _call.value = WatchCallState(id, CallStage.Starting)
        if (defaultRequestId != null && resolvedDefault != defaultRequestId) {
            finishCall(id, say(R.string.wear_default_call_target_changed))
            return false
        }
        if (defaultRequestId == null && chat.botProfile != null && !botChats) {
            finishCall(id, say(R.string.wear_update_for_bot_calls))
            return false
        }
        val generation = _profileReset.value
        fun current(): Boolean = generation == _profileReset.value && profileChecked && _call.value?.id == id &&
            (wakeAuthority == null || (wakeAuthority() && node == phoneNode && verifiedWakeTarget(chat) &&
                !wakeTurnBusy() && !speech.speaking.value))
        callJob = scope.launch(main) {
            if (wakeAuthority == null && !synchronizeProfile()) return@launch finishCall(id, notConnected)
            if (!current()) return@launch finishCall(id, null)
            if (chat.scope != null && !profileSync) return@launch finishCall(id, say(R.string.wear_update_for_profiles))
            val ringing = launch { ringCall(defaultRequestId) { playCallRingback(context) } }
            val call = WatchCall(context)
            watchCall = call
            try {
                val offer = call.offer()
                if (!current()) return@launch finishCall(id, null)
                send(if (defaultRequestId != null) WearPaths.DEFAULT_CALL_START else if (chat.botProfile == null) WearPaths.CALL_START else WearPaths.BOT_CALL_START,
                    WearJson.encode(CallStart(id, chat.id, offer, chat.botProfile, defaultRequestId, chat.scope, backgroundWake = wakeAuthority != null)),
                    current = ::current,
                    committing = { if (unsentWakeCall == id) unsentWakeCall = null },
                )?.let { return@launch finishCall(id, it) }
                _call.update { if (it?.id == id && it.stage == CallStage.Starting) it.copy(stage = CallStage.Connecting) else it }
                launch {
                    delay(ANSWER_WITHIN_MS)
                    if (_call.value?.id == id && callUpdateSeq == 0) {
                        _phone.value = PhoneState.NoHerald
                        finishCall(id, NO_HERALD.text(context))
                    }
                }
                launch {
                    while (true) {
                        val speaking = call.speaking()
                        if (speaking) ringing.cancel()
                        _call.update { if (it?.id == id) it.copy(speaking = speaking, level = if (it.muted || speaking) 0f else call.micLevel()) else it }
                        delay(CALL_POLL_MS)
                    }
                }
                // The phone ends a call it no longer hears from: it's told the watch is still there.
                launch {
                    while (true) {
                        delay(HEARTBEAT_MS)
                        send(WearPaths.CALL_EVENTS, WearJson.encode(CallEvents(id, ++callEventsSeq, emptyList())))
                    }
                }
                forwardEvents(id, call, ringing)
                ringing.cancel()
                // The channel closed. When the phone ended it ("stop" said), its word is on the way; else it dropped.
                delay(DROP_GRACE_MS)
                if (_call.value?.let { it.id == id && it.active } == true) {
                    send(WearPaths.CALL_END, WearJson.encode(CallEnd(id)))
                    finishCall(id, say(R.string.wear_call_dropped))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishCall(id, e.message ?: say(R.string.wear_call_start_failed))
            } finally {
                ringing.cancel()
            }
        }
        return true
    }

    /**
     * Picks up the ring for [requestId]: the phone stops ringing, and the watch talks in its chat from now on. The
     * call itself is started by the screen that holds it ([startCall]). Null once it's no longer ringing.
     */
    fun answerRing(requestId: String): WatchRing? {
        val ring = rings.stop(requestId) ?: return null
        store.setChat(ring.chatId, ring.title, scope = store.phoneScope?.let { WatchScope(it.gateway) })
        matchHistorySelection()
        scope.launch {
            // Again if it didn't go: else the phone rings on through the call.
            repeat(ANSWER_TRIES) {
                if (send(WearPaths.RING_END, WearJson.encode(RingEnd(requestId, answered = true))) != null) return@launch
                delay(ANSWER_AGAIN_MS)
            }
        }
        return ring
    }

    /** Declines the ring for [requestId]: it stops here and on the phone, where the question waits as a notification. */
    fun declineRing(requestId: String) {
        rings.stop(requestId)
        scope.launch { send(WearPaths.RING_END, WearJson.encode(RingEnd(requestId))) }
    }

    internal fun endForegroundCall() {
        if (wakeCallId == null) endCall()
    }

    /** Hangs up. */
    fun endCall() {
        cancelDefault()
        val now = _call.value?.takeIf { it.active } ?: return
        if (unsentWakeCall != now.id) scope.launch { send(WearPaths.CALL_END, WearJson.encode(CallEnd(now.id))) }
        finishCall(now.id, null)
    }

    /** Turns the microphone off or on in the call, and tells the voice model so it doesn't wait on you. */
    fun toggleMute() {
        val now = _call.value?.takeIf { it.stage == CallStage.Live } ?: return
        val muted = !now.muted
        watchCall?.setMuted(muted)
        watchCall?.send(muteEvent(UUID.randomUUID().toString(), muted))
        _call.update { if (it?.id == now.id) it.copy(muted = muted, level = 0f) else it }
    }

    /** Puts away an ended call, and what went wrong in it. */
    fun dismissCall() {
        _call.update { if (it?.active == false) null else it }
    }

    /** What the voice model sends on the event channel goes to the phone, gathered a moment, the kinds it acts on. */
    private suspend fun forwardEvents(id: String, call: WatchCall, ringing: Job) {
        while (true) {
            val first = call.events.receiveCatching().getOrNull() ?: return
            if (endsRingback(eventType(first))) ringing.cancel()
            delay(EVENT_GATHER_MS)
            val batch = mutableListOf(first)
            while (true) batch += call.events.tryReceive().getOrNull() ?: break
            if (batch.any { endsRingback(eventType(it)) }) ringing.cancel()
            val wanted = batch.filter { eventType(it) in CALL_EVENT_TYPES }
            if (wanted.isNotEmpty()) send(WearPaths.CALL_EVENTS, WearJson.encode(CallEvents(id, ++callEventsSeq, wanted)))
        }
    }

    private fun finishCall(id: String, error: String?) {
        // Once: a call already over keeps how it ended, not what failed in it after.
        if (_call.value?.let { it.id == id && it.active } != true) return
        watchCall?.close()
        watchCall = null
        if (unsentWakeCall == id) unsentWakeCall = null
        if (wakeCallId == id) {
            wakeCallId = null
            HeraldWatch.of(context).wakeStandby.releaseCall(id)
        }
        _call.update { if (it?.id == id) it.copy(stage = CallStage.Ended, error = error, speaking = false, level = 0f, thinking = false, working = null) else it }
        // Something went wrong: what the phone can do may have changed (live voice gone, signed out).
        if (error != null) refreshPhone()
        callSendGap?.cancel()
        callJob?.cancel()
        callJob = null
    }

    private fun onCallUpdate(update: CallUpdate) {
        val now = _call.value ?: return
        // Only the call on screen, and never an older update over a newer one.
        if (update.callId != now.id || !now.active || update.seq <= callUpdateSeq) return
        callUpdateSeq = update.seq
        _phone.value = PhoneState.Ready
        update.chatId?.let { store.adoptChat(it, update.title ?: store.chat.value.title, update.scope) }
        matchHistorySelection()
        store.setStats(update.model, update.contextPercent)
        if (update.phase == CallPhase.Ended) {
            finishCall(now.id, update.error)
            return
        }
        // The phone repeats it until it hears from the call; the call takes the first.
        update.answerSdp?.let { sdp ->
            scope.launch(main) {
                try {
                    watchCall?.answer(sdp)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Hung up meanwhile: the failure is only the call closing under it.
                    if (_call.value?.let { it.id == now.id && it.active } != true) return@launch
                    send(WearPaths.CALL_END, WearJson.encode(CallEnd(now.id)))
                    finishCall(now.id, e.message ?: say(R.string.wear_call_no_connect))
                }
            }
        }
        _call.update {
            if (it?.id != now.id || !it.active) it
            else it.copy(
                stage = if (update.phase == CallPhase.Live) CallStage.Live else it.stage,
                liveSince = it.liveSince ?: SystemClock.elapsedRealtime().takeIf { update.phase == CallPhase.Live },
                caption = update.caption ?: it.caption,
                captionIsVoice = if (update.caption != null) update.captionIsVoice else it.captionIsVoice,
                thinking = update.thinking,
                working = update.working,
                error = update.error,
            )
        }
    }

    /** What Herald says to the voice model, in the order it was said, though messages may overtake each other. */
    private fun onCallSend(events: CallEvents) {
        val now = _call.value ?: return
        if (events.callId != now.id || !now.active) return
        val order = callSends
        order.add(events.seq, events)
        if (order.waiting && callSendGap?.isActive != true) callSendGap = scope.launch(main) { order.skipGaps() }
    }

    fun newChat() {
        clearHistory()
        cancelDefault()
        capture = null
        forgetLate()
        speech.stop()
        // A call talks in its chat: another one hangs it up.
        endCall()
        dismissCall()
        store.setChat(null, null, scope = store.phoneScope.takeIf { profileSync && profileChecked })
        _liveVoice.value = false
        refreshPhone()
        _turn.value = null
    }

    fun pickChat(chat: WatchChat) {
        clearHistory()
        cancelDefault()
        capture = null
        forgetLate()
        speech.stop()
        if (chat.id != store.chat.value.id || store.chat.value.botProfile != null || _chats.value?.scope != store.chat.value.scope) endCall()
        dismissCall()
        store.setChat(chat.id, chat.title, scope = _chats.value?.scope)
        _liveVoice.value = false
        refreshPhone()
        _turn.value = null
    }

    fun pickBot(bot: WatchBot) {
        clearHistory()
        cancelDefault()
        capture = null
        forgetLate()
        speech.stop()
        if (bot.profile != store.chat.value.botProfile || _chats.value?.scope?.copy(profile = bot.profile) != store.chat.value.scope) endCall()
        dismissCall()
        store.setChat(null, bot.title, bot.profile, _chats.value?.scope?.copy(profile = bot.profile))
        _liveVoice.value = false
        refreshPhone()
        _turn.value = null
    }

    fun refreshChats() {
        scope.launch(main) {
            if (!profileChecked && !synchronizeProfile()) {
                _chats.value = ChatList(error = notConnected, botError = notConnected)
                return@launch
            }
            val id = UUID.randomUUID().toString()
            listRequest = id
            send(WearPaths.CHATS, WearJson.encode(ChatListRequest(id))) { profileChecked && listRequest == id }?.let {
                if (listRequest == id) _chats.value = ChatList(error = it, botError = it)
            }
        }
    }

    fun refreshPhone() {
        scope.launch(main) { synchronizeProfile() }
    }

    /** A message from the selected phone, or the debug fake phone. */
    fun onMessage(path: String, data: ByteArray, sourceNode: String? = null) {
        scope.launch(main) {
            if (sourceNode != null && sourceNode != phoneNode) {
                // None known yet (just updated) or another phone paired since: the reachable phone is taken, and its
                // profile is checked again before the watch's remembered chat is used. A ring then still rings.
                if (sourceNode != phoneNow()) return@launch
                if (phoneNode != sourceNode) {
                    phoneNode = sourceNode
                    profileChecked = false
                    lateEpoch = null
                    forgetLate()
                    clearHistory()
                    HeraldWatch.of(context).callDisplay.bindPhone(sourceNode)
                }
            }
            when (path) {
                WearPaths.PROFILE_CHANGED -> {
                    clearHistory()
                    profileChecked = false
                    lateEpoch = null
                    forgetLate()
                    statusRequest?.second?.complete(false)
                    statusRequest = null
                    synchronizeProfile()
                }
                WearPaths.DEFAULT_CALL -> WearJson.decode<DefaultCallTarget>(data)?.let { target ->
                    defaultRequest?.takeIf { it.first == target.requestId }?.second?.complete(target)
                }
                WearPaths.HISTORY -> WearJson.decode<HistoryPage>(data)?.let(::receiveHistory)
                WearPaths.REPLY -> WearJson.decode<ReplyUpdate>(data)?.let { onReply(it, sourceNode) }
                WearPaths.CHATS -> WearJson.decode<ChatList>(data)?.let {
                    if (!profileChecked) return@let
                    if (profileSync) {
                        if (it.requestId != listRequest) return@let
                        if (it.scope != store.phoneScope) {
                            if (it.scope == null && (it.error != null || it.botError != null)) {
                                _chats.value = it.copy(chats = emptyList(), bots = emptyList())
                            }
                            refreshPhone()
                        } else _chats.value = it
                    } else if (it.requestId == null || it.requestId == listRequest) _chats.value = it
                }
                WearPaths.CALL_UPDATE -> WearJson.decode<CallUpdate>(data)?.let(::onCallUpdate)
                WearPaths.CALL_SEND -> WearJson.decode<CallEvents>(data)?.let(::onCallSend)
                // Not over a call already on: the question is asked there anyway, and it waits on the phone.
                // On a call it doesn't ring over it: the phone, told nothing, rings on and shows its own call here.
                WearPaths.RING -> WearJson.decode<WatchRing>(data)?.let {
                    if (_call.value?.active != true && rings.ring(it)) {
                        scope.launch { send(WearPaths.RING_ON, WearJson.encode(RingOn(it.requestId))) }
                    }
                }
                WearPaths.RING_END -> WearJson.decode<RingEnd>(data)?.let { rings.stop(it.requestId) }
                WearPaths.WAKE_CLAIM -> WearJson.decode<WakeClaim>(data)?.let { claim ->
                    wakeClaim?.takeIf { it.first == claim.id }?.second?.complete(claim.granted == true)
                }
                WearPaths.STATUS -> WearJson.decode<PhoneStatus>(data)?.let { status ->
                    if (status.accent?.let(store::setAccent) == true) TileService.getUpdater(context).requestUpdate(AskTileService::class.java)
                    // The wake phrase settings, from any status that says them; one that doesn't leaves the watch's
                    // as they are.
                    status.wake?.let {
                        phoneWake = true
                        store.setWake(it)
                    }
                    val pending = statusRequest
                    if (status.requestId != latestStatus && (status.profileSync || status.requestId != null)) return@let
                    if (pending == null && (!profileChecked || status.activeScope != store.phoneScope)) return@let
                    profileSync = status.profileSync
                    val valid = status.signedIn && (!profileSync || status.activeScope != null)
                    if (valid && (store.phoneNode != phoneNode || store.phoneScope != status.activeScope)) resetProfile(status.activeScope)
                    else if (!valid && (store.phoneScope != null || store.chat.value.id != null || store.chat.value.botProfile != null || store.chat.value.scope != null || _chats.value != null)) resetProfile(null)
                    if (lateEpoch?.substringAfterLast(':') != status.lateEpoch?.substringAfterLast(':')) forgetLate()
                    lateEpoch = status.lateEpoch.takeIf { valid && sourceNode != null }
                    profileChecked = valid
                    botChats = status.botChats
                    safeBackgroundWake = status.safeBackgroundWake
                    remoteWakeBusy = status.backgroundWakeBusy
                    historySupported = status.history
                    if (status.botProfile == store.chat.value.botProfile && (store.chat.value.scope == null || status.scope == store.chat.value.scope)) status.liveVoice?.let { _liveVoice.value = it }
                    _phone.value = when {
                        !status.signedIn -> PhoneState.SignedOut
                        status.connected -> PhoneState.Ready
                        status.failed -> PhoneState.Unreachable
                        else -> PhoneState.Reconnecting
                    }
                    pending?.second?.complete(valid)
                    if (valid && _chats.value == null) refreshChats()
                    if (valid && profileSync && store.chat.value.scope != null && status.scope != store.chat.value.scope) {
                        // The reset replaced the conversation whose voice capability was checked.
                        if (statusRequest?.first == status.requestId) statusRequest = null
                        refreshPhone()
                    }
                }
            }
        }
    }

    /**
     * MessageClient delivery alone is not proof that Done has been adopted. This bounded request can overtake it;
     * no audio is held here and the ordinary reply proceeds independently. This is not a grant to start playback.
     */
    internal suspend fun onLateSpeechReady(data: ByteArray, sourceNode: String): Boolean = withContext(main) {
        if (data.size > 4096) return@withContext false
        val ready = WearJson.decode<LateWatchReady>(data) ?: return@withContext false
        val origin = lateOrigin ?: return@withContext false
        fun eligible(): Boolean = lateOrigin === origin && phoneNode == sourceNode && origin.node == sourceNode &&
            origin.askId == ready.askId && origin.scope == ready.scope && profileChecked && lateEpoch != null &&
            capture == null && !hiddenCapture() && _call.value?.active != true && store.speak.value
        if (!eligible() || ready.chatId.isBlank() || ready.doneSeq <= 0) return@withContext false
        val adopted = withTimeoutOrNull(LATE_READY_MS) {
            adoptedLateDone.first { done -> !eligible() || done != null && done.askId == ready.askId && done.doneSeq >= ready.doneSeq }
        }
        adopted == ready && eligible() && origin.adopted(sourceNode, phoneNode, ready.askId, ready.scope, ready.chatId,
            store.chat.value, _turn.value) && _turn.value?.update?.seq == ready.doneSeq
    }

    /** This does not update a turn, change its selected chat or invoke local TTS on refusal. */
    internal fun onLateSpeech(bytes: ByteArray, sourceNode: String) {
        val (clip, audio) = LateWatchClip.read(bytes) ?: return
        scope.launch(main) {
            val origin = lateOrigin ?: return@launch
            fun current(): Boolean = lateOrigin === origin && profileChecked && lateEpoch != null &&
                capture == null && !hiddenCapture() && _call.value?.active != true && store.speak.value &&
                origin.matches(sourceNode, phoneNode, clip, store.chat.value, _turn.value)
            if (!current()) return@launch
            // The player asks this last, muted on its verified route: the phone refuses a clip whose request newer
            // input retired before it answers. No answer in time, or any other than its yes, is a refusal too.
            speech.lateClip("late:${clip.askId}:${clip.report}", clip.index, clip.count, clip.mimeType, audio, origin.route, scope, ::current) {
                withTimeoutOrNull(5_000) {
                    if (phoneNow() != origin.node || !current()) return@withTimeoutOrNull false
                    messages.sendRequest(origin.node, WearPaths.LATE_SPEECH_START, WearJson.encode(clip)).await()
                        .contentEquals(byteArrayOf(1))
                } == true
            }
        }
    }

    /** A clip of the reply's voice. */
    fun onSpeech(path: String, bytes: ByteArray, sourceNode: String? = null) {
        if (sourceNode != null && sourceNode != phoneNode) return
        val clip = WearPaths.parseSpeech(path) ?: return
        val now = _turn.value ?: return
        if (clip.askId != now.askId || clip.askId == silenced || !store.speak.value) return
        scope.launch(main) {
            if ((sourceNode == null || sourceNode == phoneNode) && _turn.value?.askId == clip.askId && clip.askId != silenced) {
                // Hidden wake stays shut while this voice is awaited or sounds, so a clip that finds the hidden recorder
                // holding a request comes after it was given up on. It is dropped, not read over the recording nor
                // kept for after it, and what is left of that voice with it, as when the voice is stopped here.
                if (hiddenCapture()) {
                    silenced = clip.askId
                } else speech.clip(clip.askId, clip.index, clip.count, clip.mimeType, bytes)
            }
        }
    }

    private fun onReply(update: ReplyUpdate, sourceNode: String?) {
        if (unsettledAsk == update.askId && (update.phase == ReplyPhase.Done || update.phase == ReplyPhase.Failed)) {
            unsettledAsk = null
        }
        var taken = false
        _turn.update { now ->
            taken = false
            // Only the ask on screen, and never an older update over a newer one.
            if (now == null || update.askId != now.askId || update.seq <= now.update.seq) return@update now
            if (!now.running && update.phase != ReplyPhase.Done) return@update now
            taken = true
            now.copy(update = update)
        }
        if (!taken) return
        _phone.value = PhoneState.Ready
        update.chatId?.let { store.adoptChat(it, update.title ?: store.chat.value.title, update.scope) }
        matchHistorySelection()
        store.setStats(update.model, update.contextPercent)
        if (update.phase == ReplyPhase.Done) {
            val allowSpeech = update.askId != silenced && store.speak.value
            when (update.speech) {
                ReplySpeech.Coming -> if (allowSpeech) speech.reserveImmediate(update.askId)
                ReplySpeech.Off -> speech.noImmediate(update.askId)
                // The watch's own voice instead, said late, is the same voice: not over a hidden recording either.
                ReplySpeech.Unavailable -> if (allowSpeech && !hiddenCapture() && update.text.isNotBlank()) {
                    speech.say(update.askId, spokenText(update.text))
                } else speech.noImmediate(update.askId)
            }
            val origin = lateOrigin
            val chatId = update.chatId
            val owner = update.scope
            if (sourceNode != null && chatId != null && owner != null &&
                origin?.adopted(sourceNode, phoneNode, update.askId, owner, chatId, store.chat.value, _turn.value) == true
            ) adoptedLateDone.value = LateWatchReady(update.askId, owner, chatId, update.seq)
            if (update.text.isNotBlank()) {
                store.lastReply = update.text
                TileService.getUpdater(context).requestUpdate(AskTileService::class.java)
            }
        }
    }

    private fun fail(askId: String, message: String) {
        if (lateOrigin?.askId == askId) forgetLate()
        _turn.update { now ->
            if (now == null || now.askId != askId || !now.running) now else now.copy(update = now.update.copy(phase = ReplyPhase.Failed, error = message, activity = null))
        }
    }

    /** Sends a message to Herald on the phone; null when it went, else what to tell the person. */
    private suspend fun send(path: String, data: ByteArray, current: () -> Boolean = { true }): String? =
        send(path, data, current, committing = {})

    private suspend fun send(path: String, data: ByteArray, current: () -> Boolean, committing: () -> Unit): String? =
        reach(path, data, current, fakeCommitting = committing) { node ->
            committing()
            messages.sendMessage(node, path, data).await()
        }

    private suspend fun stream(path: String, data: ByteArray, current: () -> Boolean, committing: () -> Unit): String? =
        reach(path, data, current, fakeCommitting = committing) { node ->
            val channel = channels.openChannel(node, path).await()
            try {
                val output = channels.getOutputStream(channel).await()
                if (!current()) return@reach
                committing()
                withContext(Dispatchers.IO) { output.use { it.write(data) } }
            } finally {
                channels.close(channel)
            }
        }

    /** Runs [block] with Herald's phone node; [path] and [data] go to the fake phone when it stands in. */
    private suspend fun reach(
        path: String, data: ByteArray, current: () -> Boolean, fakeCommitting: () -> Unit, block: suspend (String) -> Unit,
    ): String? {
        return try {
            val node = reachablePhone()
            if (!current()) return say(R.string.wear_profile_changed_short)
            if (node == null) {
                if (fake != null) {
                    phoneNode = "debug-fake"
                    _phone.value = PhoneState.Ready
                    fakeCommitting()
                    fake.receive(path, data)
                    return null
                }
                _phone.value = PhoneState.NotConnected
                return notConnected
            }
            if (phoneNode != null && phoneNode != node.id) {
                profileChecked = false
                lateEpoch = null
                forgetLate()
                if (path != WearPaths.STATUS) return say(R.string.wear_phone_changed)
            }
            phoneNode = node.id
            HeraldWatch.of(context).callDisplay.bindPhone(node.id)
            block(node.id)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            say(R.string.wear_phone_unreachable_short)
        }
    }

    /** The phone Herald talks to now. */
    private suspend fun reachablePhone(): Node? {
        val phone = capabilities.getCapability(WearCapabilities.PHONE, CapabilityClient.FILTER_REACHABLE).await().nodes
        // A phone's capabilities can reach the watch minutes after Herald is installed or updated there: until
        // then the connected phone is tried anyway, and one without Herald never answers (ANSWER_WITHIN_MS).
        val connected = if (phone.isEmpty()) nodes.connectedNodes.await() else emptyList()
        return phone.firstOrNull { it.isNearby } ?: phone.firstOrNull() ?: connected.firstOrNull { it.isNearby } ?: connected.firstOrNull()
    }

    private suspend fun phoneNow(): String? = try {
        reachablePhone()?.id
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        /** Kyllene on the phone didn't answer, for a screen to say. */
        val NO_HERALD = WatchLine.Res(R.string.wear_phone_no_app)
        private const val ANSWER_WITHIN_MS = 30_000L
        private const val LATE_READY_MS = 2_000L
        private const val CALL_POLL_MS = 100L
        private const val EVENT_GATHER_MS = 120L

        /** The phone gives up on a call after 30 s without a word from the watch. */
        private const val HEARTBEAT_MS = 10_000L
        private const val DROP_GRACE_MS = 2_000L
        private const val ANSWER_TRIES = 3
        private const val ANSWER_AGAIN_MS = 1_000L
    }
}

/** The `type` of an event-channel message; null for garbage. */
internal fun eventType(raw: String): String? = runCatching {
    (WearJson.json.parseToJsonElement(raw) as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
}.getOrNull()

/** Tells the voice model the microphone is off or on again (its `session.input_audio.mute`). */
internal fun muteEvent(id: String, muted: Boolean): String = buildJsonObject {
    put("event_id", id)
    put("type", if (muted) "session.input_audio.mute" else "session.input_audio.unmute")
}.toString()

/** A reply as it should sound in the watch's own voice: the words, without the markdown around them. */
internal fun spokenText(markdown: String): String = markdown
    .replace(Regex("```[\\s\\S]*?(?:```|$)"), "")
    .replace(Regex("""\[([^\]]+)\]\(([^)]+)\)"""), "$1")
    .replace(Regex("`([^`]+)`"), "$1")
    .replace(Regex("""\bhttps?://\S+""", RegexOption.IGNORE_CASE), "")
    .replace(Regex("[*_~>#|]"), "")
    .replace(Regex("""\s+"""), " ")
    .trim()
