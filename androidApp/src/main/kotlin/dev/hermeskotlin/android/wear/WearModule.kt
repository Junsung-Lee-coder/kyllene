package dev.hermeskotlin.android.wear

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioManager
import androidx.core.content.ContextCompat
import dev.hermeskotlin.android.notify.VoiceCallKeeper
import dev.hermeskotlin.android.pebble.PebbleOutbox
import dev.hermeskotlin.android.pebble.PebbleRequests
import dev.hermeskotlin.android.pebble.PebbleRinger
import dev.hermeskotlin.android.pebble.RoutingOutbox
import dev.hermeskotlin.android.wake.PhoneWakeController
import dev.hermeskotlin.android.wake.PhoneWakeStandbyKeeper
import dev.hermeskotlin.core.voice.DeviceLock
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.BackgroundWakeVoiceKeepAlive
import dev.hermeskotlin.ui.voice.CatalogueWatchCallWords
import dev.hermeskotlin.core.voice.LatestVoiceReplies
import dev.hermeskotlin.ui.voice.PhoneBackgroundVoiceOwner
import dev.hermeskotlin.ui.voice.WatchCalls
import dev.hermeskotlin.ui.calls.PhoneCallModel
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.core.qualifier.named
import org.koin.dsl.module

/** Qualifier for the flavor-provided Wear OS [WatchOutbox] (`PhoneOutbox` in `full`, no-op in `foss`). */
val wearOsOutbox = named("wearOsOutbox")

/**
 * The watch companion's phone side: the relay to Hermes, its live calls, the Data Layer (in `full`) and the Pebble
 * link under them, and its request notifications.
 */
val wearModule = module {
    single { PebbleOutbox(androidContext(), get(), get(), get()) }
    single<WatchOutbox> { RoutingOutbox(get(wearOsOutbox), get()) }
    single { PebbleRequests(get(), get(), get(), get(), get()) }
    single { PebbleRinger(androidContext(), get(), get(), get(), get()) }
    single {
        WatchRelay(
            gateways = get(),
            auth = get(),
            profiles = get(),
            connection = get(),
            sessions = get(),
            audio = get(),
            host = get(),
            appScope = get(),
            outbox = get(),
            bots = get(),
            botChats = get(),
            settings = get(),
            words = CatalogueWatchCallWords,
            latestReplies = get<LatestVoiceReplies>(),
        )
    }
    single { PhoneWakeStandbyKeeper(androidContext()) }
    single {
        val standby = get<PhoneWakeStandbyKeeper>()
        val voiceKeeper = get<VoiceCallKeeper>().ScopedHold()
        BackgroundWakeVoiceKeepAlive(
            voiceKeepAlive = voiceKeeper,
            standbyArmed = standby.armed,
            voiceServiceAdmitted = { voiceKeeper.admitted },
            retainLive = standby::retainCall,
            releaseLive = standby::releaseCall,
        )
    }
    single {
        val ctx = androidContext()
        val standby = get<PhoneWakeStandbyKeeper>()
        PhoneBackgroundVoiceOwner(
            host = get(),
            gateways = get(),
            auth = get(),
            connection = get(),
            settings = get(),
            audio = get(),
            recorder = get(),
            player = get(),
            appScope = get(),
            keepAlive = get(),
            speechStreams = getOrNull(),
            deviceLock = getOrNull() ?: DeviceLock.None,
            liveCalls = getOrNull(),
            canRecord = {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
                    ctx.getSystemService(AudioManager::class.java)?.isMicrophoneMute != true
            },
            standbyArmed = standby.armed,
            latestVoiceReplies = get(),
        )
    }
    // The phone's wake phrase, foreground and optional on-device background standby.
    single {
        val owner = get<PhoneBackgroundVoiceOwner>()
        PhoneWakeController(
            context = androidContext(),
            settings = get(),
            visibility = get(),
            relay = get(),
            standby = get(),
            backgroundWake = owner::startWake,
            onStopBackgroundCapture = owner::onStandbyStopped,
        )
    }
    // The watch's live calls are kept with the phone's (LiveTranscripts).
    single { WatchCalls(get(), get(), get(), get(), get(), transcripts = get()) }
    single { WearRequests(get(), get()) }
    // A call for an answer picked up on the phone holds its chat as a call from the watch does.
    // Spelled out, for the live transcripts it keeps.
    viewModel { PhoneCallModel(get(), get(), get(), get(), get(), get(), get(), get(), get(), liveTranscripts = get(), latestVoiceReplies = get()) }
}
