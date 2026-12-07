package dev.hermeskotlin.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

internal data class WatchAudioRoute(val id: Int, val type: Int)

/**
 * Plays a reply aloud on the watch: the gateway's voice in clips as the phone sends them, in order, or the watch's
 * own voice when the gateway couldn't make one. Main thread only.
 */
class SpeechOut internal constructor(
    private val context: Context,
    private val selectOutput: (MediaPlayer, AudioDeviceInfo) -> Boolean = { player, device -> player.setPreferredDevice(device) },
) {

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private var askId: String? = null
    private class LateStart(
        val route: WatchAudioRoute,
        val scope: CoroutineScope,
        val current: () -> Boolean,
        val permit: suspend () -> Boolean,
    )

    private class Piece(val file: File, val late: LateStart?)
    private class Batch(val count: Int, val pieces: MutableMap<Int, Piece> = sortedMapOf())
    private val clips = sortedMapOf<Int, Piece>()
    private val lateQueue = linkedMapOf<String, Batch>()
    private var latePlaying = false
    private var sounded = false
    private var permission: Job? = null
    private var next = 0
    private var count = 0
    private var player: MediaPlayer? = null
    private var playing: File? = null
    private val main = Handler(Looper.getMainLooper())
    private val giveUp = Runnable { clearReply(); pump() }
    private var reservedImmediate: String? = null
    private var seenImmediate: String? = null
    private var fallbackAsk: String? = null
    private val firstClipExpired = Runnable {
        seenImmediate = reservedImmediate
        reservedImmediate = null
        pump()
    }
    private val fallbackInitExpired = Runnable {
        pendingSay = null
        pump()
    }
    private var releaseRouting: (() -> Unit)? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSay: String? = null
    private var localTtsLast: String? = null
    private var localTtsGeneration = 0L

    /**
     * A voice is owed, being got ready or sounding. Owed: a reply's first clip ([reserveImmediate]) or the next clip of
     * a reading is awaited, the watch's own voice is starting up ([say]), or a later result waits behind one of those.
     * Being got ready: a clip has its player, a later result's still muted. Each of these ends by itself: a clip or
     * the engine that doesn't come within [CLIP_WITHIN_MS] is given up on, a later result's start has its own bounds,
     * and what sounds ends or is stopped.
     */
    internal val voiceDue: Boolean
        get() = reservedImmediate != null || player != null || next < count || pendingSay != null || localTtsLast != null ||
            lateQueue.isNotEmpty() || _speaking.value

    /**
     * The earbuds a reply was playing through are gone, mid-reply: the reply is silenced ([WatchLink.quiet]), never
     * moved on to the watch's own speaker. Unset, it only stops.
     */
    var onOutputLost: (() -> Unit)? = null

    /**
     * Android's warning that audio is about to move to the watch's own speaker (earbuds disconnected), listened
     * for only while a reply plays, as Android's guide on outputs advises
     * (https://developer.android.com/media/platform/output#becoming-noisy).
     */
    private val becomingNoisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY || !_speaking.value) return
            main.post { if (_speaking.value) onOutputLost?.invoke() ?: stop() }
        }
    }
    private var listeningForUnplug = false

    private fun speakingNow(on: Boolean) {
        _speaking.value = on
        if (on == listeningForUnplug) return
        listeningForUnplug = on
        if (on) {
            runCatching { ContextCompat.registerReceiver(context, becomingNoisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_EXPORTED) }
        } else {
            runCatching { context.unregisterReceiver(becomingNoisy) }
        }
    }

    /**
     * Whether anything would be heard: a speaker, or earbuds or a headset over Bluetooth. Many watches have
     * no speaker, and asking the gateway for a voice nobody hears only costs time.
     */
    fun canPlay(): Boolean = routes().isNotEmpty()

    /** Keep the originating output; if a private route disappears, do not select the speaker in its place. */
    internal fun lateRoute(): WatchAudioRoute? {
        val selected = routes().let { routes ->
            routes.firstOrNull { it.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } ?: routes.firstOrNull()
        } ?: return null
        return WatchAudioRoute(selected.id, selected.type).takeIf(::canVerifyOutput)
    }

    private val audioManager get() = context.getSystemService(AudioManager::class.java)
    private fun outputs() = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()

    private fun WatchAudioRoute.matches(device: AudioDeviceInfo) = id == device.id && type == device.type

    // Before API 36 Android only reports the primary route. Refuse any configuration with another possible output.
    private fun canVerifyOutput(route: WatchAudioRoute): Boolean = if (Build.VERSION.SDK_INT >= 36) {
        outputs().any { route.matches(it) }
    } else {
        outputs().singleOrNull()?.let { route.matches(it) } == true
    }

    private fun routes(): List<AudioDeviceInfo> {
        val audible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AUDIBLE + setOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER)
        } else {
            AUDIBLE
        }
        return outputs().filter { it.type in audible }
    }

    /** Done/Coming arrived before the first immediate clip or its fallback. Never reserve again for that same reply. */
    internal fun reserveImmediate(id: String) {
        if (seenImmediate == id || reservedImmediate == id) return
        clearReservation()
        reservedImmediate = id
        main.postDelayed(firstClipExpired, CLIP_WITHIN_MS)
    }

    internal fun noImmediate(id: String) {
        if (reservedImmediate != id) return
        seenImmediate = id
        clearReservation()
        pump()
    }

    private fun clearReservation() {
        reservedImmediate = null
        main.removeCallbacks(firstClipExpired)
    }

    private fun claimImmediate(id: String): Boolean {
        val hold = reservedImmediate == id
        clearReservation()
        seenImmediate = id
        return hold
    }

    /** Clip [index] of [count] for the reply to [askId]; a clip for another ask than the one playing starts over. */
    fun clip(askId: String, index: Int, count: Int, mimeType: String, bytes: ByteArray) {
        if (askId != this.askId) {
            if (claimImmediate(askId)) {
                clearReply() // Keep the late queue while the reserved immediate pieces play.
            } else stop()
            seenImmediate = askId
            this.askId = askId
        }
        this.count = count
        clips.put(index, Piece(save(mimeType, bytes), null))?.file?.delete()
        pump()
    }

    /** A later clip never replaces immediate or already sounding audio. Keep only a bounded, process-local queue. */
    internal fun lateClip(id: String, index: Int, count: Int, mime: String, bytes: ByteArray,
                          route: WatchAudioRoute, scope: CoroutineScope, current: () -> Boolean, permit: suspend () -> Boolean) {
        if (!current() || lateQueue.values.sumOf { it.pieces.size } + clips.size >= 32) return
        val pieces = if (id == askId && latePlaying) {
            if (index < next || count != this.count || player != null && index == next) return
            clips
        } else {
            val batch = lateQueue.getOrPut(id) { Batch(count) }
            if (count != batch.count) return
            batch.pieces
        }
        if (index in pieces) return
        val file = try { save(mime, bytes) } catch (_: Exception) {
            // The entry made above for this reading, when nothing came to be in it: also for a repeat of the reading
            // read last. Left there it would count as a later result still owed, with nothing to move it on.
            if (pieces.isEmpty() && lateQueue[id]?.pieces === pieces) lateQueue.remove(id)
            return
        }
        pieces[index] = Piece(file, LateStart(route, scope, current, permit))
        pump()
    }

    /** Text only prevents future late starts; a clip that actually started may play to its end. */
    internal fun textInput() {
        clearReservation()
        clearLateQueue()
        if (sounded) {
            clips.values.forEach { it.file.delete() }
            clips.clear()
            count = next + 1
        } else if (localTtsLast == null) {
            clearReply()
        }
    }

    private fun save(mime: String, bytes: ByteArray): File {
        val file = File.createTempFile("reply-", "." + extensionOf(mime), context.cacheDir)
        try { file.writeBytes(bytes); return file } catch (e: Exception) { file.delete(); throw e }
    }

    /** Reads [text] in the watch's own voice. */
    fun say(askId: String, text: String) {
        if (fallbackAsk == askId) return
        val preserveLate = claimImmediate(askId)
        if (preserveLate) {
            clearReply()
        } else stop()
        fallbackAsk = askId
        seenImmediate = askId
        this.askId = askId
        val engine = tts
        if (engine != null && ttsReady) {
            speakNow(engine, text)
            return
        }
        pendingSay = text
        // The engine gets as long as a clip does, also when no first clip was awaited any more: the text must not
        // wait for good, with later results and hidden wake held back behind it.
        main.postDelayed(fallbackInitExpired, CLIP_WITHIN_MS)
        if (engine == null) {
            tts = TextToSpeech(context) { status ->
                main.post {
                    main.removeCallbacks(fallbackInitExpired)
                    ttsReady = status == TextToSpeech.SUCCESS
                    val waiting = pendingSay
                    pendingSay = null
                    if (ttsReady && waiting != null) tts?.let { speakNow(it, waiting) }
                    else pump()
                }
            }
        }
    }

    fun stop() {
        clearReservation()
        clearLateQueue()
        clearReply()
    }

    private fun clearLateQueue() {
        lateQueue.values.forEach { batch -> batch.pieces.values.forEach { it.file.delete() } }
        lateQueue.clear()
    }

    private fun clearReply() {
        main.removeCallbacks(giveUp)
        main.removeCallbacks(fallbackInitExpired)
        permission?.cancel()
        permission = null
        val previousPlayer = player
        player = null
        releaseRouting?.invoke()
        releaseRouting = null
        previousPlayer?.release()
        playing?.delete()
        playing = null
        clips.values.forEach { it.file.delete() }
        clips.clear()
        latePlaying = false
        sounded = false
        next = 0
        count = 0
        askId = null
        pendingSay = null
        localTtsLast = null
        tts?.stop()
        speakingNow(false)
    }

    fun release() {
        stop()
        tts?.shutdown()
        tts = null
    }

    private fun pump() {
        if (reservedImmediate != null || player != null || pendingSay != null || localTtsLast != null || count == 0 && _speaking.value) return
        main.removeCallbacks(giveUp)
        if (next >= count && lateQueue.isNotEmpty()) {
            val batch = lateQueue.entries.first()
            // Once promoted, the report is contiguous, just like the immediate reply's clips.
            askId = batch.key
            count = batch.value.count
            next = 0
            clips.putAll(batch.value.pieces)
            lateQueue.remove(batch.key)
            latePlaying = true
        }
        val piece = clips.remove(next)
        if (piece == null) {
            // A clip lost on the way (or never made) would leave the reply "speaking" for good.
            if (next < count) main.postDelayed(giveUp, CLIP_WITHIN_MS)
            return
        }
        val file = piece.file
        val late = piece.late
        speakingNow(late == null)
        sounded = false
        val media = MediaPlayer()
        player = media
        playing = file
        fun finished() {
            if (player !== media) return
            permission?.cancel()
            permission = null
            player = null
            releaseRouting?.invoke()
            releaseRouting = null
            media.release()
            file.delete()
            playing = null
            sounded = false
            next++
            if (next >= count) {
                speakingNow(false)
                latePlaying = false
            }
            pump()
        }
        try {
            media.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            media.setDataSource(file.absolutePath)
            media.setOnCompletionListener { finished() }
            media.setOnErrorListener { _, _, _ ->
                finished()
                true
            }
            media.setOnPreparedListener {
                if (late == null) {
                    if (player === media) {
                        media.start()
                        sounded = true
                    }
                } else {
                    val starting = late.scope.launch(Dispatchers.Main.immediate) {
                        try {
                            if (player !== media) return@launch
                            val route = routes().firstOrNull { late.route.matches(it) }
                            // Muted, the player finds its route first. The phone is asked only then: what it answered
                            // before the route was known could be out of date by the time the clip sounds.
                            val routed = late.current() && route != null && canVerifyOutput(late.route) &&
                                selectOutput(media, route) && prepareOnRoute(media, late)
                            if (player !== media) return@launch
                            val permitted = routed && late.current() && late.permit()
                            if (player !== media) return@launch
                            // After the phone's yes only the muted rewind is waited for. The yes can't be made one
                            // with the start: newer input on the phone from here on may find this clip about to sound
                            // or sounding, and then stops the next one, never this one.
                            if (!permitted || !late.current() || !rewind(media)) {
                                if (player !== media) return@launch
                                clearReply()
                                pump()
                                return@launch
                            }
                            if (player !== media) return@launch
                            // The player has run silently to discover its route; the audible boundary is here.
                            if (!late.current() || routedTo(media, late.route) != true) {
                                clearReply()
                                pump()
                                return@launch
                            }
                            media.isLooping = false
                            sounded = true
                            media.setVolume(1f, 1f)
                            speakingNow(true)
                        } catch (e: CancellationException) { throw e } catch (_: Exception) {
                            finished()
                        }
                    }
                    permission = starting
                    // However the start ends without the clip sounding (its request or its scope cancelled, even
                    // before it began), the muted player isn't left behind: let go here, on the thread it was made on.
                    starting.invokeOnCompletion {
                        main.post {
                            if (player === media && !sounded) {
                                clearReply()
                                pump()
                            }
                        }
                    }
                }
            }
            media.prepareAsync()
        } catch (_: Exception) {
            finished()
        }
    }

    /**
     * Android only reports the actual route while playing. Start muted and verify; it stays muted and playing while
     * the phone is asked, and [rewind] comes after that.
     */
    private suspend fun prepareOnRoute(media: MediaPlayer, late: LateStart): Boolean {
        val manager = audioManager ?: return false
        fun checkRoute() {
            if (player === media && sounded && runCatching { routedTo(media, late.route) }.getOrNull() != true) {
                media.setVolume(0f, 0f)
                clearReply()
                pump()
            }
        }
        val routing = AudioRouting.OnRoutingChangedListener { checkRoute() }
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = checkRoute()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = checkRoute()
        }
        media.setVolume(0f, 0f)
        // Round again while muted: a short clip must not end unheard while the phone is asked.
        media.isLooping = true
        releaseRouting = {
            runCatching { media.removeOnRoutingChangedListener(routing) }
            runCatching { manager.unregisterAudioDeviceCallback(devices) }
        }
        media.addOnRoutingChangedListener(routing, main)
        manager.registerAudioDeviceCallback(devices, main)
        media.start()
        return withTimeoutOrNull(ROUTING_WITHIN_MS) {
            while (player === media && late.current() && routedTo(media, late.route) == null) delay(20)
            player === media && late.current() && routedTo(media, late.route) == true
        } == true
    }

    /** Back to the clip's first sound, still muted and playing: the last thing waited for before it sounds. */
    private suspend fun rewind(media: MediaPlayer): Boolean = withTimeoutOrNull(ROUTING_WITHIN_MS) {
        suspendCancellableCoroutine<Boolean> { ready ->
            media.setOnSeekCompleteListener {
                if (ready.isActive) ready.resume(true)
            }
            media.seekTo(0L, MediaPlayer.SEEK_PREVIOUS_SYNC)
        }
    } == true

    /** null: the platform hasn't reported a route yet. False: an ambiguous or different route. */
    private fun routedTo(media: MediaPlayer, route: WatchAudioRoute): Boolean? {
        if (!canVerifyOutput(route)) return false
        val reported = if (Build.VERSION.SDK_INT >= 36) media.routedDevices else listOfNotNull(media.routedDevice)
        if (reported.isEmpty()) return null
        return reported.singleOrNull()?.let { route.matches(it) } == true
    }

    private fun speakNow(engine: TextToSpeech, text: String) {
        // The engine takes at most getMaxSpeechInputLength() at a time; the rest of a long reply waits in its queue.
        val most = TextToSpeech.getMaxSpeechInputLength().coerceAtMost(MAX_TTS_PIECE)
        val pieces = text.chunked(most)
        if (pieces.isEmpty()) { pump(); return }
        val prefix = "reply-${++localTtsGeneration}-"
        val lastPiece = "$prefix${pieces.lastIndex}"
        localTtsLast = lastPiece
        speakingNow(true)
        engine.language = Locale.getDefault()
        fun settled(failed: Boolean) {
            if (localTtsLast != lastPiece) return
            localTtsLast = null
            if (failed) engine.stop()
            speakingNow(false)
            pump()
        }
        engine.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    // Intermediate chunks leave this reply stoppable, unplug-guarded and ahead of late audio.
                    if (utteranceId == lastPiece) main.post { settled(failed = false) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId?.startsWith(prefix) == true) main.post { settled(failed = true) }
                }
            },
        )
        pieces.forEachIndexed { i, piece ->
            if (engine.speak(piece, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "$prefix$i") != TextToSpeech.SUCCESS) {
                settled(failed = true)
                return
            }
        }
    }

    private fun extensionOf(mimeType: String) = when {
        "ogg" in mimeType || "opus" in mimeType -> "ogg"
        "wav" in mimeType -> "wav"
        "flac" in mimeType -> "flac"
        else -> "mp3"
    }

    private companion object {
        const val MAX_TTS_PIECE = 3_000
        const val ROUTING_WITHIN_MS = 700L

        /** How long the next clip may take after the last one ended: the gateway makes one in a few seconds. */
        const val CLIP_WITHIN_MS = 20_000L
        val AUDIBLE = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )
    }
}
