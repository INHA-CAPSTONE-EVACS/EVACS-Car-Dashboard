package com.example.evasc.app

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * 음성 안내. Pleos TextToSpeech SDK가 "준비 중"이라 표준 android.speech.tts를 쓴다.
 * 읽는 문장은 Alert Worker가 만든 안내 문구를 그대로 사용한다 —
 * 클라이언트가 문장을 재조립하면 Worker 쪽 변경이 조용히 유실된다.
 */
class AlertSpeaker(context: Context) {

    private var engine: TextToSpeech? = null
    private var available = false
    var enabled: Boolean = true

    init {
        engine = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = engine?.setLanguage(Locale.KOREAN)
                available = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    fun speak(text: String) {
        if (!enabled || !available || text.isBlank()) return
        engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "evacs-alert")
    }

    fun stop() = run { engine?.stop(); Unit }

    fun shutdown() {
        engine?.stop()
        engine?.shutdown()
        engine = null
    }
}
