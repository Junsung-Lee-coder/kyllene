package dev.hermeskotlin.android.wear

import dev.hermeskotlin.android.pebble.PebbleOutbox
import dev.hermeskotlin.android.pebble.PebbleRequests
import dev.hermeskotlin.android.pebble.PebbleRinger
import dev.hermeskotlin.android.pebble.RoutingOutbox
import dev.hermeskotlin.core.wear.WatchOutbox
import dev.hermeskotlin.core.wear.WatchRelay
import dev.hermeskotlin.ui.voice.CatalogueWatchCallWords
import dev.hermeskotlin.core.voice.LatestVoiceReplies
import dev.hermeskotlin.ui.voice.WatchCalls
import dev.hermeskotlin.ui.calls.PhoneCallModel
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.core.qualifier.named
import org.koin.dsl.module
import dev.hermeskotlin.android.wake.PhoneWakeController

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
    // The phone's wake phrase, in the app only.
    single { PhoneWakeController(androidContext(), get(), get(), get()) }
    // The watch's live calls are kept with the phone's (LiveTranscripts).
    single { WatchCalls(get(), get(), get(), get(), get(), transcripts = get()) }
    single { WearRequests(get(), get()) }
    // A call for an answer picked up on the phone holds its chat as a call from the watch does.
    // Spelled out, for the live transcripts it keeps.
    viewModel { PhoneCallModel(get(), get(), get(), get(), get(), get(), get(), get(), get(), liveTranscripts = get(), latestVoiceReplies = get()) }
}
