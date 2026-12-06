package dev.hermeskotlin.ui.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/*
 * What the phone's wake phrase needs from the voice screens. The listening itself is the app's
 * (Android's recognizer, PhoneWakeController).
 */

/** Voice phases that leave the microphone and the speaker free: no chat, or Talk waiting at Ready. */
internal val IDLE_PHASES = setOf(VoicePhase.Off, VoicePhase.Ready)

/**
 * Whether any voice on the phone has the microphone or the speaker: chats, dictation, Read aloud and a later final being
 * read alike.
 */
object VoiceMedia {
    private val owners = MutableStateFlow<Set<Any>>(emptySet())
    private val _busy = MutableStateFlow(false)
    private val probes = MutableStateFlow<Map<Any, () -> Boolean>>(emptyMap())
    /** The one reading of later finals aloud ([lateReading]), among [owners]. */
    private val lateReader = Any()
    private val _busyForLateReading = MutableStateFlow(false)
    /** The wake phrase's recognizer ([wakeHolds]). */
    private val wakeListener = Any()

    /**
     * The one claim shared by the two that start unasked, the wake phrase's recognizer and a late reading: [wakeListener],
     * [lateReader], or null. Taken by compare-and-set where each starts, so never by both, and given back only by the
     * one that took it.
     */
    private val unasked = MutableStateFlow<Any?>(null)

    private fun claim(owner: Any, on: Boolean): Boolean =
        if (on) unasked.compareAndSet(null, owner) else unasked.compareAndSet(owner, null)

    /** True while one does: the wake phrase doesn't listen then. Told as each changes: for watching, not for a check. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Whether one does right now, asked of each: for the check just before the wake phrase starts anything. */
    fun busyNow(): Boolean = probes.value.values.any { it() } || lateReader in owners.value

    internal fun report(owner: Any, busy: Boolean) {
        owners.update { if (busy) it + owner else it - owner }
        refresh()
    }

    /** Told again until it's how things stand: a late reading says so from another thread than the screens do. */
    private fun refresh() {
        while (true) {
            val voices = owners.value
            val wake = wakeListening.value
            _busy.value = voices.isNotEmpty()
            _busyForLateReading.value = wake || voices.any { it !== lateReader }
            if (owners.value == voices && wakeListening.value == wake) return
        }
    }

    /**
     * What a reading of a later final waits for, and stops for: another voice with the microphone or the speaker, or
     * the wake phrase's recognizer with the microphone ([wakeHolds]). Never the reading itself.
     */
    val busyForLateReading: StateFlow<Boolean> = _busyForLateReading.asStateFlow()

    /**
     * A reading of a later final takes the media ([on], before anything of it is fetched) or gives it back. Taking it is
     * the one claim it shares with the wake phrase's recognizer ([wakeHolds]): false, and nothing is taken, while that
     * listens; nothing may be read then. Held, it has the speaker as any voice has ([busy], [busyNow]), so the wake
     * phrase neither listens over it nor right after it, and starts nothing over it. Giving back is false when it
     * holds nothing.
     */
    fun lateReading(on: Boolean): Boolean {
        if (!claim(lateReader, on)) return false
        report(lateReader, on)
        return true
    }

    internal fun probe(owner: Any, busy: (() -> Boolean)?) {
        probes.update { if (busy == null) it - owner else it + (owner to busy) }
    }

    private val wakeListening = MutableStateFlow(false)

    /**
     * The wake phrase's recognizer takes the microphone ([on], from before it listens) or has let go. Taking it is the
     * one claim it shares with a late reading ([lateReading]): false, and nothing is held, while one reads; the
     * recognizer must not open then. Letting go is false when it holds nothing.
     */
    fun wakeHolds(on: Boolean): Boolean {
        if (!claim(wakeListener, on)) return false
        wakeListening.value = on
        refresh()
        return true
    }

    /**
     * Waits until the wake phrase's recognizer has let go of the microphone, so a Talk recording or a live call
     * never opens it while the recognizer still has it. Bounded: a recognizer that never says so holds nothing up past
     * [WAKE_RELEASE_MS].
     */
    suspend fun wakeReleased() {
        withTimeoutOrNull(WAKE_RELEASE_MS) { wakeListening.first { !it } }
    }

    private const val WAKE_RELEASE_MS = 2_000L
}

/**
 * The chat on screen that takes the phone's wake phrase. The chat screen binds itself while it shows ([bind]) and says
 * when it's resumed ([resumed]); only a resumed chat takes the phrase. Main thread only.
 */
object WakeTarget {
    private class Target(val owner: Any, val voice: VoiceController, val start: (Int) -> Unit)

    private val targets = MutableStateFlow<List<Target>>(emptyList())
    private val resumed = MutableStateFlow<List<Any>>(emptyList())

    /** [voice] is the chat's on screen; [start] starts its voice for the wake phrase, its first recording ending on the given quiet spell. */
    fun bind(owner: Any, voice: VoiceController, start: (Int) -> Unit) {
        targets.value = targets.value.filterNot { it.owner === owner } + Target(owner, voice, start)
    }

    fun unbind(owner: Any) {
        targets.value = targets.value.filterNot { it.owner === owner }
    }

    /** [owner]'s chat screen was resumed ([on]) or paused. */
    fun resumed(owner: Any, on: Boolean) {
        resumed.value = resumed.value.filterNot { it === owner } + listOfNotNull(owner.takeIf { on })
    }

    private fun inFront(target: Target) = resumed.value.any { it === target.owner }

    /** Whether a chat is in front to take a wake phrase. */
    val canWake: Boolean get() = targets.value.lastOrNull()?.let(::inFront) == true

    /**
     * The wake phrase was heard with a chat in front. No voice on: start it, as its Voice button does; Talk at Ready:
     * record the next request. That recording ends on [endMs] of quiet. False when there's no chat in front to take it,
     * or a voice is busy (the wake phrase doesn't listen then anyway).
     */
    fun wake(endMs: Int): Boolean {
        val target = targets.value.lastOrNull()?.takeIf(::inFront) ?: return false
        // Any voice with the microphone or the speaker, the composer's dictation too (the chat's phase stays Off then):
        // the wake phrase starts nothing over it.
        if (VoiceMedia.busyNow()) return false
        return when (target.voice.chat.value.phase) {
            VoicePhase.Off -> { target.start(endMs); true }
            VoicePhase.Ready -> target.voice.wakeTalk(endMs)
            else -> false
        }
    }

    /** For tests: forgets every binding. */
    internal fun reset() {
        targets.value = emptyList()
        resumed.value = emptyList()
    }
}
