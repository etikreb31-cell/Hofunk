package com.hotspot.funk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/*
 * Hintergrunddienst: bleibt im Hotspot verbunden, empfängt Nachrichten und
 * Anrufe auch wenn die App geschlossen ist, und zeigt Benachrichtigungen.
 * Steuerung per UDP-Port 47800 (TYP|CODE|TEXT), Sprache per UDP-Port 47801.
 */
class FunkService : Service() {

    companion object {
        const val CTRL_PORT = 47800
        const val AUDIO_PORT = 47801
        const val RATE = 16000
        const val ACTION_STOP = "com.hotspot.funk.STOP"
        const val ACTION_DECLINE = "com.hotspot.funk.DECLINE"
        const val ACT_ACCEPT = "com.hotspot.funk.ACCEPT"
        const val ACT_INCOMING = "com.hotspot.funk.INCOMING"
        const val ACT_OPEN = "com.hotspot.funk.OPEN"
        const val ID_MSG = 3
        private const val ID_RUN = 1
        private const val ID_CALL = 2
        private const val CH_RUN = "funk_run"
        private const val CH_CALL = "funk_call"
        private const val CH_MSG = "funk_msg"
        var instance: FunkService? = null
    }

    // Zustand (außer peers nur auf dem Haupt-Thread benutzt)
    @Volatile var myCode = ""
    val peers = ConcurrentHashMap<String, Pair<InetAddress, Long>>()
    val chats = HashMap<String, StringBuilder>()
    var callPeer: String? = null
    var callState = "idle" // idle | outgoing | incoming | active

    @Volatile private var running = false
    @Volatile private var inCall = false
    @Volatile private var callId = 0
    @Volatile private var ctrlSocket: DatagramSocket? = null
    private val main = Handler(Looper.getMainLooper())
    private lateinit var nm: NotificationManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val ui get() = MainActivity.visible

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val prefs = getSharedPreferences("funk", MODE_PRIVATE)
        myCode = prefs.getString("code", null)
            ?: (1000..9999).random().toString().also { prefs.edit().putString("code", it).apply() }
        createChannels()
        goForeground(false)
        acquireLocks()
        running = true
        thread {
            try {
                ctrlSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(CTRL_PORT))
                }
            } catch (e: Exception) {
                main.post { toast("Netzwerkfehler: ${e.message}") }
                return@thread
            }
            thread { helloLoop() }
            receiveLoop()
        }
        MainActivity.visible?.onServiceReady()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                cleanup()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                MainActivity.visible?.finish()
                return START_NOT_STICKY
            }
            ACTION_DECLINE -> declineCall()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cleanup()
        instance = null
        super.onDestroy()
    }

    private fun cleanup() {
        if (!running) return
        running = false
        if (callPeer != null) hangUp()
        inCall = false
        callId++
        val s = ctrlSocket
        thread {
            try { Thread.sleep(300) } catch (_: Exception) {}
            s?.close()
        }
        releaseLocks()
        nm.cancel(ID_CALL)
    }

    // ---------- Benachrichtigungen ----------

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        nm.createNotificationChannel(
            NotificationChannel(CH_RUN, "Hintergrund", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_CALL, "Anrufe", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 600, 800)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_MSG, "Nachrichten", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    @Suppress("DEPRECATION")
    private fun builder(ch: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, ch) else Notification.Builder(this)

    private fun action(icon: Int, title: String, pi: PendingIntent): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), title, pi).build()

    private fun activityPI(req: Int, act: String, peer: String?): PendingIntent {
        val i = Intent(this, MainActivity::class.java)
            .setAction(act)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (peer != null) i.putExtra("peer", peer)
        return PendingIntent.getActivity(
            this, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun servicePI(act: String): PendingIntent =
        PendingIntent.getService(
            this, act.hashCode(), Intent(this, FunkService::class.java).setAction(act),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun runningNotification(): Notification {
        val text = when (callState) {
            "active" -> "Im Gespräch mit $callPeer"
            "outgoing" -> "Rufe $callPeer an …"
            "incoming" -> "Anruf von $callPeer"
            else -> "Bereit – dein Code: $myCode"
        }
        return builder(CH_RUN)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("HotspotFunk")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(activityPI(1, ACT_OPEN, null))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Beenden", servicePI(ACTION_STOP)))
            .build()
    }

    private fun updateRunning() {
        if (running) nm.notify(ID_RUN, runningNotification())
    }

    private fun goForeground(mic: Boolean) {
        val n = runningNotification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if (mic && hasMic() && Build.VERSION.SDK_INT >= 30) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(ID_RUN, n, type)
            } else {
                startForeground(ID_RUN, n)
            }
        } catch (e: Exception) {
            toast("Hintergrund-Fehler: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun showIncomingNotification(from: String) {
        val open = activityPI(2, ACT_INCOMING, from)
        val n = builder(CH_CALL)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Anruf von $from")
            .setContentText("HotspotFunk")
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_MAX)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Ablehnen", servicePI(ACTION_DECLINE)))
            .addAction(action(android.R.drawable.sym_action_call, "Annehmen", activityPI(3, ACT_ACCEPT, from)))
            .build()
        n.flags = n.flags or Notification.FLAG_INSISTENT // klingelt, bis man reagiert
        nm.notify(ID_CALL, n)
    }

    private fun showMsgNotification(title: String, text: String, from: String, icon: Int) {
        val n = builder(CH_MSG)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(activityPI(4, ACT_OPEN, from))
            .build()
        nm.notify(ID_MSG, n)
    }

    // ---------- Sperren, damit Android den Dienst nicht schlafen legt ----------

    @SuppressLint("WakelockTimeout")
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("funk").apply { setReferenceCounted(false); acquire() }
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "funk")
                .apply { setReferenceCounted(false); acquire() }
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HotspotFunk:run")
                .apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try { multicastLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
    }

    // ---------- Netzwerk ----------

    private fun send(msg: String, ip: InetAddress) {
        thread {
            try {
                val d = msg.toByteArray(Charsets.UTF_8)
                ctrlSocket?.send(DatagramPacket(d, d.size, ip, CTRL_PORT))
            } catch (_: Exception) {
            }
        }
    }

    private fun sendTo(code: String, type: String) {
        peers[code]?.first?.let { send("$type|$myCode", it) }
    }

    private fun broadcastAddresses(): Set<InetAddress> {
        val set = HashSet<InetAddress>()
        try { set.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        try {
            for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { set.add(it) }
            }
        } catch (_: Exception) {
        }
        return set
    }

    private fun helloLoop() {
        while (running) {
            val d = "HELLO|$myCode".toByteArray(Charsets.UTF_8)
            for (addr in broadcastAddresses()) {
                try { ctrlSocket?.send(DatagramPacket(d, d.size, addr, CTRL_PORT)) } catch (_: Exception) {}
            }
            val now = System.currentTimeMillis()
            if (peers.entries.removeIf { now - it.value.second > 8000 }) main.post { changed() }
            try { Thread.sleep(2000) } catch (_: InterruptedException) {}
        }
    }

    private fun receiveLoop() {
        val s = ctrlSocket ?: return
        val buf = ByteArray(8192)
        while (running) {
            try {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val parts = String(p.data, 0, p.length, Charsets.UTF_8).split("|", limit = 3)
                if (parts.size < 2) continue
                val type = parts[0]
                val from = parts[1]
                val body = parts.getOrElse(2) { "" }
                if (from == myCode) continue
                val isNew = peers.put(from, p.address to System.currentTimeMillis()) == null
                if (type == "HELLO") {
                    val r = "HI|$myCode".toByteArray(Charsets.UTF_8)
                    s.send(DatagramPacket(r, r.size, p.address, CTRL_PORT))
                }
                main.post { handle(type, from, body, isNew) }
            } catch (_: Exception) {
                if (!running) return
                try { Thread.sleep(200) } catch (_: Exception) {}
            }
        }
    }

    private fun handle(type: String, from: String, body: String, isNew: Boolean) {
        when (type) {
            "MSG" -> {
                chats.getOrPut(from) { StringBuilder() }.append("$from: $body\n")
                val v = ui
                if (v == null) showMsgNotification("Nachricht von $from", body, from, android.R.drawable.stat_notify_chat)
                else v.onMessage(from)
            }
            "CALL" -> incoming(from)
            "ACCEPT" -> if (callPeer == from && callState == "outgoing") startAudio()
            "DECLINE" -> if (callPeer == from && callState != "idle") {
                endCall()
                toast("$from hat abgelehnt")
            }
            "END" -> if (callPeer == from && callState != "idle") {
                val wasRinging = callState == "incoming"
                endCall()
                if (wasRinging) missed(from) else toast("$from hat aufgelegt")
            }
            else -> if (!isNew) return
        }
        changed()
    }

    // ---------- Für die Oberfläche ----------

    private fun changed() {
        ui?.refresh()
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun setCode(c: String) {
        if (c.isEmpty()) return
        myCode = c
        getSharedPreferences("funk", MODE_PRIVATE).edit().putString("code", c).apply()
        updateRunning()
        changed()
    }

    fun sendMessage(to: String, text: String): Boolean {
        val ip = peers[to]?.first ?: return false
        send("MSG|$myCode|$text", ip)
        chats.getOrPut(to) { StringBuilder() }.append("Ich: $text\n")
        changed()
        return true
    }

    // ---------- Anrufe ----------

    private fun missed(from: String) {
        showMsgNotification("Verpasster Anruf", "von $from", from, android.R.drawable.sym_call_missed)
    }

    private fun incoming(from: String) {
        if (callPeer == from) return
        if (callState != "idle") {
            sendTo(from, "DECLINE")
            return
        }
        callPeer = from
        callState = "incoming"
        showIncomingNotification(from)
        updateRunning()
        val id = callId
        main.postDelayed({
            if (callState == "incoming" && callId == id) {
                sendTo(from, "DECLINE")
                endCall()
                missed(from)
            }
        }, 45_000)
    }

    fun startCall(to: String) {
        if (callState != "idle") return
        if (!peers.containsKey(to)) {
            toast("$to ist gerade nicht erreichbar")
            return
        }
        callPeer = to
        callState = "outgoing"
        goForeground(true)
        sendTo(to, "CALL")
        val id = callId
        main.postDelayed({
            if (callState == "outgoing" && callId == id) {
                sendTo(to, "END")
                endCall()
                toast("$to geht nicht ran")
            }
        }, 40_000)
        changed()
    }

    fun acceptCall() {
        if (callState != "incoming") return
        val p = callPeer ?: return
        nm.cancel(ID_CALL)
        if (!hasMic()) {
            toast("Mikrofon-Erlaubnis fehlt")
            declineCall()
            return
        }
        goForeground(true)
        sendTo(p, "ACCEPT")
        startAudio()
    }

    fun declineCall() {
        if (callState != "incoming") return
        callPeer?.let { sendTo(it, "DECLINE") }
        endCall()
    }

    fun hangUp() {
        callPeer?.let { sendTo(it, "END") }
        endCall()
    }

    private fun endCall() {
        inCall = false
        callId++
        callPeer = null
        callState = "idle"
        nm.cancel(ID_CALL)
        (getSystemService(AUDIO_SERVICE) as AudioManager).mode = AudioManager.MODE_NORMAL
        if (running) goForeground(false)
        changed()
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        if (inCall) return
        val peer = callPeer ?: return
        val ip = peers[peer]?.first
        if (ip == null || !hasMic()) {
            toast("Anruf nicht möglich")
            hangUp()
            return
        }
        inCall = true
        callState = "active"
        val id = callId
        (getSystemService(AUDIO_SERVICE) as AudioManager).mode = AudioManager.MODE_IN_COMMUNICATION
        updateRunning()

        // Mikrofon -> Netzwerk
        thread {
            var rec: AudioRecord? = null
            var out: DatagramSocket? = null
            try {
                val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 3200) * 2
                )
                rec = r
                val o = DatagramSocket()
                out = o
                r.startRecording()
                val buf = ByteArray(640) // 20 ms
                while (inCall && id == callId) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) o.send(DatagramPacket(buf, n, ip, AUDIO_PORT))
                }
            } catch (_: Exception) {
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                rec?.release()
                out?.close()
            }
        }

        // Netzwerk -> Lautsprecher
        thread {
            var track: AudioTrack? = null
            var sock: DatagramSocket? = null
            try {
                val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val t = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(min, 3200) * 2)
                    .build()
                track = t
                val s = DatagramSocket(null)
                sock = s
                s.reuseAddress = true
                s.soTimeout = 300
                s.bind(InetSocketAddress(AUDIO_PORT))
                t.play()
                val buf = ByteArray(4096)
                while (inCall && id == callId) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        t.write(p.data, 0, p.length)
                    } catch (_: SocketTimeoutException) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { track?.stop() } catch (_: Exception) {}
                track?.release()
                sock?.close()
            }
        }
        changed()
    }
}
