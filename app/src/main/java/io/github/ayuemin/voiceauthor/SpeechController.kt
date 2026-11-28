package io.github.ayuemin.voiceauthor

import android.content.Context
import java.io.File

enum class SpeechState { LOADING, RECORDING, STOPPED }
class SpeechController(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String, String, String?) -> Unit,
    private val onState: (SpeechState) -> Unit,
    private val onError: (String) -> Unit
) : AutoCloseable {
    var busy: Boolean = false
        private set
    fun startLocal(modelDirectory: File, detailed: Boolean, keepAudio: Boolean) { }
    fun startSystem(onDevice: Boolean, component: String? = null, language: String = "ru-RU") { }
    fun stop() { }
    override fun close() { }
}
