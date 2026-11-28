package io.github.ayuemin.voiceauthor

import java.io.File

data class DecodeEvent(val partial: String? = null, val finalText: String? = null)
class NativeDecoder(modelDirectory: File, words: Boolean = false) : AutoCloseable {
    fun accept(bytes: ByteArray, count: Int): DecodeEvent = DecodeEvent()
    fun finish(): String = ""
    override fun close() { }
}
