package dev.hermeskotlin.android.notify

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.hermeskotlin.core.voice.VoiceKeepAlive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.android.ext.android.inject

/**
 * Keeps a voice chat going with the screen off or another app in front, like a call: a microphone
 * foreground service, which is the only way Android lets an app keep listening out of sight. Its
 * notification's End ends the chat.
 */
class VoiceCallService : Service() {

    private val notifications: ChatNotifications by inject()
    private val keeper: VoiceCallKeeper by inject()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END) {
            keeper.end()
            return START_NOT_STICKY
        }
        val startGeneration = intent?.getLongExtra(EXTRA_GENERATION, 0L) ?: 0L
        val end = PendingIntent.getService(
            this, 0, Intent(this, VoiceCallService::class.java).setAction(ACTION_END), PendingIntent.FLAG_IMMUTABLE,
        )
        // Into the foreground first, always: a service started this way and stopped before it is a crash.
        try {
            ServiceCompat.startForeground(
                this,
                ChatNotifications.VOICE_ID,
                notifications.voiceCall(end),
                // Types are Android 10+; the microphone one, 11+.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        } catch (e: Exception) {
            // Android 14+ refuses a microphone service without the permission, or from the background.
            Log.w("VoiceCallService", "Couldn't keep the voice chat up", e)
            keeper.lost(startGeneration)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // The chat ended or moved on while starting; stop only when no newer hold is still pending.
        if (!keeper.started(this, startGeneration) && !keeper.holding) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        keeper.stopped(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    internal companion object {
        const val ACTION_END = "dev.hermeskotlin.voice.END"
        const val EXTRA_GENERATION = "dev.hermeskotlin.voice.GENERATION"
    }
}

/**
 * [VoiceKeepAlive] on Android: holds [VoiceCallService] up for the voice chat. All on the main thread, as the
 * service's callbacks and the voice chat are.
 */
class VoiceCallKeeper(private val context: Context) : VoiceKeepAlive {

    private var onEnd: (() -> Unit)? = null
    private var onLost: (() -> Unit)? = null
    private var onAdmitted: (() -> Unit)? = null
    private var generation = 0L
    private var admittedGeneration = 0L
    /** True while a hidden background Talk hold requires an exact generation-tagged start, never wildcard 0. */
    private var requireExactGeneration = false
    private val _held = MutableStateFlow(false)
    /** A voice chat holds it. */
    private var wanted = false
        set(value) {
            field = value
            _held.value = value
        }

    /** A voice chat or a call is on, holding the microphone. */
    val holding: Boolean get() = wanted
    /** [holding], to follow. */
    val held: StateFlow<Boolean> = _held.asStateFlow()
    private var foreground: VoiceCallService? = null
    /** The generation of the service start still on its way; 0 when none is. */
    private var pendingStart = 0L

    /** A distinct view of the shared keeper; a retired wake can never release a replacement's hold. */
    inner class ScopedHold : VoiceKeepAlive {
        private var end: (() -> Unit)? = null
        private val ownsHold: Boolean get() = end != null && this@VoiceCallKeeper.onEnd === end
        val admitted: Boolean get() = ownsHold && foreground != null

        override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean {
            end = onEnd
            return this@VoiceCallKeeper.hold(onEnd, onLost)
        }

        override fun release() {
            val wasOwner = ownsHold
            end = null
            if (wasOwner) this@VoiceCallKeeper.release()
        }
    }

    override fun hold(onEnd: () -> Unit, onLost: () -> Unit): Boolean =
        holdInternal(onEnd = onEnd, onLost = onLost, onAdmitted = {}, exactGeneration = false)

    override fun holdWithAdmission(
        onEnd: () -> Unit,
        onLost: () -> Unit,
        onAdmitted: () -> Unit,
    ): Boolean = holdInternal(onEnd = onEnd, onLost = onLost, onAdmitted = onAdmitted, exactGeneration = true)

    /**
     * [exactGeneration]: a hidden hold queues its own tagged start, which alone admits it. Any other hold takes the
     * service already in the foreground or the start already on its way, and queues one only without them.
     */
    private fun holdInternal(
        onEnd: () -> Unit,
        onLost: () -> Unit,
        onAdmitted: () -> Unit,
        exactGeneration: Boolean,
    ): Boolean = try {
        val next = ++generation
        this.onEnd = onEnd
        this.onLost = onLost
        this.onAdmitted = onAdmitted
        this.requireExactGeneration = exactGeneration
        wanted = true
        if (exactGeneration || (foreground == null && pendingStart == 0L)) {
            val intent = Intent(context, VoiceCallService::class.java).putExtra(VoiceCallService.EXTRA_GENERATION, next)
            ContextCompat.startForegroundService(context, intent)
            pendingStart = next
        }
        true
    } catch (e: Exception) {
        Log.w("VoiceCallService", "Couldn't keep the voice chat up", e)
        generation++
        forget()
        false
    }

    override fun release() {
        generation++
        forget()
        // One still starting stops itself once it fulfills the foreground contract.
        if (foreground != null) {
            foreground = null
            // A start still on its way goes with the service being stopped: the next hold queues its own.
            pendingStart = 0L
            context.stopService(Intent(context, VoiceCallService::class.java))
        }
    }

    /**
     * [service] is in the foreground for [startGeneration] (0 when started without a generation tag for ordinary
     * foreground holds); false when the chat ended, was superseded, or a hidden admission hold receives an untagged
     * (`0L`) start so stale or untagged starts never admit a hidden turn.
     */
    internal fun started(service: VoiceCallService, startGeneration: Long = 0L): Boolean {
        val matches = matchesHold(startGeneration)
        if (startGeneration != 0L && startGeneration == pendingStart) pendingStart = 0L
        foreground = service.takeIf { wanted }
        if (!matches) return false
        if (admittedGeneration != generation) {
            admittedGeneration = generation
            val admitted = onAdmitted
            onAdmitted = null
            admitted?.invoke()
        }
        return true
    }

    internal fun stopped(service: VoiceCallService) {
        admittedGeneration = 0L
        // Destroyed while still held.
        if (foreground === service) dropHold()
    }

    /** The service couldn't go into the foreground for [failedGeneration]. Only ordinary holds accept 0. */
    internal fun lost(failedGeneration: Long = 0L) {
        val matches = matchesHold(failedGeneration)
        if (failedGeneration != 0L && failedGeneration == pendingStart) pendingStart = 0L
        if (!matches) return
        dropHold()
    }

    /** The hold is gone: the service couldn't go into the foreground after all, or was destroyed while still held. */
    private fun dropHold() {
        val lost = onLost
        generation++
        foreground = null
        pendingStart = 0L
        forget()
        lost?.invoke()
    }

    /** The notification's End. */
    fun end() {
        val end = onEnd
        if (end == null) release() else end()
    }

    private fun matchesHold(tag: Long): Boolean = wanted && when {
        // Its own start; or, for a hold that queued none, the start it found on its way.
        tag > 0L -> tag == generation || (!requireExactGeneration && tag == pendingStart)
        else -> tag == 0L && !requireExactGeneration
    }

    private fun forget() {
        wanted = false
        requireExactGeneration = false
        onEnd = null
        onLost = null
        onAdmitted = null
    }
}
