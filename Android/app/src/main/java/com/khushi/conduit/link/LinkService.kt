package com.khushi.conduit.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.PersistableBundle
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.util.Log
import android.widget.Toast
import com.khushi.conduit.MainActivity
import com.khushi.conduit.R
import com.khushi.conduit.core.link.HotspotRequestGate
import com.khushi.conduit.core.link.LinkSharing
import com.khushi.conduit.core.protocol.ActionName
import com.khushi.conduit.core.protocol.DeviceInfo
import com.khushi.conduit.core.protocol.DeviceSnapshot
import com.khushi.conduit.core.protocol.Envelope
import com.khushi.conduit.core.protocol.EnvelopeKind
import com.khushi.conduit.core.protocol.ErrorCode
import com.khushi.conduit.core.protocol.EventName
import com.khushi.conduit.core.protocol.Frame
import com.khushi.conduit.core.protocol.HandshakeIntent
import com.khushi.conduit.core.protocol.InputEvent
import com.khushi.conduit.core.protocol.LinkSessionInfo
import com.khushi.conduit.core.protocol.Outcome
import com.khushi.conduit.core.protocol.PhoneNotification
import com.khushi.conduit.core.protocol.ProtocolError
import com.khushi.conduit.core.protocol.Vibration
import com.khushi.conduit.notifications.NotificationRelay
import com.khushi.conduit.system.SystemScreen
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Keeps this phone linked to the Macs it paired with, and runs pairing when
 * the person adds one.
 *
 * A foreground service, so the link does not depend on a visible screen: the
 * phone dials the Mac — it is the one that roams — trying the address the Mac
 * last told it over adb, what Bonjour finds, and where it was reached before,
 * with backoff when nothing answers.
 */
class LinkService : Service() {

    /** Shows the Mac's screen: pictures as they arrive, and the end of it. */
    interface MacScreenListener {
        /** On the connection's thread; hand it on quickly. */
        fun onMedia(frame: Frame)
        fun onStopped(reason: String)
    }

    private lateinit var macs: LinkedMacs
    private lateinit var discovery: MacDiscovery
    private lateinit var beacon: HotspotBeacon
    private lateinit var files: FileSender
    private val hotspotGate = HotspotRequestGate()
    private var worker: Thread? = null
    @Volatile private var running = false
    private val wake = Object()

    @Volatile private var connection: LinkConnection? = null
    @Volatile private var pendingPair: LinkHub.FoundMac? = null
    private var heartbeat: ScheduledExecutorService? = null
    @Volatile private var statusText = "Looking for your Mac"

    private val main = Handler(Looper.getMainLooper())
    /**
     * Something the person asked to send while no Mac was linked yet — a
     * link or the clipboard. In memory only, and only briefly.
     */
    private val queued = AtomicReference<((LinkConnection, String) -> Unit)?>(null)
    /** Commands sent to the Mac and not answered yet, by request ID. */
    private val awaiting = ConcurrentHashMap<String, (Outcome?) -> Unit>()
    /** Looks for Wireless debugging's port, which can take a second or two. */
    private val adbLookup = Executors.newSingleThreadExecutor { Thread(it, "conduit-adb-where") }
    /** Whoever is showing the Mac's screen right now. */
    @Volatile private var screenListener: MacScreenListener? = null
    /** The same, for answers whose payload matters. */
    private val awaitingPayload = ConcurrentHashMap<String, (Outcome?, JsonObject?) -> Unit>()
    /** The latest volume or brightness asked for while dragging, sent at most every [LEVEL_MILLIS]. */
    private val pendingLevels = ConcurrentHashMap<String, JsonObject>()
    private val linkNotifications = AtomicInteger(0)

    /** A new epoch each time this process starts, as the spec asks for events. */
    private val epoch = UUID.randomUUID().toString()
    private val seq = AtomicLong(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        macs = LinkedMacs(this)
        discovery = MacDiscovery(this) { publishFound() }
        beacon = HotspotBeacon(this, ::hotspotRequested)
        files = FileSender(this, ::askAndWait,
            tell = { link, action, payload -> ask(link, action, payload) {} },
            progress = ::filesProgress)
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Conduit Link", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows while this phone is linked to a Mac, or looking for one."
            },
        )
        notifications.createNotificationChannel(
            NotificationChannel(HOTSPOT_CHANNEL, "Hotspot requests", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "When your linked Mac is offline and asks for this phone's hotspot."
            },
        )
        notifications.createNotificationChannel(
            NotificationChannel(LINKS_CHANNEL, "Links from your Mac", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Links your Mac sends to this phone. Tap one to open it."
            },
        )
        notifications.createNotificationChannel(
            NotificationChannel(FILES_CHANNEL, "Files to your Mac", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress while this phone sends files to your Mac."
            },
        )
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification(statusText),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            // Conduit for Mac, over adb: keep the link up — but only for a
            // phone that has a Mac to link to.
            ACTION_KICK -> if (macs.all().isEmpty() && !LinkHub.state.value.adding) {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAIR -> {
                val hosts = intent.getStringArrayListExtra(EXTRA_HOSTS).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, 0)
                if (hosts.isNotEmpty() && port > 0) {
                    pendingPair = LinkHub.FoundMac(intent.getStringExtra(EXTRA_ID), intent.getStringExtra(EXTRA_NAME) ?: "Mac", hosts, port)
                    connection?.close()
                }
            }
            ACTION_SEND_LINK -> intent.getStringExtra(EXTRA_URL)?.let { url ->
                sendWhenLinked { link, mac -> sendLink(link, url, mac) }
            }
            ACTION_SEND_CLIPBOARD -> intent.getStringExtra(EXTRA_TEXT)?.let { text ->
                val sensitive = intent.getBooleanExtra(EXTRA_SENSITIVE, false)
                sendWhenLinked { link, mac -> sendClipboard(link, text, sensitive, mac) }
            }
            // The files come as the intent's clip, which carries the right to
            // read them over from the screen that picked them.
            ACTION_SEND_FILES -> intent.clipData?.let { clip ->
                val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                if (uris.isNotEmpty()) sendWhenLinked { link, mac -> files.send(link, mac, uris) }
            }
            ACTION_CANCEL_FILES -> files.cancel()
        }

        discovery.start()
        publishLinked()
        updateBeacon()
        if (worker == null) {
            running = true
            worker = Thread(::loop, "conduit-link").also { it.start() }
        }
        wakeUp()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        queued.set(null)
        beacon.stop()
        files.shutdown()
        adbLookup.shutdown()
        connection?.close()
        stopHeartbeat()
        discovery.stop()
        wakeUp()
        instance = null
        LinkHub.update { it.copy(status = LinkHub.Status.Off, connectedId = null, pairing = null) }
        super.onDestroy()
    }

    // The loop

    private fun loop() {
        var misses = 0
        while (running) {
            val pair = pendingPair
            if (pair != null) {
                pendingPair = null
                LinkHub.update { it.copy(status = LinkHub.Status.Connecting(pair.name)) }
                if (!pair.hosts.any { host -> running && dial(host, pair.port, HandshakeIntent.PAIR, pair.name, null) }) {
                    LinkHub.update { it.copy(status = LinkHub.Status.Failed("Couldn't reach ${pair.name}."), pairing = null) }
                }
                continue
            }

            val linked = macs.all()
            if (linked.isEmpty() && !LinkHub.state.value.adding) {
                stopSelf()
                return
            }

            var reached = false
            for (mac in linked) {
                if (!running || pendingPair != null) break
                LinkHub.update { it.copy(status = LinkHub.Status.Looking) }
                for ((host, port) in candidates(mac)) {
                    if (!running || pendingPair != null) break
                    if (dial(host, port, HandshakeIntent.CONNECT, mac.name, mac)) reached = true
                }
            }
            misses = if (reached) 0 else misses + 1
            if (running && pendingPair == null) {
                LinkHub.update { state ->
                    state.copy(status = if (linked.isEmpty()) LinkHub.Status.Off else LinkHub.Status.Looking)
                }
                notify(if (linked.isEmpty()) "Ready to add a Mac" else "Looking for ${linked.first().name}")
                sleep(backoffMillis(misses))
            }
        }
    }

    /**
     * Where to try a paired Mac: what it told us over adb, then Bonjour, then
     * where it was before — and its Tailscale address, which works from any
     * network. That one goes first while Tailscale runs on this phone: it
     * always answers there, and a dead Wi-Fi address costs seconds each.
     */
    private fun candidates(mac: LinkedMac): List<Pair<String, Int>> {
        val hinted = MacHint.latest(this)?.takeIf { it.id == mac.id }?.let { hint -> hint.hosts.map { it to hint.port } }.orEmpty()
        val nearby = discovery.results.filter { it.id == mac.id }.flatMap { found -> found.hosts.map { it to found.port } }
        val before = if (mac.port > 0) mac.addresses.map { it to mac.port } else emptyList()
        val anywhere = if (mac.port > 0) mac.anywhere.map { it to mac.port } else emptyList()
        val local = hinted + nearby + before
        return (if (onTailnet()) anywhere + local else local + anywhere).distinct()
    }

    /** Whether Tailscale is running on this phone: it has an address of its own on the tailnet. */
    private fun onTailnet(): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().any { network ->
            network.isUp && network.inetAddresses.toList().any { LinkHub.isTailnet(it.hostAddress) }
        }
    }.getOrDefault(false)

    /** Connect and serve until the connection ends. True if it got as far as ready. */
    private fun dial(host: String, port: Int, intent: HandshakeIntent, name: String, known: LinkedMac?): Boolean {
        var reachedReady = false
        val link = LinkConnection(
            signer = KeystoreSigner.get(),
            device = DeviceSnapshots.device(this, KeystoreSigner.get().deviceId),
            intent = intent,
            expectedMacKey = known?.identityKeyBytes,
            listener = object : LinkConnection.Listener {
                override fun onPairingCode(code: String, mac: DeviceInfo) {
                    LinkHub.update { it.copy(pairing = LinkHub.PairingPrompt(code, mac.name)) }
                }

                override fun onReady(connection: LinkConnection, mac: DeviceInfo, macKey: ByteArray, session: LinkSessionInfo) {
                    reachedReady = true
                    if (intent == HandshakeIntent.PAIR) {
                        macs.remember(LinkedMac(mac.id, mac.name, Base64.getEncoder().encodeToString(macKey),
                            System.currentTimeMillis(), listOf(host), port))
                    } else {
                        macs.reached(mac.id, host, port)
                    }
                    publishLinked()
                    LinkHub.update {
                        it.copy(status = LinkHub.Status.Connected(mac.name), connectedId = mac.id, pairing = null,
                            adding = false, connectedHost = host)
                    }
                    notify("Linked to ${mac.name}")
                    connection.useHeartbeat(session.heartbeatSeconds)
                    startHeartbeat(connection, session.heartbeatSeconds)
                    sendSnapshot(connection)
                    Log.i(TAG, "linked")
                    queued.getAndSet(null)?.let { send ->
                        main.removeCallbacks(giveUpOnQueued)
                        send(connection, mac.name)
                    }
                }

                override fun onEnvelope(connection: LinkConnection, envelope: Envelope) = handle(connection, envelope)

                override fun onVibrate(vibration: Vibration) = buzz(vibration)

                override fun onMedia(frame: Frame) {
                    screenListener?.onMedia(frame)
                }

                override fun onClosed(error: ProtocolError?) {
                    stopHeartbeat()
                    screenListener?.onStopped("The connection to your Mac was lost.")
                    LinkHub.update { state ->
                        state.copy(
                            connectedId = null,
                            pairing = null,
                            macLevels = null,
                            connectedHost = null,
                            status = if (error != null && intent == HandshakeIntent.PAIR) {
                                LinkHub.Status.Failed(error.message)
                            } else {
                                state.status
                            },
                        )
                    }
                }
            },
        )
        connection = link
        link.run(host, port)
        connection = null
        return reachedReady
    }

    // Messages

    private fun handle(connection: LinkConnection, envelope: Envelope) {
        when (val kind = envelope.kind) {
            is EnvelopeKind.Command -> when (kind.action) {
                ActionName.SESSION_PING -> connection.send(Envelope(EnvelopeKind.Response(kind.requestId, Outcome.Success), envelope.payload))
                ActionName.STATE_SYNC -> sendSnapshot(connection)
                ActionName.LINK_SEND -> linkFromMac(connection, kind.requestId, envelope)
                ActionName.CLIPBOARD_SET -> clipboardFromMac(connection, kind.requestId, envelope)
                ActionName.NOTIFICATION_SYNC -> connection.send(
                    if (NotificationRelay.isListening(this)) {
                        Envelope(
                            EnvelopeKind.Response(kind.requestId, Outcome.Success),
                            buildJsonObject {
                                put("notifications", Json.encodeToJsonElement(
                                    ListSerializer(PhoneNotification.serializer()), NotificationRelay.showing()))
                            },
                        )
                    } else {
                        Envelope(EnvelopeKind.Response(kind.requestId, Outcome.Failure(ProtocolError(
                            ErrorCode.REQUIRES_SETUP,
                            "Conduit isn't allowed to see this phone's notifications. On the phone: Conduit → " +
                                "Settings → Notifications → Allow notification access.",
                        ))))
                    },
                )
                ActionName.NOTIFICATION_DISMISS -> notificationAction(connection, kind.requestId, envelope, open = false)
                    .also { Log.i(TAG, "the Mac dismissed a notification") }
                ActionName.NOTIFICATION_OPEN -> notificationAction(connection, kind.requestId, envelope, open = true)
                ActionName.ADB_WHERE -> answerAdbWhere(connection, kind.requestId)
                ActionName.LINK_HOSTS -> {
                    val hosts = (envelope.payload?.get("hosts") as? JsonArray)
                        ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                        ?.filter(LinkHub::isTailnet).orEmpty()
                    val port = (envelope.payload?.get("port") as? JsonPrimitive)?.intOrNull ?: 0
                    LinkHub.state.value.connectedId?.let { id ->
                        if (hosts.isNotEmpty() && port > 0) {
                            macs.reachableAnywhere(id, hosts, port)
                            Log.i(TAG, "the Mac can be reached from anywhere over Tailscale")
                        }
                    }
                    connection.send(Envelope(EnvelopeKind.Response(kind.requestId, Outcome.Success)))
                }
                ActionName.SCREEN_STOP -> {
                    val reason = (envelope.payload?.get("reason") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    screenListener?.onStopped(reason ?: "Your Mac stopped showing its screen.")
                    connection.send(Envelope(EnvelopeKind.Response(kind.requestId, Outcome.Success)))
                }
                ActionName.FILE_CANCEL -> {
                    (envelope.payload?.get("transferID") as? JsonPrimitive)?.intOrNull?.let(files::stoppedByMac)
                    connection.send(Envelope(EnvelopeKind.Response(kind.requestId, Outcome.Success)))
                }
                else -> connection.send(Envelope(EnvelopeKind.Response(kind.requestId, Outcome.Failure(
                    ProtocolError(ErrorCode.UNSUPPORTED, "This version of Conduit for Android does not do that yet."),
                ))))
            }
            is EnvelopeKind.Response -> {
                awaiting.remove(kind.requestId)?.invoke(kind.outcome)
                awaitingPayload.remove(kind.requestId)?.invoke(kind.outcome, envelope.payload)
            }
            is EnvelopeKind.Event -> Unit
        }
    }

    /**
     * Send a command and hand its answer to [answered]; null means it went
     * unanswered for the 15 seconds the spec allows.
     */
    private fun ask(
        connection: LinkConnection,
        action: String,
        payload: JsonObject?,
        timeoutMillis: Long = ANSWER_MILLIS,
        answered: (Outcome?) -> Unit,
    ) {
        val requestId = UUID.randomUUID().toString()
        awaiting[requestId] = answered
        connection.send(Envelope(EnvelopeKind.Command(requestId, action), payload))
        main.postDelayed({ awaiting.remove(requestId)?.invoke(null) }, timeoutMillis)
    }

    /** [ask], for an answer that carries something back. */
    private fun askForPayload(connection: LinkConnection, action: String, payload: JsonObject?,
                              answered: (Outcome?, JsonObject?) -> Unit) {
        val requestId = UUID.randomUUID().toString()
        awaitingPayload[requestId] = answered
        connection.send(Envelope(EnvelopeKind.Command(requestId, action), payload))
        main.postDelayed({ awaitingPayload.remove(requestId)?.invoke(null, null) }, ANSWER_MILLIS)
    }

    /** [ask], for a thread that can wait. Never call it on the main thread. */
    private fun askAndWait(connection: LinkConnection, action: String, payload: JsonObject, timeoutMillis: Long): Outcome? {
        val answered = CountDownLatch(1)
        var outcome: Outcome? = null
        ask(connection, action, payload, timeoutMillis) {
            outcome = it
            answered.countDown()
        }
        // The timeout above answers null; this one is only for a service
        // torn down before it could.
        answered.await(timeoutMillis + 5_000, TimeUnit.MILLISECONDS)
        return outcome
    }

    // Notifications

    /**
     * The Mac dismissed a notification, or asked the phone to open what it
     * points at. Android may still refuse to bring an app forward from the
     * background, so success here means the phone tried.
     */
    private fun notificationAction(connection: LinkConnection, requestId: String, envelope: Envelope, open: Boolean) {
        val key = (envelope.payload?.get("key") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val outcome = when {
            key == null -> Outcome.Failure(ProtocolError(ErrorCode.INVALID_REQUEST, "That needs a notification key."))
            !NotificationRelay.isListening(this) -> Outcome.Failure(ProtocolError(ErrorCode.REQUIRES_SETUP,
                "Conduit isn't allowed to see notifications on the phone."))
            open && !NotificationRelay.open(key) -> Outcome.Failure(ProtocolError(ErrorCode.DEVICE_UNAVAILABLE,
                "The phone couldn't open that notification."))
            !open && !NotificationRelay.dismiss(key) -> Outcome.Failure(ProtocolError(ErrorCode.DEVICE_UNAVAILABLE,
                "That notification is already gone."))
            else -> Outcome.Success
        }
        connection.send(Envelope(EnvelopeKind.Response(requestId, outcome)))
    }

    private fun event(name: String, payload: JsonObject) {
        val connection = connection ?: return
        connection.send(Envelope(
            EnvelopeKind.Event(name, epoch, seq.incrementAndGet(), System.currentTimeMillis()), payload))
    }

    // The trackpad

    /**
     * Tell the Mac the trackpad screen is open. [answered] gets null when the
     * Mac will take it, or the reason it will not — the phone shows that
     * instead of moving nothing.
     */
    private fun startTrackpad(answered: (ProtocolError?) -> Unit) {
        val connection = connection
        if (connection == null || connectedMacName() == null) {
            main.post { answered(ProtocolError(ErrorCode.DEVICE_UNAVAILABLE, "Conduit isn't linked to your Mac right now.")) }
            return
        }
        ask(connection, ActionName.TRACKPAD_START, null) { outcome ->
            val error = when (outcome) {
                null -> ProtocolError(ErrorCode.TIMEOUT, "Your Mac didn't answer.")
                Outcome.Success -> null
                is Outcome.Failure -> outcome.error
            }
            main.post { answered(error) }
        }
    }

    private fun stopTrackpad() {
        val connection = connection ?: return
        ask(connection, ActionName.TRACKPAD_STOP, null) {}
    }

    /** A click landing on the Mac, felt here — Shared/Protocol §7, `haptic`. */
    private fun buzz(vibration: Vibration) {
        val vibrator = getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        if (!vibrator.hasVibrator()) return
        runCatching {
            vibrator.vibrate(VibrationEffect.createOneShot(
                vibration.durationMs.toLong().coerceIn(1, 100), vibration.amplitude))
        }
    }

    // Find my Mac

    /** Ask the linked Mac to make a sound, for finding it. */
    private fun ringMac() {
        val connection = connection
        val mac = connectedMacName()
        if (connection == null || mac == null) {
            toast("Not linked to your Mac right now.")
            return
        }
        Log.i(TAG, "asked the Mac to ring")
        ask(connection, ActionName.MAC_FIND, null) { outcome ->
            when (outcome) {
                null -> toast("$mac didn't answer.")
                Outcome.Success -> toast("$mac is ringing. Stop it there when you find it.")
                is Outcome.Failure -> toast("$mac can't ring. ${outcome.error.message}")
            }
        }
    }

    // Links

    /**
     * The Mac sent a link. Android does not let a service open an app by
     * itself, so the link waits in a notification; only its site is shown.
     */
    private fun linkFromMac(connection: LinkConnection, requestId: String, envelope: Envelope) {
        val url = (envelope.payload?.get("url") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.let(LinkSharing::acceptableUrl)
        val outcome = when {
            url == null -> Outcome.Failure(ProtocolError(ErrorCode.INVALID_REQUEST, "Only web links can be opened."))
            !canNotify(LINKS_CHANNEL) -> Outcome.Failure(ProtocolError(ErrorCode.PERMISSION_DENIED,
                "Notifications from Conduit are off on the phone, so the link can't be shown."))
            else -> {
                showLink(url, connectedMacName() ?: "your Mac")
                Outcome.Success
            }
        }
        Log.i(TAG, if (outcome is Outcome.Failure) "turned down a link from the Mac: ${outcome.error.code}" else "showed a link from the Mac")
        connection.send(Envelope(EnvelopeKind.Response(requestId, outcome)))
    }

    private fun showLink(url: String, macName: String) {
        // A few at a time, so a second link does not replace the first.
        val id = LINK_NOTIFICATION_BASE + linkNotifications.getAndIncrement() % 20
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(this, id, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        getSystemService(NotificationManager::class.java).notify(id,
            Notification.Builder(this, LINKS_CHANNEL)
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle("Link from $macName")
                .setContentText("${LinkSharing.siteName(url)} · Tap to open")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
    }

    /** Send now if the Mac is linked; otherwise wait a little for the link to come up. */
    private fun sendWhenLinked(send: (LinkConnection, String) -> Unit) {
        val link = connection
        val mac = connectedMacName()
        if (link != null && mac != null) {
            send(link, mac)
            return
        }
        queued.set(send)
        main.removeCallbacks(giveUpOnQueued)
        main.postDelayed(giveUpOnQueued, LINK_WAIT_MILLIS)
        toast("Waiting for your Mac…")
        wakeUp()
    }

    private val giveUpOnQueued = Runnable {
        if (queued.getAndSet(null) != null) toast("Couldn't reach your Mac, so nothing was sent.")
    }

    // Files

    private fun filesProgress(progress: FileSender.Progress) {
        val notifications = getSystemService(NotificationManager::class.java)
        when (progress) {
            is FileSender.Progress.Sending -> {
                LinkHub.update { it.copy(sending = LinkHub.Sending(progress.file, progress.files, progress.fraction)) }
                val cancel = PendingIntent.getService(this, 1,
                    Intent(this, LinkService::class.java).setAction(ACTION_CANCEL_FILES), PendingIntent.FLAG_IMMUTABLE)
                val title = if (progress.files == 1) "Sending a file to ${progress.macName}"
                else "Sending ${progress.file} of ${progress.files} files to ${progress.macName}"
                notifications.notify(FILES_NOTIFICATION_ID, Notification.Builder(this, FILES_CHANNEL)
                    .setSmallIcon(R.drawable.ic_link)
                    .setContentTitle(title)
                    .setContentText("${(progress.fraction * 100).toInt()}%")
                    .setProgress(1000, (progress.fraction * 1000).toInt(), false)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .addAction(Notification.Action.Builder(null, "Cancel", cancel).build())
                    .build())
            }
            is FileSender.Progress.Done -> {
                LinkHub.update { it.copy(sending = null) }
                val sent = when (progress.sent) {
                    0 -> null
                    1 -> "Sent a file to ${progress.macName}"
                    else -> "Sent ${progress.sent} files to ${progress.macName}"
                }
                val title = when {
                    progress.failure == null -> sent ?: "Nothing was sent"
                    sent == null -> "Couldn't send to ${progress.macName}"
                    else -> "$sent, then stopped"
                }
                notifications.notify(FILES_NOTIFICATION_ID, Notification.Builder(this, FILES_CHANNEL)
                    .setSmallIcon(R.drawable.ic_link)
                    .setContentTitle(title)
                    .setContentText(progress.failure ?: "In the Mac's folder for this phone's files.")
                    .setAutoCancel(true)
                    .build())
                toast(title)
            }
        }
    }

    // Where adb is

    /**
     * The Mac asks where it can reach this phone's adb from where it is —
     * over Tailscale, from another network — to mirror it. Wireless
     * debugging's port is found here (see [AdbPort]); the addresses let the
     * Mac tell which of its phones this is.
     */
    private fun answerAdbWhere(connection: LinkConnection, requestId: String) {
        adbLookup.execute {
            val on = runCatching {
                android.provider.Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
            }.getOrDefault(false)
            val byInterface = runCatching {
                java.net.NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { network ->
                        network.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>()
                            .mapNotNull { address -> address.hostAddress?.let { network.name to it } }
                    }
            }.getOrDefault(emptyList())
            val addresses = byInterface.map { it.second }
            // Its Wi-Fi client address — not the hotspot's, nor USB tethering's.
            val wifi = byInterface.firstOrNull { (name, _) -> name.matches(Regex("wlan\\d+")) }?.second
            val tailnet = addresses.firstOrNull(LinkHub::isTailnet)
            // Wireless debugging only listens on Wi-Fi. MEASURED: searching
            // for it on mobile data took 25 seconds to find nothing.
            val port = if (on && wifi != null) AdbPort.find() else null
            Log.i(TAG, "told the Mac where adb is: ${if (port != null) "listening" else "not listening"}")
            connection.send(Envelope(EnvelopeKind.Response(requestId, Outcome.Success), buildJsonObject {
                put("wirelessDebugging", on)
                port?.let { put("port", it) }
                wifi?.let { put("wifi", it) }
                tailnet?.let { put("tailnet", it) }
                put("addresses", JsonArray(addresses.map(::JsonPrimitive)))
            }))
        }
    }

    // The Mac's volume and brightness

    private fun requestMacLevels(action: String, payload: JsonObject?) {
        val link = connection?.takeIf { it.isOpen } ?: return
        askForPayload(link, action, payload) { outcome, answer ->
            when (outcome) {
                // While the slider is still moving, an answer for an older
                // position would pull it back.
                Outcome.Success -> if (!pendingLevels.containsKey(action)) {
                    LinkHub.update { it.copy(macLevels = answer?.let(::macLevels)) }
                }
                is Outcome.Failure -> Log.i(TAG, "the Mac turned down a level: ${outcome.error.code}")
                null -> Unit
            }
        }
    }

    /**
     * A slider moves many times a second; the Mac hears the latest position
     * at most every [LEVEL_MILLIS], and always the last one.
     */
    private fun queueMacLevel(action: String, payload: JsonObject) {
        if (pendingLevels.put(action, payload) != null) return
        main.postDelayed({ pendingLevels.remove(action)?.let { requestMacLevels(action, it) } }, LEVEL_MILLIS)
    }

    private fun macLevels(payload: JsonObject): LinkHub.MacLevels {
        fun int(key: String) = (payload[key] as? JsonPrimitive)?.intOrNull
        return LinkHub.MacLevels(int("volume"), (payload["muted"] as? JsonPrimitive)?.booleanOrNull, int("brightness"))
    }

    // Clipboard

    /**
     * The Mac copied something. Writing the clipboard from the background is
     * allowed — only reading it is not. Nothing is kept or logged.
     */
    private fun clipboardFromMac(connection: LinkConnection, requestId: String, envelope: Envelope) {
        val text = (envelope.payload?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text.isNullOrEmpty() || text.length > MAX_CLIPBOARD_CHARS) {
            connection.send(Envelope(EnvelopeKind.Response(requestId, Outcome.Failure(
                ProtocolError(ErrorCode.INVALID_REQUEST, "That clipboard was empty or too large.")))))
            return
        }
        val sensitive = (envelope.payload?.get("sensitive") as? JsonPrimitive)?.booleanOrNull == true
        main.post {
            val clip = ClipData.newPlainText("From your Mac", text)
            if (sensitive && Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            runCatching { getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip) }
        }
        Log.i(TAG, "put the Mac's clipboard on this phone")
        connection.send(Envelope(EnvelopeKind.Response(requestId, Outcome.Success)))
    }

    private fun sendClipboard(connection: LinkConnection, text: String, sensitive: Boolean, macName: String) {
        Log.i(TAG, "sent this phone's clipboard to the Mac")
        ask(connection, ActionName.CLIPBOARD_SET, buildJsonObject {
            put("text", text)
            put("sensitive", sensitive)
        }) { outcome ->
            when (outcome) {
                null -> toast("$macName didn't answer.")
                Outcome.Success -> toast("Copied to $macName")
                is Outcome.Failure -> toast("$macName didn't take it. ${outcome.error.message}")
            }
        }
    }

    private fun sendLink(connection: LinkConnection, url: String, macName: String) {
        Log.i(TAG, "sent a link to the Mac")
        ask(connection, ActionName.LINK_SEND, buildJsonObject { put("url", url) }) { outcome ->
            when (outcome) {
                null -> toast("$macName didn't answer, so the link may not have opened.")
                Outcome.Success -> {
                    Log.i(TAG, "the Mac opened the link")
                    toast("Opened on $macName")
                }
                is Outcome.Failure -> {
                    Log.i(TAG, "the Mac turned down the link: ${outcome.error.code}")
                    toast("$macName didn't open the link. ${outcome.error.message}")
                }
            }
        }
    }

    private fun connectedMacName(): String? {
        val state = LinkHub.state.value
        return state.connectedId?.let { id -> state.linked.firstOrNull { it.id == id }?.name }
    }

    private fun canNotify(channel: String): Boolean {
        val notifications = getSystemService(NotificationManager::class.java)
        return notifications.areNotificationsEnabled() &&
            notifications.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show() }
    }

    private fun sendSnapshot(connection: LinkConnection) {
        val snapshot = DeviceSnapshots.snapshot(this, KeystoreSigner.get().deviceId)
        val payload = Json.encodeToJsonElement(DeviceSnapshot.serializer(), snapshot).jsonObject
        connection.send(Envelope(EnvelopeKind.Event(EventName.DEVICE_SNAPSHOT, epoch, seq.incrementAndGet(),
            System.currentTimeMillis()), payload))
    }

    private fun startHeartbeat(connection: LinkConnection, seconds: Int) {
        stopHeartbeat()
        val interval = seconds.coerceIn(5, 60).toLong()
        heartbeat = Executors.newSingleThreadScheduledExecutor().also { timer ->
            timer.scheduleWithFixedDelay({
                connection.send(Envelope(EnvelopeKind.Command(UUID.randomUUID().toString(), ActionName.SESSION_PING),
                    buildJsonObject { put("sentAt", System.currentTimeMillis()) }))
            }, interval, interval, TimeUnit.SECONDS)
        }
    }

    private fun stopHeartbeat() {
        heartbeat?.shutdownNow()
        heartbeat = null
    }

    // Hotspot on request

    /**
     * Listen for a paired Mac asking for the hotspot: with a paired Mac, the
     * person's say-so and Android's Nearby devices permission. MEASURED in
     * design: waiting for the link to drop first raced the Mac, which asks
     * five seconds after losing its network while this phone can take a
     * heartbeat or more to notice — so it listens whenever it may be asked.
     */
    private fun updateBeacon() {
        val wanted = HotspotRequests.enabled(this) && macs.all().isNotEmpty()
        if (wanted) beacon.start() else beacon.stop()
        LinkHub.update { it.copy(hotspotRequestsReady = wanted && beacon.canRun) }
    }

    private fun hotspotRequested(request: ByteArray) {
        val paired = macs.all()
        val macId = hotspotGate.check(request, KeystoreSigner.get().deviceId,
            paired.associate { it.id to it.identityKeyBytes }) ?: return
        val mac = paired.first { it.id == macId }
        Log.i(TAG, "a paired Mac asked for the hotspot")

        // Android does not let an app turn the hotspot on; the notification
        // opens the switch, and the Mac rejoins the hotspot it remembers.
        val settings = SystemScreen.HOTSPOT.intent(this) ?: return
        val open = PendingIntent.getActivity(this, 2, settings, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        getSystemService(NotificationManager::class.java).notify(HOTSPOT_NOTIFICATION_ID,
            Notification.Builder(this, HOTSPOT_CHANNEL)
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle("${mac.name} wants your hotspot")
                .setContentText("Tap to turn Mobile Hotspot on. Your Mac joins it by itself.")
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, "Turn on", open).build())
                .setAutoCancel(true)
                .setTimeoutAfter(2 * 60_000L)
                .build())
    }

    // Plumbing

    private fun publishLinked() = LinkHub.update { it.copy(linked = macs.all().sortedByDescending(LinkedMac::lastSeen)) }

    private fun publishFound() = LinkHub.update { state ->
        val hint = MacHint.latest(this)
        state.copy(found = (listOfNotNull(hint) + discovery.results).distinctBy { it.id ?: it.hosts.first() })
    }

    private fun backoffMillis(misses: Int): Long = (2_000L shl (misses - 1).coerceIn(0, 4)).coerceAtMost(30_000L)

    private fun sleep(millis: Long) = synchronized(wake) { runCatching { wake.wait(millis) } }

    private fun wakeUp() = synchronized(wake) { wake.notifyAll() }

    private fun notify(text: String) {
        statusText = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_link)
            .setContentTitle("Conduit")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ConduitLink"
        private const val CHANNEL = "link"
        private const val NOTIFICATION_ID = 7
        private const val HOTSPOT_CHANNEL = "hotspot"
        private const val HOTSPOT_NOTIFICATION_ID = 8
        private const val LINKS_CHANNEL = "links"
        private const val LINK_NOTIFICATION_BASE = 100
        private const val LINK_WAIT_MILLIS = 20_000L
        /** The spec gives a command 15 seconds to be answered. */
        private const val ANSWER_MILLIS = 15_000L
        private const val LEVEL_MILLIS = 80L
        private const val ACTION_PAIR = "com.khushi.conduit.link.PAIR"
        private const val ACTION_STOP = "com.khushi.conduit.link.STOP"
        /** Sent by Conduit for Mac over adb; see the manifest. */
        private const val ACTION_KICK = "com.khushi.conduit.link.KICK"
        private const val ACTION_SEND_LINK = "com.khushi.conduit.link.SEND_LINK"
        private const val ACTION_SEND_CLIPBOARD = "com.khushi.conduit.link.SEND_CLIPBOARD"
        private const val ACTION_SEND_FILES = "com.khushi.conduit.link.SEND_FILES"
        private const val ACTION_CANCEL_FILES = "com.khushi.conduit.link.CANCEL_FILES"
        private const val FILES_CHANNEL = "files"
        private const val FILES_NOTIFICATION_ID = 9
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_SENSITIVE = "sensitive"
        /** The Mac's limit is 256 KiB; characters are at least one byte each. */
        private const val MAX_CLIPBOARD_CHARS = 256 * 1024
        private const val EXTRA_ID = "id"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_HOSTS = "hosts"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_URL = "url"

        @Volatile
        private var instance: LinkService? = null

        /** Look for Macs to add, and keep the link running meanwhile. */
        fun startAdding(context: Context) {
            LinkHub.update { it.copy(adding = true, status = LinkHub.Status.Looking) }
            context.startForegroundService(Intent(context, LinkService::class.java))
        }

        fun stopAdding(context: Context) {
            LinkHub.update { it.copy(adding = false) }
            instance?.wakeUp()
        }

        fun pair(context: Context, mac: LinkHub.FoundMac) {
            context.startForegroundService(Intent(context, LinkService::class.java).setAction(ACTION_PAIR)
                .putExtra(EXTRA_ID, mac.id).putExtra(EXTRA_NAME, mac.name)
                .putStringArrayListExtra(EXTRA_HOSTS, ArrayList(mac.hosts)).putExtra(EXTRA_PORT, mac.port))
        }

        /** The trackpad screen opened: [answered] gets null, or why the Mac will not take it. */
        fun startTrackpad(answered: (ProtocolError?) -> Unit) {
            instance?.startTrackpad(answered)
                ?: answered(ProtocolError(ErrorCode.DEVICE_UNAVAILABLE, "Conduit isn't linked to your Mac right now."))
        }

        /** The trackpad screen closed. */
        fun stopTrackpad() {
            instance?.stopTrackpad()
        }

        /**
         * Trackpad input for the linked Mac. Dropped when no Mac is linked:
         * the trackpad screen shows that, and a queue of stale movement would
         * arrive as a jump later.
         */
        fun input(event: InputEvent) {
            instance?.connection?.send(event)
        }

        /** A notification arrived on the phone and may go to the Mac. */
        fun notificationPosted(notification: PhoneNotification) {
            val service = instance ?: return
            if (service.connection == null) return
            // What happened, never what it said.
            Log.i(TAG, "sent a notification to the Mac")
            service.event(EventName.NOTIFICATION_POSTED,
                Json.encodeToJsonElement(PhoneNotification.serializer(), notification).jsonObject)
        }

        /** It is gone from the phone, however it went. */
        fun notificationRemoved(key: String) {
            instance?.event(EventName.NOTIFICATION_REMOVED, buildJsonObject { put("key", key) })
        }

        /** Notification access came or went: the Mac's feature list should say so. */
        fun refreshFeatures() {
            val service = instance ?: return
            service.connection?.let(service::sendSnapshot)
        }

        /** Ring the linked Mac, for finding it. */
        fun ring(context: Context) {
            instance?.ringMac()
                ?: Toast.makeText(context, "Not linked to your Mac right now.", Toast.LENGTH_SHORT).show()
        }

        /** Put text on the linked Mac's clipboard, starting the link first if it is not running. */
        fun sendClipboard(context: Context, text: String, sensitive: Boolean) {
            context.startForegroundService(Intent(context, LinkService::class.java)
                .setAction(ACTION_SEND_CLIPBOARD).putExtra(EXTRA_TEXT, text).putExtra(EXTRA_SENSITIVE, sensitive))
        }

        /**
         * Send files to the linked Mac, starting the link first if it is not
         * running. The right to read them goes along with the intent.
         */
        fun sendFiles(context: Context, uris: List<Uri>) {
            if (uris.isEmpty()) return
            val clip = ClipData.newRawUri("Files", uris.first())
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            val intent = Intent(context, LinkService::class.java).setAction(ACTION_SEND_FILES)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = clip
            context.startForegroundService(intent)
        }

        /**
         * Start showing the Mac's screen to [listener]. [answered] gets the
         * picture's size and whether the phone may control the Mac, or why not.
         */
        fun startMacScreen(listener: MacScreenListener, maxWidth: Int, maxHeight: Int,
                           answered: (Outcome?, JsonObject?) -> Unit) {
            val service = instance
            val link = service?.connection?.takeIf { it.isOpen }
            if (service == null || link == null) {
                answered(Outcome.Failure(ProtocolError(ErrorCode.DEVICE_UNAVAILABLE, "Conduit isn't linked to your Mac right now.")), null)
                return
            }
            service.screenListener = listener
            service.askForPayload(link, ActionName.SCREEN_START, buildJsonObject {
                put("maxWidth", maxWidth)
                put("maxHeight", maxHeight)
                put("fps", 30)
            }, answered)
        }

        fun stopMacScreen(listener: MacScreenListener) {
            val service = instance ?: return
            if (service.screenListener !== listener) return
            service.screenListener = null
            service.connection?.takeIf { it.isOpen }?.let { service.ask(it, ActionName.SCREEN_STOP, null) {} }
        }

        /** The decoder lost its place and needs a whole picture. */
        fun askMacForKeyframe() {
            val service = instance ?: return
            service.connection?.takeIf { it.isOpen }?.let { service.ask(it, ActionName.SCREEN_KEYFRAME, null) {} }
        }

        /** Type text on the Mac, as it is. */
        fun typeOnMac(text: String) {
            val service = instance ?: return
            service.connection?.takeIf { it.isOpen }?.let {
                service.ask(it, ActionName.INPUT_TEXT, buildJsonObject { put("text", text) }) {}
            }
        }

        /** Press a key with no text of its own on the Mac — "return", "delete", "left" — or a shortcut. */
        fun pressOnMac(key: String, modifiers: List<String> = emptyList()) {
            val service = instance ?: return
            service.connection?.takeIf { it.isOpen }?.let {
                service.ask(it, ActionName.INPUT_KEY, buildJsonObject {
                    put("key", key)
                    if (modifiers.isNotEmpty()) put("modifiers", JsonArray(modifiers.map(::JsonPrimitive)))
                }) {}
            }
        }

        /** Ask the linked Mac for its volume and brightness; the answer lands in [LinkHub]. */
        fun refreshMacLevels() {
            instance?.requestMacLevels(ActionName.MAC_LEVELS, null)
        }

        /** Set the linked Mac's volume, 0–100, or mute it. */
        fun setMacVolume(level: Int? = null, muted: Boolean? = null) {
            val payload = buildJsonObject {
                level?.let { put("level", it.coerceIn(0, 100)) }
                muted?.let { put("muted", it) }
            }
            LinkHub.update { state ->
                state.copy(macLevels = state.macLevels?.copy(volume = level ?: state.macLevels.volume,
                    muted = muted ?: state.macLevels.muted))
            }
            if (muted != null) instance?.requestMacLevels(ActionName.MAC_VOLUME, payload)
            else instance?.queueMacLevel(ActionName.MAC_VOLUME, payload)
        }

        /** Set the linked Mac's screen brightness, 0–100. */
        fun setMacBrightness(level: Int) {
            LinkHub.update { state -> state.copy(macLevels = state.macLevels?.copy(brightness = level)) }
            instance?.queueMacLevel(ActionName.MAC_BRIGHTNESS, buildJsonObject { put("level", level.coerceIn(0, 100)) })
        }

        /** Send a web link to the linked Mac, which opens it, starting the link first if it is not running. */
        fun sendLink(context: Context, url: String) {
            context.startForegroundService(Intent(context, LinkService::class.java)
                .setAction(ACTION_SEND_LINK).putExtra(EXTRA_URL, url))
        }

        fun confirmPairing() {
            instance?.connection?.confirmPairing()
        }

        fun rejectPairing() {
            instance?.connection?.rejectPairing()
            LinkHub.update { it.copy(pairing = null) }
        }

        fun unlink(context: Context, id: String) {
            LinkedMacs(context).forget(id)
            instance?.let { service ->
                if (LinkHub.state.value.connectedId == id) service.connection?.close()
                service.publishLinked()
                service.updateBeacon()
            } ?: LinkHub.update { it.copy(linked = LinkedMacs(context).all()) }
        }

        /** Keep paired Macs linked, when there are any. */
        fun ensureRunning(context: Context) {
            val linked = LinkedMacs(context).all()
            LinkHub.update { it.copy(linked = linked) }
            if (linked.isNotEmpty() && instance == null) {
                context.startForegroundService(Intent(context, LinkService::class.java))
            }
        }

        /** The person turned hotspot requests on or off, or allowed Nearby devices. */
        fun refreshBeacon() {
            instance?.updateBeacon()
        }

        /** A Mac just said where it is: try it now rather than after the backoff. */
        fun poke(context: Context) {
            instance?.wakeUp()
        }
    }
}
