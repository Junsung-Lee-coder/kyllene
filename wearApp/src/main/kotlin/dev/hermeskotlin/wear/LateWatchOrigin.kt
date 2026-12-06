package dev.hermeskotlin.wear

import dev.hermeskotlin.wearlink.LateWatchClip
import dev.hermeskotlin.wearlink.ReplyPhase
import dev.hermeskotlin.wearlink.WatchScope

/** In-memory audience of a Talk request; only its confirmed stored chat may read later results. */
internal class LateWatchOrigin(val node: String, val askId: String, val scope: WatchScope, val route: WatchAudioRoute) {
    fun matches(source: String, phone: String?, clip: LateWatchClip, chat: WatchChatChoice, turn: WatchTurn?): Boolean =
        adopted(source, phone, clip.askId, clip.scope, clip.chatId, chat, turn)

    fun adopted(source: String, phone: String?, request: String, owner: WatchScope, chatId: String,
                chat: WatchChatChoice, turn: WatchTurn?): Boolean =
        source == node && phone == node && request == askId && owner == scope && owner == chat.scope &&
            chatId == chat.id && turn?.askId == askId && turn.update.phase == ReplyPhase.Done &&
            turn.update.scope == scope && turn.update.chatId == chatId
}
