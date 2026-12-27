package com.alad.app.core.audio

import android.content.Context
import android.util.Log
import com.rikorose.deepfilternet.NativeDeepFilterNet
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Removes background noise with DeepFilterNet before the audio is sent to the model.
 * The capture is 16 kHz mono PCM16 and DeepFilterNet needs 48 kHz, so the audio is resampled.
 */
class SpeechDenoiser(context: Context) {

    // How strongly noise is removed (dB). Higher removes more, but may also remove whispers.
    private val strengthDb = 12f

    private var filter: NativeDeepFilterNet? = try {
        NativeDeepFilterNet(context.applicationContext).also { it.setAttenuationLimit(strengthDb) }
    } catch (e: Throwable) {
        Log.e("SpeechDenoiser", "Cannot load DeepFilterNet", e)
        null
    }

    private var frame: ByteBuffer? = null
    private val pending = ByteArrayOutputStream() // 48 kHz audio waiting for a full frame
    private var last = 0

    fun process(input: ByteArray, length: Int): ByteArray {
        val original = input.copyOf(length)
        val net = filter ?: return original
        return try {
            val size = net.frameLength.toInt() // bytes
            if (size <= 0) return original // model not ready yet
            val buffer = frame
                ?: ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN).also { frame = it }

            // 16 kHz -> 48 kHz
            val inSamples = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (inSamples.hasRemaining()) {
                val s = inSamples.get().toInt()
                for (k in 1..3) {
                    val v = last + (s - last) * k / 3
                    pending.write(v and 0xFF)
                    pending.write((v shr 8) and 0xFF)
                }
                last = s
            }

            val data = pending.toByteArray()
            val cleaned = ByteArrayOutputStream()
            var offset = 0
            while (data.size - offset >= size) {
                buffer.clear()
                buffer.put(data, offset, size)
                buffer.flip()
                net.processFrame(buffer)
                buffer.rewind()
                val out = ByteArray(size)
                buffer.get(out)
                cleaned.write(out)
                offset += size
            }
            pending.reset()
            pending.write(data, offset, data.size - offset)

            downsample(cleaned.toByteArray())
        } catch (e: Throwable) {
            Log.e("SpeechDenoiser", "Denoise failed, using original audio", e)
            pending.reset()
            original
        }
    }

    // 48 kHz -> 16 kHz (average of every 3 samples)
    private fun downsample(data: ByteArray): ByteArray {
        val src = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val count = src.remaining() / 3
        val out = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) {
            out.putShort(((src.get() + src.get() + src.get()) / 3).toShort())
        }
        return out.array()
    }

    fun release() {
        try { filter?.release() } catch (_: Throwable) {}
        filter = null
    }
}
