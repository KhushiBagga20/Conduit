package com.khushi.conduit.link

import android.util.Log
import com.khushi.conduit.core.link.LinkSigner
import com.khushi.conduit.core.link.PhoneHandshake
import com.khushi.conduit.core.protocol.ControlType
import com.khushi.conduit.core.protocol.DeviceInfo
import com.khushi.conduit.core.protocol.Envelope
import com.khushi.conduit.core.protocol.ErrorCode
import com.khushi.conduit.core.protocol.Frame
import com.khushi.conduit.core.protocol.FrameDecoder
import com.khushi.conduit.core.protocol.HandshakeIntent
import com.khushi.conduit.core.protocol.HandshakeMessage
import com.khushi.conduit.core.protocol.InputEvent
import com.khushi.conduit.core.protocol.LinkChannel
import com.khushi.conduit.core.protocol.LinkCrypto
import com.khushi.conduit.core.protocol.LinkSessionInfo
import com.khushi.conduit.core.protocol.ProtocolError
import com.khushi.conduit.core.protocol.Vibration
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/**
 * One connection from this phone to a Mac: the socket, the frames, the
 * handshake driven to ready, and sealed envelopes after it.
 *
 * [run] blocks its thread until the connection ends, so callers give it one.
 * The two hellos are plaintext; everything after is sealed, and a frame that
 * does not open ends the connection rather than being guessed at.
 *
 * Every write and every change to the handshake happens on one worker
 * thread. MEASURED: tapping Pair confirmed from the UI thread, and Android
 * ends an app that touches the network there (NetworkOnMainThreadException).
 * One thread also keeps the sealed frames' counters in the order they go out.
 */
class LinkConnection(
    signer: LinkSigner,
    device: DeviceInfo,
    intent: HandshakeIntent,
    expectedMacKey: ByteArray?,
    private val listener: Listener,
) {

    interface Listener {
        fun onPairingCode(code: String, mac: DeviceInfo) {}
        fun onReady(connection: LinkConnection, mac: DeviceInfo, macKey: ByteArray, session: LinkSessionInfo) {}
        fun onEnvelope(connection: LinkConnection, envelope: Envelope) {}
        fun onVibrate(vibration: Vibration) {}
        /** The Mac's screen (§7 `media`), on the connection's own thread. */
        fun onMedia(frame: Frame) {}
        fun onClosed(error: ProtocolError?) {}
    }

    private val handshake = PhoneHandshake(signer, device, intent, expectedMacKey)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "conduit-link-writer") }
    private val socket = Socket()
    private val decoder = FrameDecoder()
    private var output: OutputStream? = null
    private var sealer: LinkCrypto.Sealer? = null
    private var opener: LinkCrypto.Opener? = null
    /** Input frames waiting to go out, for the backpressure rule in §7. */
    private val queuedInput = AtomicInteger(0)
    /** Pieces of a file waiting to go out: a few, so a large file is never all in memory. */
    private val fileWindow = Semaphore(MAX_QUEUED_FILE_CHUNKS)
    @Volatile private var ready = false
    @Volatile private var closed = false
    private var closeError: ProtocolError? = null

    /** Connect and serve until the connection ends. */
    fun run(host: String, port: Int, connectTimeoutMs: Int = 4_000) {
        try {
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.tcpNoDelay = true
            // The handshake has a minute; after it, silence longer than three
            // missed heartbeats means the Mac has gone.
            socket.soTimeout = 60_000
            output = socket.getOutputStream()
            onWorker { perform(handshake.start()) }

            val input = socket.getInputStream()
            val buffer = ByteArray(64 * 1024)
            while (!closed) {
                val count = input.read(buffer)
                if (count < 0) break
                // Frames are decoded here, in order, and handled on the worker.
                for (frame in decoder.receive(buffer.copyOf(count))) {
                    onWorker { if (!closed) handle(frame) }
                }
            }
        } catch (error: IOException) {
            if (!closed) closeError = ProtocolError(ErrorCode.DEVICE_UNAVAILABLE, "The Mac could not be reached.")
            Log.i(TAG, "connection ended: ${error.javaClass.simpleName}")
        } catch (error: Exception) {
            if (!closed) closeError = ProtocolError(ErrorCode.INVALID_REQUEST, "The Mac sent something Conduit could not read.")
            Log.w(TAG, "connection failed", error)
        } finally {
            finish()
        }
    }

    /** Safe from any thread, including the UI's. */
    fun confirmPairing() = onWorker { perform(handshake.confirmPairing()) }

    fun rejectPairing() = onWorker { perform(handshake.rejectPairing()) }

    fun send(envelope: Envelope) = onWorker {
        if (ready) send(envelope.encode().encodeToByteArray(), LinkChannel.CONTROL, ControlType.ENVELOPE, sealed = true)
    }

    /**
     * Trackpad input (§7). Moves and scrolls are dropped while the writer is
     * behind — losing a move costs a pixel, while losing a button-up leaves
     * the Mac holding a stuck mouse button.
     */
    fun send(event: InputEvent) {
        val droppable = event is InputEvent.Move || event is InputEvent.Scroll
        if (droppable && queuedInput.get() >= MAX_QUEUED_INPUT) return
        queuedInput.incrementAndGet()
        try {
            worker.execute {
                queuedInput.decrementAndGet()
                if (ready) {
                    val frame = event.toFrame()
                    send(frame.payload, frame.channel, frame.type, sealed = true)
                }
            }
        } catch (_: RejectedExecutionException) {
            queuedInput.decrementAndGet()
        }
    }

    /** Ready, and not yet ended. */
    val isOpen: Boolean get() = ready && !closed

    /**
     * A piece of a file (§7). Blocks the caller while a few pieces are
     * already waiting, so reading the file never runs ahead of the network.
     * False once the connection has ended.
     */
    fun sendBlocking(frame: Frame): Boolean {
        if (closed) return false
        fileWindow.acquire()
        try {
            worker.execute {
                try {
                    if (ready) send(frame.payload, frame.channel, frame.type, sealed = true)
                } finally {
                    fileWindow.release()
                }
            }
        } catch (_: RejectedExecutionException) {
            fileWindow.release()
            return false
        }
        return !closed
    }

    private fun onWorker(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            // The connection has ended; there is nothing left to do.
        }
    }

    /** Heartbeat interval agreed at ready; reads give up after three missed. */
    fun useHeartbeat(seconds: Int) {
        runCatching { socket.soTimeout = seconds * 3_000 }
    }

    fun close(error: ProtocolError? = null) {
        if (closed) return
        closeError = closeError ?: error
        closed = true
        runCatching { socket.close() }
    }

    private fun handle(frame: Frame) {
        val payload = opener?.let {
            try {
                it.open(frame.payload, frame.channel.value, frame.type)
            } catch (_: Exception) {
                close(ProtocolError(ErrorCode.INTERNAL, "A message from the Mac could not be opened."))
                return
            }
        } ?: frame.payload

        when {
            frame.channel == LinkChannel.CONTROL && frame.type == ControlType.HANDSHAKE -> {
                if (ready) return close(ProtocolError(ErrorCode.INVALID_REQUEST, "The Mac tried to hand shake twice."))
                val message = runCatching { HandshakeMessage.decode(payload) }.getOrNull()
                    ?: return close(ProtocolError(ErrorCode.INVALID_REQUEST, "The Mac sent an unreadable handshake."))
                perform(handshake.receive(message, payload))
            }
            frame.channel == LinkChannel.HAPTIC -> {
                Vibration.from(Frame(frame.channel, frame.type, payload))?.let(listener::onVibrate)
            }
            frame.channel == LinkChannel.MEDIA -> {
                if (!ready) return close(ProtocolError(ErrorCode.NOT_PAIRED, "The Mac sent its screen before the handshake finished."))
                listener.onMedia(Frame(frame.channel, frame.type, payload))
            }
            frame.channel == LinkChannel.CONTROL && frame.type == ControlType.ENVELOPE -> {
                if (!ready) return close(ProtocolError(ErrorCode.NOT_PAIRED, "The Mac sent messages before the handshake finished."))
                val envelope = runCatching { Envelope.decode(payload.decodeToString()) }.getOrNull()
                    ?: return close(ProtocolError(ErrorCode.INVALID_REQUEST, "The Mac sent an unreadable message."))
                listener.onEnvelope(this, envelope)
            }
            // Other channels arrive with their features.
            else -> Unit
        }
    }

    private fun perform(actions: List<PhoneHandshake.Action>) {
        for (action in actions) {
            when (action) {
                is PhoneHandshake.Action.Send ->
                    send(action.payload, LinkChannel.CONTROL, ControlType.HANDSHAKE, action.sealed)
                is PhoneHandshake.Action.KeysEstablished -> {
                    // The phone seals with its own key and opens with the Mac's.
                    sealer = LinkCrypto.Sealer(action.keys.phoneToMac)
                    opener = LinkCrypto.Opener(action.keys.macToPhone)
                }
                is PhoneHandshake.Action.ConfirmPairing -> listener.onPairingCode(action.code, action.mac)
                is PhoneHandshake.Action.Ready -> {
                    ready = true
                    listener.onReady(this, action.mac, action.macIdentityKey, action.session)
                }
                is PhoneHandshake.Action.Fail -> close(action.error)
            }
        }
    }

    private fun send(payload: ByteArray, channel: LinkChannel, type: Int, sealed: Boolean) {
        if (closed) return
        val body = if (sealed) {
            sealer?.seal(payload, channel.value, type)
                ?: return close(ProtocolError(ErrorCode.INTERNAL, "Conduit tried to seal a message before the keys existed."))
        } else {
            payload
        }
        try {
            synchronized(socket) { output?.run { write(Frame(channel, type, body).encode()); flush() } }
        } catch (_: IOException) {
            close(ProtocolError(ErrorCode.DEVICE_UNAVAILABLE, "The Mac stopped answering."))
        }
    }

    private fun finish() {
        closed = true
        runCatching { socket.close() }
        worker.shutdown()
        listener.onClosed(closeError)
    }

    private companion object {
        const val TAG = "ConduitLink"
        const val MAX_QUEUED_INPUT = 16
        const val MAX_QUEUED_FILE_CHUNKS = 4
    }
}
