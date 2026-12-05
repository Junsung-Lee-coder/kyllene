package dev.hermeskotlin.ui.voice

import android.view.KeyEvent

internal fun isVoiceKey(keyCode: Int): Boolean = false

fun voiceKeyEvent(event: KeyEvent, press: (Boolean, Int, Long, Int) -> Boolean = VoiceButton::press): Boolean = false
