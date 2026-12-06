package dev.hermeskotlin.ui.voice

import dev.hermeskotlin.core.settings.AppSettings
import dev.hermeskotlin.wearlink.WakeEndSilence
import dev.hermeskotlin.wearlink.WakePhrases
import dev.hermeskotlin.wearlink.WakeRecognizer
import dev.hermeskotlin.wearlink.WakeSessionEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The phone's wake phrase window ([PhoneWakeRunner]) with a fake recognizer on test time: one 5-second window
 * as a chat comes on screen, only with the microphone already allowed; it lives only while its condition holds; a
 * phrase heard has let go of the recognizer before anything starts, is checked again, and is claimed first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneWakeRunnerTest {

    private class Fake(private val script: suspend (onReady: () -> Unit, onText: (String) -> Unit) -> WakeSessionEnd) : WakeRecognizer {
        var sessions = 0
        var open = 0
        var cancelled = 0
        override suspend fun session(onReady: () -> Unit, onText: (String) -> Unit): WakeSessionEnd {
            sessions++
            open++
            try {
                return script(onReady, onText)
            } catch (e: CancellationException) {
                cancelled++
                throw e
            } finally {
                open--
            }
        }
    }

    private class Rig(
        val runner: PhoneWakeRunner,
        val recognizer: Fake,
        val visible: MutableStateFlow<Boolean>,
        val busy: MutableStateFlow<Boolean>,
        val settings: MutableStateFlow<AppSettings?>,
    ) {
        var claims = 0
        val wakes = mutableListOf<Int>()
        /** Recognizer sessions still open at each start. */
        val openAtWake = mutableListOf<Int>()
    }

    private fun TestScope.rig(
        script: suspend (() -> Unit, (String) -> Unit) -> WakeSessionEnd = { _, _ -> awaitCancellation() },
        allowed: Boolean = true,
        claim: Boolean = true,
        settings: AppSettings = AppSettings(phoneWake = true, wakePhrases = "헤르메스", wakeEndSilenceMs = 3_500),
    ): Rig {
        val fake = Fake(script)
        val prefs = MutableStateFlow<AppSettings?>(settings)
        val shown = MutableStateFlow(false)
        val busy = MutableStateFlow(false)
        lateinit var rig: Rig
        val runner = PhoneWakeRunner(
            recognizer = fake,
            settings = prefs,
            visible = shown,
            screenOn = MutableStateFlow(true),
            busy = busy,
            now = { testScheduler.currentTime },
            allowed = { allowed },
            chatInFront = { true },
            claim = { rig.claims++; claim },
            wake = { ms ->
                rig.wakes += ms
                rig.openAtWake += fake.open
                true
            },
        )
        rig = Rig(runner, fake, shown, busy, prefs)
        return rig
    }

    private fun TestScope.wait(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun aChatComingOnScreenListensOnceForFiveSecondsThenLetsGo() = runTest {
        val r = rig()
        r.runner.start(backgroundScope)
        wait(5_000) // past the cooldown since the phone's voices were last busy
        r.visible.value = true
        wait(1_000)
        assertEquals(1, r.recognizer.sessions)
        assertEquals(1, r.recognizer.open)
        wait(4_700)
        assertEquals(0, r.recognizer.open, "the window ended at five seconds and the recognizer let go")
        assertEquals(1, r.recognizer.cancelled)
        // Nothing more while the chat stays on screen: one window per showing.
        wait(60_000)
        assertEquals(1, r.recognizer.sessions)
        assertTrue(r.wakes.isEmpty())
        // Shown again: one more.
        r.visible.value = false
        wait(100)
        r.visible.value = true
        wait(1_000)
        assertEquals(2, r.recognizer.sessions)
    }

    @Test
    fun heardTheRecognizerLetsGoBeforeTheChatStartsOnceWithTheSetting() = runTest {
        val r = rig(script = { onReady, onText ->
            onReady()
            delay(1_000)
            onText("헤르메스 지금 몇 시야")
            awaitCancellation()
        })
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(3_000)
        assertEquals(listOf(3_500), r.wakes)
        assertEquals(listOf(0), r.openAtWake, "the recognizer still held the microphone when the chat started")
        assertEquals(1, r.claims)
        wait(60_000)
        assertEquals(1, r.wakes.size, "one utterance, one start")
    }

    @Test
    fun withoutTheMicrophoneAllowedItNeverListens() = runTest {
        val r = rig(allowed = false)
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(10_000)
        assertEquals(0, r.recognizer.sessions)
    }

    @Test
    fun aVoiceTakingTheMicrophoneDuringTheWindowCancelsItAndNothingStarts() = runTest {
        val r = rig(script = { onReady, onText ->
            onReady()
            delay(2_000)
            onText("헤르메스")
            awaitCancellation()
        })
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(1_000)
        assertEquals(1, r.recognizer.open)
        // The person taps the Voice button: the window goes at once, before the phrase would have been heard.
        r.busy.value = true
        runCurrent()
        assertEquals(0, r.recognizer.open)
        wait(5_000)
        assertTrue(r.wakes.isEmpty())
        assertEquals(0, r.claims)
    }

    @Test
    fun aLateReadingKeepsTheWindowShutAndCannotBeginOverAnOpenOne() = runTest {
        val fake = Fake { _, _ -> awaitCancellation() }
        val shown = MutableStateFlow(false)
        // Wired to the phone's voices as the app wires it (PhoneWakeController), not to a flow of the test's own.
        val runner = PhoneWakeRunner(
            recognizer = fake,
            settings = MutableStateFlow<AppSettings?>(AppSettings(phoneWake = true, wakePhrases = "헤르메스")),
            visible = shown,
            screenOn = MutableStateFlow(true),
            busy = VoiceMedia.busy,
            now = { testScheduler.currentTime },
            allowed = { true },
            chatInFront = { true },
            claim = { true },
            wake = { true },
            busyNow = VoiceMedia::busyNow,
        )
        assertFalse(VoiceMedia.busy.value, "another voice holds the media in this test process")
        runner.start(backgroundScope)
        wait(5_000)
        try {
            // A later final is being read aloud: a chat coming on screen opens no window over it.
            assertTrue(VoiceMedia.lateReading(true), "fixture: nothing else holds the media in this test process")
            shown.value = true
            wait(1_000)
            assertEquals(0, fake.sessions, "the wake phrase listened over a late reading")
            // The reading over and its cooldown past, a chat shown again listens. While it does it has the media: a
            // reading can't begin over it, and the recognizer isn't cut short by one.
            shown.value = false
            VoiceMedia.lateReading(false)
            wait(5_000)
            shown.value = true
            wait(1_000)
            assertEquals(1, fake.open)
            assertFalse(VoiceMedia.lateReading(true), "a late reading took the media the recognizer holds")
            runCurrent()
            assertEquals(1, fake.open)
            assertFalse(VoiceMedia.busy.value, "a reading that never began says it has the speaker")
        } finally {
            VoiceMedia.lateReading(false)
        }
    }

    @Test
    fun theRecognizerAndALateReadingTakeTheMediaOneAtATimeAndOnlyTheHolderGivesItBack() {
        assertFalse(VoiceMedia.busy.value, "another voice holds the media in this test process")
        try {
            assertTrue(VoiceMedia.wakeHolds(true))
            assertFalse(VoiceMedia.lateReading(true), "a reading took the media while the recognizer held it")
            assertFalse(VoiceMedia.lateReading(false), "a reading gave back what the recognizer holds")
            assertFalse(VoiceMedia.lateReading(true))
            assertTrue(VoiceMedia.wakeHolds(false))

            assertTrue(VoiceMedia.lateReading(true))
            assertTrue(VoiceMedia.busy.value)
            assertFalse(VoiceMedia.wakeHolds(true), "the recognizer took the media while a reading held it")
            assertFalse(VoiceMedia.wakeHolds(false), "the recognizer gave back what a reading holds")
            assertFalse(VoiceMedia.wakeHolds(true))
            assertTrue(VoiceMedia.lateReading(false))
            assertFalse(VoiceMedia.busy.value)

            // Given back, it is free for either again: nothing stays held.
            assertTrue(VoiceMedia.wakeHolds(true))
        } finally {
            VoiceMedia.wakeHolds(false)
            VoiceMedia.lateReading(false)
        }
    }

    @Test
    fun aLateReadingThatTakesTheMediaAfterTheWindowsChecksKeepsTheRecognizerShut() = runTest {
        val fake = Fake { _, _ -> awaitCancellation() }
        val shown = MutableStateFlow(false)
        var readingStarts = false
        // This runner watches a flow of the test's own that never says busy: only the claim itself can stop it.
        val runner = PhoneWakeRunner(
            recognizer = fake,
            settings = MutableStateFlow<AppSettings?>(AppSettings(phoneWake = true, wakePhrases = "헤르메스")),
            visible = shown,
            screenOn = MutableStateFlow(true),
            busy = MutableStateFlow(false),
            now = { testScheduler.currentTime },
            allowed = { true },
            // Asked once the busy checks have passed: the reading takes the media in exactly that gap.
            chatInFront = { if (readingStarts) VoiceMedia.lateReading(true); true },
            claim = { true },
            wake = { true },
        )
        runner.start(backgroundScope)
        wait(5_000)
        try {
            readingStarts = true
            shown.value = true
            wait(1_000)
            assertEquals(0, fake.sessions, "the recognizer opened over a reading that had taken the media")
        } finally {
            VoiceMedia.lateReading(false)
        }
    }

    @Test
    fun turnedOffOrClaimedByTheWatchFirstNothingStarts() = runTest {
        val off = rig()
        off.runner.start(backgroundScope)
        wait(5_000)
        off.visible.value = true
        wait(1_000)
        assertEquals(1, off.recognizer.open)
        off.settings.value = AppSettings(phoneWake = false)
        runCurrent()
        assertEquals(0, off.recognizer.open, "turned off, the window went at once")

        val watchFirst = rig(claim = false, script = { _, onText -> delay(500); onText("헤르메스"); awaitCancellation() })
        watchFirst.runner.start(backgroundScope)
        wait(5_000)
        watchFirst.visible.value = true
        wait(3_000)
        assertEquals(1, watchFirst.claims)
        assertTrue(watchFirst.wakes.isEmpty(), "the watch took this utterance")
    }

    @Test
    fun theVoiceWaitsForTheRecognizerToLetGo() = runTest {
        val r = rig(script = { _, _ -> awaitCancellation() })
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(1_000)
        // While the window listens, a start waits for the hand-off.
        var released = false
        val waiting = backgroundScope.launchWaiting { released = true }
        runCurrent()
        assertFalse(released, "a recording opened while the recognizer still held the microphone")
        r.visible.value = false
        runCurrent()
        assertTrue(released)
        waiting.cancel()
    }

    private fun kotlinx.coroutines.CoroutineScope.launchWaiting(then: () -> Unit) = launch {
        VoiceMedia.wakeReleased()
        then()
    }

    @Test
    fun withNoPhraseSetItNeverListens() = runTest {
        val r = rig(settings = AppSettings(phoneWake = true, wakePhrases = ""))
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(6_000)
        assertEquals(0, r.recognizer.sessions, "with no phrase set, the recognizer never opens")
        assertTrue(r.wakes.isEmpty())
    }

    @Test
    fun whatSettingsSavesIsWhatTheWindowAcceptsOnce() = runTest {
        // As the Settings view saves them: the phrases normalized, the quiet spell clamped to half seconds.
        val saved = AppSettings(phoneWake = true, wakePhrases = WakePhrases.normalize("  Nova   nova "), wakeEndSilenceMs = WakeEndSilence.clamp(2_300))
        val r = rig(settings = saved, script = { onReady, onText ->
            onReady()
            delay(500)
            onText("what time is it nova")
            delay(500)
            onText("Nova, what time is it")
            awaitCancellation()
        })
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(3_000)
        assertEquals(listOf(2_500), r.wakes, "the phrase at the start started one request with the saved quiet spell")
        assertEquals(1, r.claims)
        wait(60_000)
        assertEquals(1, r.wakes.size)
    }

    @Test
    fun withPhrasesSetButTheSwitchOffItNeverListens() = runTest {
        val r = rig(settings = AppSettings(phoneWake = false, watchWake = true, wakePhrases = "nova"))
        r.runner.start(backgroundScope)
        wait(5_000)
        r.visible.value = true
        wait(10_000)
        assertEquals(0, r.recognizer.sessions, "the watch's switch doesn't turn on the phone's")
        assertTrue(r.wakes.isEmpty())
    }
}
