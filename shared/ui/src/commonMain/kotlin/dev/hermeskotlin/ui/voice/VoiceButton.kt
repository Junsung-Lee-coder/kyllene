package dev.hermeskotlin.ui.voice

/** What one press of the earphones' button does to Talk on the chat in front. */
enum class VoicePress {
    Start,
    Send,
    Record,
    Wait,
    None,
}

internal fun voicePress(chat: VoiceChatState, canStart: Boolean): VoicePress = VoicePress.None

object VoiceButton {
    fun bind(owner: Any, voice: VoiceController, canStart: () -> Boolean, start: () -> Unit) = Unit

    fun unbind(owner: Any) = Unit

    fun resumed(owner: Any, on: Boolean) = Unit

    fun press(down: Boolean, repeat: Int, downTime: Long, device: Int): Boolean = false

    internal fun reset() = Unit
}
