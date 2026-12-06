package dev.hermeskotlin.core.voice

import dev.hermeskotlin.core.chat.ChatSession
import dev.hermeskotlin.core.gateway.GatewayUrl
import dev.hermeskotlin.core.network.ApiResult
import dev.hermeskotlin.wearlink.LateWatchClip
import dev.hermeskotlin.wearlink.WatchInput
import dev.hermeskotlin.wearlink.WatchScope
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Only while the person turned it on ([enabled]; off by default). Reads aloud, once each, the later finals of the chat
 * the latest input went to, when that input was a Talk request on the phone or paired watch:
 * a turn the gateway starts in that chat on its own (a background process or delegation finishing) and a scheduled
 * job's result the gateway writes into it as a note ([ChatSession.LaterTurn]). "Remind me in 15 minutes" is answered
 * "Set." (read by Talk), and "15 minutes have passed." is read when it lands in that chat. The voice panel may be
 * closed by then; the chat must still be on a live connection, and nothing survives the process.
 *
 * - One slot for the whole app: the chat of the latest input taken for sending, if that was a Talk request
 *   ([voiceInput], then [follow]). A Talk request in another chat moves the slot there. Text sent anywhere
 *   ([textInput]) empties it, at once, until the next voice request; so does another device's input in the slot's
 *   chat. A request's reply arriving late never arms it again ([Ticket]). Drafts, opening or reading a chat,
 *   reconnecting and the gateway's own events aren't input. No time limit.
 * - Only a later final told live by its own identity: never the history read on opening a chat, a turn resumed on
 *   attach, tool output, a partial reply, a plugin's card, another chat or account; each once.
 * - Text decides what starts automatically from then on, nothing else: a clip already sounding plays out, but no clip
 *   starts sounding after it, not even one whose voice was being fetched, or that the player was still getting ready
 *   or holding, as the text went ([SpeechPlayer.playIf]). Read aloud, by hand, is unaffected, as are voice chats and
 *   live calls.
 * - On the phone, through the Talk route ([SpeechPlayer.chainedChatAudio]: lost earphones stop it, never the
 *   speaker), only once no other voice has the media, and stopped when one takes it.
 */
@OptIn(ExperimentalAtomicApi::class, ExperimentalUuidApi::class)
class LatestVoiceReplies(
    private val audio: AudioApi,
    private val player: SpeechPlayer,
    private val appScope: CoroutineScope,
    /**
     * The person's opt-in (Settings › Voice › Read background results aloud, off by default): off, nothing is armed or
     * read, and a reading due or under way starts no further clip.
     */
    private val enabled: () -> Boolean,
    /** The gateway's verified account, or null when it can't say; a reply is read only on the one that asked. */
    private val account: suspend (GatewayUrl) -> String? = { null },
    /** How long a due reading waits for another voice to let go of the media. */
    private val busyWaitMs: Long = BUSY_WAIT_MS,
    /** What became of each later final, and of each armed slot that went off; for tests and diagnostics. */
    private val onOutcome: (Outcome) -> Unit = {},
    private val mediaBusy: StateFlow<Boolean> = MutableStateFlow(false),
    private val watchAccount: suspend (GatewayUrl) -> String? = account,
    /**
     * Takes the media for a later final read aloud on the phone (true, before its first clip is fetched) and gives it
     * back (false, once its last has ended or it stops). One claim shared with what listens for a wake phrase: refused
     * (false) while that has the media, and then nothing is read; held, that stays shut. [mediaBusy] must not count
     * this reading itself.
     */
    private val onReading: (Boolean) -> Boolean = { true },
) {
    /** How a later final, or the armed slot, ended. */
    enum class Outcome { Off, Silenced, NoWords, Busy, Phone, Watch, Refused }

    /** A voice request's place among the inputs taken for sending. */
    class Ticket internal constructor(internal val order: Long, internal val watchLink: Pair<String, String>? = null)

    internal class WatchTarget(
        val node: String,
        val askId: String,
        val scope: WatchScope,
        val account: String,
        val settingsRevision: Long,
        val current: suspend () -> Boolean,
        val stillEligible: () -> Boolean,
        val onRetire: () -> Unit,
        val immediateReady: suspend () -> Boolean,
        val send: suspend (LateWatchClip, ByteArray) -> Boolean,
    ) {
        private val retired = AtomicBoolean(false)
        private val armed = AtomicBoolean(false)
        fun retire() { if (retired.compareAndSet(false, true)) onRetire() }
        fun valid(): Boolean = !retired.load() && stillEligible()
        fun armOnce(): Boolean = valid() && armed.compareAndSet(false, true)
    }

    private class Armed(
        val chat: ChatSession,
        val gateway: GatewayUrl,
        val profile: String?,
        val ticket: Ticket,
        val account: String?,
        val watch: WatchTarget?,
        val storedId: String,
    ) {
        var listen: Job? = null
        val report = AtomicLong(0L)
        val offered = AtomicReference<Map<Pair<Long, Int>, LateWatchClip>>(emptyMap())
        val started = AtomicReference<Pair<Long, Int>?>(null)
    }

    private data class WatchClock(val link: String, val order: Long = 0, val askId: String? = null)
    /** What is kept of one stamped link: the node it was stamped for and the highest ordinal an Ask was taken at on it, 0 for none. */
    private data class LinkMark(val node: String, val taken: Long = 0)
    /** [links]: each stamped link's mark, oldest first, kept when the link retires; only the newest [KEPT_LINKS]. */
    private data class Inputs(val latest: Long = 0, val phone: Long = 0, val dispatch: Long = 0,
                              val watches: Map<String, WatchClock> = emptyMap(),
                              val links: Map<String, LinkMark> = emptyMap())

    /** One accepted ordinary Ask, distinct from permission to follow its later results. */
    internal class WatchDispatch(val node: String, val link: String, val order: Long, val askId: String, val serial: Long,
                                 val late: Ticket?)
    private val inputs = AtomicReference(Inputs())
    private val process = Uuid.random().toString()
    /** The one armed chat; null: nothing is read. */
    private val slot = MutableStateFlow<Armed?>(null)
    val watching = slot.map { it?.watch != null }

    /** Status advertises the Phone input revision and the observed lifetime of this paired node. */
    internal fun phoneEpoch(node: String): String {
        while (true) {
            val was = inputs.load()
            val held = was.watches[node]
            if (held != null) return "$process:${was.phone}:${held.link}"
            val clock = WatchClock(Uuid.random().toString())
            val watches = (was.watches + (node to clock)).entries.toList().takeLast(16).associate { it.toPair() }
            // Outlives the clock, so a frame stamped for this link can still be judged once it has retired.
            val links = (was.links + (clock.link to LinkMark(node))).entries.toList().takeLast(KEPT_LINKS).associate { it.toPair() }
            if (inputs.compareAndSet(was, was.copy(watches = watches, links = links))) return "$process:${was.phone}:${clock.link}"
        }
    }

    internal fun reachableWatches(nodes: Set<String>) {
        while (true) {
            val was = inputs.load()
            val kept = was.watches.filterKeys { it in nodes }
            if (kept.size == was.watches.size || inputs.compareAndSet(was, was.copy(watches = kept))) break
        }
        retireWatch { it.node !in nodes }
    }
    /** Later finals already read (or let go), so two copies of one chat never read one twice. Under [toldLock]. */
    private data class Told(val gateway: GatewayUrl, val profile: String?, val account: String?, val chat: String, val identity: String)
    private val told = ArrayDeque<Told>()
    private val toldLock = Mutex()
    /** One reading at a time. */
    private val reading = Mutex()

    /** The chat the slot holds, or null; for tests and diagnostics. */
    val armedChat: ChatSession? get() = slot.value?.chat

    /** A voice request is being sent: it's the latest input now. Its chat is armed by [follow]. */
    fun voiceInput(): Ticket = phoneInput(clearPhone = false)

    private fun phoneInput(clearPhone: Boolean): Ticket {
        while (true) {
            val was = inputs.load()
            val next = was.copy(latest = was.latest + 1, phone = was.phone + 1)
            if (inputs.compareAndSet(was, next)) {
                clearOlder(next.latest, clearPhone)
                return Ticket(next.latest)
            }
        }
    }

    /** A delayed upload must not rearm over a newer Watch input or a Phone input after its send snapshot. */
    internal fun watchInput(node: String, input: WatchInput, text: Boolean): Ticket? {
        if (input.order <= 0 || input.phoneEpoch.substringBefore(':') != process) return null
        while (true) {
            val was = inputs.load()
            val clock = was.watches[node] ?: return null
            if (input.phoneEpoch.substringAfterLast(':') != clock.link || input.order <= clock.order) return null
            val watches = was.watches + (node to clock.copy(order = input.order, askId = null))
            // Text is an immediate disarm even when the Watch hasn't yet heard of a Phone-side change.
            val current = text || input.phoneEpoch == "$process:${was.phone}:${clock.link}"
            val next = was.copy(latest = was.latest + if (current) 1 else 0, watches = watches)
            if (inputs.compareAndSet(was, next)) {
                if (!current) return null
                clearOlder(next.latest)
                return Ticket(next.latest, node to clock.link)
            }
        }
    }

    private fun clearOlder(order: Long, clearPhone: Boolean = true) {
        fun clears(entry: Armed) = entry.ticket.order < order && (clearPhone || entry.watch != null)
        val was = slot.getAndUpdate { it?.takeUnless(::clears) }
        if (was != null && clears(was)) unlisten(was)
    }

    /** Compare and consume against the current link's order before an incoming Ask can replace a turn. */
    internal fun takeWatchAsk(node: String, askId: String, input: WatchInput, text: Boolean): WatchDispatch? {
        // Older numbered peers bind ordinary transport to their original stamp; unnumbered legacy is handled by the relay.
        val dispatch = input.dispatchEpoch ?: input.phoneEpoch
        if (input.order <= 0 || dispatch.substringBefore(':') != process) return null
        while (true) {
            val was = inputs.load()
            val clock = was.watches[node] ?: return null
            if (dispatch.substringAfterLast(':') != clock.link || input.order < clock.order) return null
            // The preceding standalone text notice may already have consumed this ordinal, but not the Ask itself.
            if (input.order == clock.order && (!text || clock.askId != null)) return null
            val late = !text && input.phoneEpoch == "$process:${was.phone}:${clock.link}"
            val newInput = late || (text && input.order > clock.order)
            // A mark already dropped is not made again: nothing is said of that link's frames from then on.
            val mark = was.links[clock.link]
            val next = was.copy(latest = was.latest + if (newInput) 1 else 0, dispatch = was.dispatch + 1,
                watches = was.watches + (node to clock.copy(order = input.order, askId = askId)),
                links = if (mark == null) was.links else was.links + (clock.link to mark.copy(taken = maxOf(mark.taken, input.order))))
            if (!inputs.compareAndSet(was, next)) continue
            if (newInput) clearOlder(next.latest)
            return WatchDispatch(node, clock.link, input.order, askId, next.dispatch,
                if (late) Ticket(next.latest, node to clock.link) else null)
        }
    }

    /** A live turn may keep its ordinary reply across link loss, but a frame may not take over on a retired link. */
    internal fun currentWatchAsk(dispatch: WatchDispatch, requireLink: Boolean): Boolean {
        val now = inputs.load()
        if (now.dispatch != dispatch.serial) return false
        val clock = now.watches[dispatch.node]
        if (clock?.link != dispatch.link) return !requireLink
        return clock.order == dispatch.order && clock.askId == dispatch.askId
    }

    /**
     * The Ask [node]'s current link took at [order] or after it, if any: for an Ask taken here and then dropped before
     * it was sent on, whether the Watch has asked since, so that only that later Ask's own end is owed.
     */
    internal fun watchAskSince(node: String, order: Long): String? =
        inputs.load().watches[node]?.takeIf { it.order >= order }?.askId

    /**
     * Whether this process can show it never took the Ask [node] stamped [input], and that the Watch has asked nothing
     * since: it wrote that stamp itself, so no other process could take the frame; an Ask is only ever taken on the
     * link it is stamped for, and every Ask taken on that link, or on a link stamped for the node after it, came before
     * this one. Links stamped earlier say nothing here: the Watch's ordinals start again when it restarts. False for
     * whatever it can't show: another process's stamp, a link whose mark is gone or was another node's, or an Ask at
     * or below one taken, which may be that Ask's frame come again or one the Watch has asked past.
     */
    internal fun neverTookWatchAsk(node: String, input: WatchInput): Boolean {
        val dispatch = input.dispatchEpoch ?: input.phoneEpoch
        if (dispatch.substringBefore(':') != process) return false
        val link = dispatch.substringAfterLast(':')
        val since = inputs.load().links.entries.dropWhile { it.key != link }
        val own = since.firstOrNull()?.value ?: return false
        return own.node == node && since.none { it.value.node == node && it.value.taken >= input.order }
    }

    private fun unlisten(was: Armed) {
        was.watch?.retire()
        onOutcome(Outcome.Off)
        was.listen?.cancel()
    }

    internal fun retireWatch(matches: (WatchTarget) -> Boolean) {
        val entry = slot.value ?: return
        if (entry.watch?.let(matches) == true) off(entry)
    }

    /**
     * The Watch asks this for one clip as the last thing before it lets it sound. The answer is the last look at the
     * inputs and the slot, after every wait here, and a newer input changes those first: one taken before that look
     * refuses the clip. One taken after it finds the answer on its way and that clip about to sound or sounding; as
     * on the phone, it then stops the next clip, never that one.
     */
    internal suspend fun allowWatchStart(node: String, clip: LateWatchClip): Boolean {
        val entry = slot.value ?: return false
        val watch = entry.watch ?: return false
        if (watch.node != node || watch.askId != clip.askId || watch.scope != clip.scope || entry.storedId != clip.chatId ||
            clip.index !in 0 until clip.count || clip.count !in 1..LateWatchClip.MAX_CLIPS || clip.report <= 0
        ) return false
        if (!mayRead(entry)) return false
        // The phone published up to this clip; never grant the same or an earlier start again.
        if (entry.offered.load()[clip.report to clip.index] != clip) return false
        while (true) {
            val was = entry.started.load()
            if (was != null && (clip.report < was.first || clip.report == was.first && clip.index <= was.second)) return false
            if (!mayStart(entry)) return false
            if (entry.started.compareAndSet(was, clip.report to clip.index)) return mayStart(entry)
        }
    }

    /**
     * Text is being sent, anywhere: no reply to an earlier voice request starts being read automatically any more.
     * At once, before the text goes, and whether or not the gateway takes it.
     */
    fun textInput() = otherInput()

    /**
     * Another input this phone takes for sending that this reader doesn't follow (a watch's ask, a chained voice chat's
     * or a call's request): it's the latest now,
     * so, as with text, nothing earlier is read automatically any more.
     */
    fun otherInput() { phoneInput(clearPhone = true) }

    /** Whether [ticket]'s voice request is still the latest input taken for sending. */
    fun isLatest(ticket: Ticket): Boolean {
        val now = inputs.load()
        return now.latest == ticket.order && ticket.watchLink?.let { (node, link) -> now.watches[node]?.link == link } != false
    }

    /**
     * [chat] is where [ticket]'s voice request went: its later finals are read while that request is the latest input.
     * Told again once a new chat has its stored session; a request that isn't the latest any more changes nothing.
     */
    suspend fun follow(chat: ChatSession, gateway: GatewayUrl, profile: String?, ticket: Ticket) {
        val storedId = chat.state.value.storedSessionId ?: return
        if (!enabled() || !isLatest(ticket)) return
        val current = slot.value
        if (current != null && current.chat === chat && current.ticket === ticket) return
        val entry = Armed(chat, gateway, profile, ticket, accountOf(gateway), null, storedId)
        if (!isLatest(ticket) || !slot.compareAndSet(current, entry)) return
        // Text taken meanwhile: it's off again.
        if (!mayStart(entry)) {
            off(entry)
            return
        }
        current?.listen?.cancel()
        if (current != null && current.chat !== chat) onOutcome(Outcome.Off)
        // Subscribed before this returns: only what happens in the chat from now on.
        entry.listen = appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            chat.laterTurns.collect { turn ->
                if (slot.value !== entry || !isLatest(entry.ticket)) return@collect off(entry)
                when (turn) {
                    is ChatSession.LaterTurn.OtherInput -> off(entry)
                    is ChatSession.LaterTurn.Final -> if (tellOnce(entry, turn.identity)) {
                        appScope.launch { onOutcome(reading.withLock { read(entry, turn.body) }) }
                    }
                }
            }
        }
        if (slot.value !== entry) entry.listen?.cancel()
    }

    /**
     * Observe at the real prompt dispatch, not after the no-replay stream has already emitted.
     * Pending finals are transient and bounded; they neither arm the slot nor mark a final told before authorization.
     */
    internal fun followWatch(chat: ChatSession, gateway: GatewayUrl, profile: String?, ticket: Ticket,
                             watch: WatchTarget, submitted: Deferred<Boolean>) {
        if (!enabled() || !isLatest(ticket) || !watch.valid()) return
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val finals = Channel<ChatSession.LaterTurn.Final>(PENDING_WATCH_FINALS)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                chat.laterTurns.collect { turn ->
                    if (!isLatest(ticket) || turn is ChatSession.LaterTurn.OtherInput ||
                        turn is ChatSession.LaterTurn.Final &&
                        (turn.body.length > WATCH_FINAL_CHARS || !finals.trySend(turn).isSuccess)
                    ) {
                        // Never drain retained results over newer, unknown, or lost input.
                        watch.retire()
                        retireWatch { it === watch }
                        finals.cancel()
                    }
                }
            }
            var installed: Armed? = null
            try {
                if (!submitted.await() || !enabled() || !isLatest(ticket) || !watch.valid()) return@launch
                val storedId = chat.state.value.storedSessionId ?: return@launch
                val authorized = withTimeoutOrNull(WATCH_ACCOUNT_MS) {
                    watchAccountOf(gateway) == watch.account && watch.current()
                } == true
                val current = slot.value
                if (!authorized || current != null && current.ticket.order >= ticket.order ||
                    !enabled() || !isLatest(ticket) || !watch.armOnce()) return@launch
                val entry = Armed(chat, gateway, profile, ticket, watch.account, watch, storedId)
                entry.listen = currentCoroutineContext().job
                if (!slot.compareAndSet(current, entry)) return@launch
                installed = entry
                current?.let(::unlisten)
                if (!mayStart(entry)) return@launch
                for (turn in finals) {
                    if (!mayStart(entry)) break
                    if (tellOnce(entry, turn.identity)) {
                        appScope.launch { onOutcome(reading.withLock { read(entry, turn.body) }) }
                    }
                }
            } finally {
                watch.retire()
                collector.cancel()
                finals.cancel()
                installed?.takeIf { slot.value === it }?.let(::off)
            }
        }
    }

    private fun off(entry: Armed) {
        entry.watch?.retire()
        if (slot.compareAndSet(entry, null)) onOutcome(Outcome.Off)
        entry.listen?.cancel()
    }

    private suspend fun tellOnce(entry: Armed, identity: String): Boolean = toldLock.withLock {
        val final = Told(entry.gateway, entry.profile, entry.account, entry.storedId, identity)
        if (final in told) return@withLock false
        told.addLast(final)
        while (told.size > TOLD_KEPT) told.removeFirst()
        true
    }

    private suspend fun accountOf(gateway: GatewayUrl): String? =
        try { account(gateway) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    internal suspend fun watchAccountOf(gateway: GatewayUrl): String? = withTimeoutOrNull(WATCH_ACCOUNT_MS) {
        try { watchAccount(gateway) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    /**
     * Still turned on, the latest input's chat, on the account that asked. The account is asked first: text sent while
     * the gateway answers is seen by the checks after it. An account the gateway didn't name (as the request went or
     * now) is never the one that asked.
     */
    private suspend fun mayRead(entry: Armed): Boolean {
        val asked = entry.account ?: return false
        if (!mayStart(entry)) return false
        val watch = entry.watch
        if (watch == null) return accountOf(entry.gateway) == asked && mayStart(entry)
        if (!watch.current() || watchAccountOf(entry.gateway) != asked) {
            off(entry)
            return false
        }
        return mayStart(entry)
    }

    /** Still turned on and the latest input's chat, answered at once: asked by the player where a clip would start. */
    private fun mayStart(entry: Armed): Boolean = enabled() && slot.value === entry && isLatest(entry.ticket) && entry.watch?.valid() != false

    private suspend fun read(entry: Armed, body: String): Outcome {
        if (!mayRead(entry)) return Outcome.Silenced
        val text = speakableText(body).trim().takeIf(::hasWordsToSay) ?: return Outcome.NoWords
        val chunks = speechChunks(text, maxChars = CLIP_CHARS)
        val watch = entry.watch
        if (watch != null) return readWatch(entry, watch, chunks)
        // Only once no other phone voice has the media.
        if (withTimeoutOrNull(busyWaitMs) { mediaBusy.first { !it } } == null) return Outcome.Busy
        if (!mayRead(entry)) return Outcome.Silenced
        suspend fun clip(index: Int): SpokenAudio? {
            if (index >= chunks.size || !mayRead(entry)) return null
            val made = (audio.speak(entry.gateway, chunks[index], entry.profile) as? ApiResult.Success)?.value ?: return null
            // Text may have come while its voice was being made: nothing starts after it.
            return made.takeIf { mayRead(entry) }
        }
        return when {
            play(entry) { clip(it) } > 0 -> Outcome.Phone
            // Nothing started: text (or another account) came first.
            !mayRead(entry) -> Outcome.Silenced
            else -> Outcome.Refused
        }
    }

    private suspend fun readWatch(entry: Armed, watch: WatchTarget, chunks: List<String>): Outcome {
        if (chunks.size > LateWatchClip.MAX_CLIPS) return Outcome.Refused
        // The report can arrive while the originating turn is still making its ordinary reply.
        // Do not offer a clip until the reply (or its fallback) has been sent; no shared transport order is assumed.
        if (withTimeoutOrNull(busyWaitMs) { watch.immediateReady() } != true || !mayRead(entry)) return Outcome.Silenced
        val report = entry.report.incrementAndFetch()
        val lease = appScope.launch { audio.ttsLease(entry.gateway, true, entry.profile) }
        var sent = false
        try {
            for ((index, chunk) in chunks.withIndex()) {
                if (!mayRead(entry)) break
                val made = (audio.speak(entry.gateway, chunk, entry.profile) as? ApiResult.Success)?.value ?: break
                if (!mayRead(entry)) break
                val clip = LateWatchClip(watch.askId, watch.scope, entry.storedId, report, index, chunks.size, made.mimeType)
                val offered = entry.offered.load().filterKeys { it.first > report - 8 }
                entry.offered.store(offered + ((report to index) to clip))
                if (!watch.send(clip, made.bytes)) break
                sent = true
            }
        } finally {
            appScope.launch {
                lease.join()
                audio.ttsLease(entry.gateway, false, entry.profile)
            }
        }
        return if (sent) Outcome.Watch else if (!mayRead(entry)) Outcome.Silenced else Outcome.Refused
    }

    /** Plays clips from [next] until it has none, or one may no longer start; how many it played. */
    private suspend fun play(entry: Armed, next: suspend (index: Int) -> SpokenAudio?): Int {
        if (mediaBusy.value) return 0
        // One claim, taken or refused at once, before anything is fetched; given back on every way out.
        if (!onReading(true)) return 0
        return try { playClips(entry, next) } finally { onReading(false) }
    }

    private suspend fun playClips(entry: Armed, next: suspend (index: Int) -> SpokenAudio?): Int {
        var played = 0
        coroutineScope {
            val lost = AtomicBoolean(false)
            val job = launch(start = CoroutineStart.LAZY) {
                var index = 0
                while (true) {
                    val clip = next(index++) ?: break
                    // A clip the player can't play ends this reading, never the app. Nor does one start once text
                    // came: the player asks where it would first sound.
                    val started = try {
                        player.playIf(clip) { !lost.load() && !mediaBusy.value && mayStart(entry) }
                    } catch (e: CancellationException) { throw e } catch (_: Exception) { break }
                    if (!started) break
                    played++
                }
            }
            // Pin the Talk route before any clip starts. Losing it cannot fall back to the speaker.
            val close = player.chainedChatAudio(false) {
                lost.store(true)
                job.cancel()
            }
            try {
                val taken = launch(start = CoroutineStart.UNDISPATCHED) { mediaBusy.first { it }; job.cancel() }
                try { job.join() } finally { taken.cancel() }
            } finally {
                close()
            }
        }
        return played
    }

    companion object {
        const val BUSY_WAIT_MS = 10 * 60_000L
        private const val CLIP_CHARS = 400
        private const val TOLD_KEPT = 64
        private const val WATCH_ACCOUNT_MS = 2_500L
        private const val PENDING_WATCH_FINALS = 16
        private const val WATCH_FINAL_CHARS = 64_000
        private const val KEPT_LINKS = 16
    }
}
