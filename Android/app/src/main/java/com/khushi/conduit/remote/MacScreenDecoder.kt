package com.khushi.conduit.remote

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.khushi.conduit.core.protocol.VideoConfig
import com.khushi.conduit.core.protocol.VideoFrame

/**
 * Decodes the Mac's screen into [surface] with the phone's hardware H.264
 * decoder, as pictures arrive.
 *
 * Nothing waits behind the decoder: what shows should be the Mac now, not a
 * second ago. If pictures pile up, they are dropped, and the decoder waits
 * for a whole one — asked for at once — since a picture that only says what
 * changed is garbage without the one before it.
 */
class MacScreenDecoder(private val surface: Surface, private val askForKeyframe: () -> Unit) {

    private val thread = HandlerThread("conduit-mac-screen").apply { start() }
    private val handler = Handler(thread.looper)

    // Touched only on [thread].
    private var codec: MediaCodec? = null
    private var config: VideoConfig? = null
    private val freeInputs = ArrayDeque<Int>()
    private val waiting = ArrayDeque<VideoFrame>()
    private var needsKeyframe = true
    private var released = false

    fun configure(config: VideoConfig) = handler.post {
        if (released) return@post
        val current = this.config
        if (current != null && current.width == config.width && current.height == config.height &&
            current.parameterSets.contentEquals(config.parameterSets)) return@post
        this.config = config
        start(config)
    }

    fun decode(frame: VideoFrame) = handler.post {
        if (released) return@post
        if (needsKeyframe && !frame.isKeyframe) return@post
        waiting.addLast(frame)
        if (waiting.size > MAX_WAITING) {
            // Behind: start again from the next whole picture.
            waiting.clear()
            needsKeyframe = true
            askForKeyframe()
            return@post
        }
        if (frame.isKeyframe) needsKeyframe = false
        feed()
    }

    fun release() = handler.post {
        released = true
        stopCodec()
        thread.quitSafely()
    }

    private fun start(config: VideoConfig) {
        stopCodec()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, config.width, config.height).apply {
            val (sps, pps) = config.spsAndPps()
            sps?.let { setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(it)) }
            pps?.let { setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(it)) }
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val made = try {
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        } catch (error: Exception) {
            Log.w(TAG, "no H.264 decoder", error)
            return
        }
        made.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                if (codec !== this@MacScreenDecoder.codec) return
                freeInputs.addLast(index)
                feed()
            }

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (codec !== this@MacScreenDecoder.codec) return
                // Shown the moment it is ready: no pacing to a clock, which
                // would only add delay to a live picture.
                runCatching { codec.releaseOutputBuffer(index, true) }
            }

            override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) {
                Log.w(TAG, "decoder failed; starting again", error)
                if (codec === this@MacScreenDecoder.codec) this@MacScreenDecoder.config?.let(::start)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
        }, handler)
        try {
            made.configure(format, surface, null, 0)
            made.start()
        } catch (error: Exception) {
            Log.w(TAG, "decoder wouldn't start", error)
            runCatching { made.release() }
            return
        }
        codec = made
        waiting.clear()
        needsKeyframe = true
        askForKeyframe()
    }

    private fun feed() {
        val codec = codec ?: return
        while (waiting.isNotEmpty() && freeInputs.isNotEmpty()) {
            val frame = waiting.removeFirst()
            val index = freeInputs.removeFirst()
            try {
                val buffer = codec.getInputBuffer(index) ?: continue
                buffer.clear()
                if (frame.data.size > buffer.capacity()) {
                    // Larger than the decoder takes: skip to a whole picture.
                    codec.queueInputBuffer(index, 0, 0, 0, 0)
                    needsKeyframe = true
                    askForKeyframe()
                    continue
                }
                buffer.put(frame.data)
                val flags = if (frame.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                codec.queueInputBuffer(index, 0, frame.data.size, frame.presentationMicros, flags)
            } catch (error: Exception) {
                Log.w(TAG, "couldn't hand a picture to the decoder", error)
            }
        }
    }

    private fun stopCodec() {
        codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        codec = null
        freeInputs.clear()
    }

    companion object {
        private const val TAG = "ConduitMacScreen"
        private const val MAX_WAITING = 4
    }
}
