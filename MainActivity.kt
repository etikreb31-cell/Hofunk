package com.hotspot.funk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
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
 * HotspotFunk – Chat & Anrufe im selben Hotspot/WLAN, ohne Internet.
 * Steuerung per UDP-Port 47800, Format: TYP|CODE|TEXT
 *   HELLO / HI                    -> Geräte finden sich
 *   MSG                           -> Textnachricht
 *   CALL / ACCEPT / DECLINE / END -> Anruf
 * Sprache: 16-kHz-PCM per UDP-Port 47801.
 */
class MainActivity : Activity() {

    companion object {
        const val CTRL_PORT = 47800
        const val AUDIO_PORT = 47801
        const val RATE = 16000
        val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }

    @Volatile private var myCode = ""
    @Volatile private var running = true
    @Volatile private var inCall = false
    @Volatile private var callId = 0
    @Volatile private var ctrlSocket: DatagramSocket? = null

    private val peers = ConcurrentHashMap<String, Pair<InetAddress, Long>>()
    private val chats = HashMap<String, StringBuilder>()
    private var selected: String? = null
    private var callPeer: String? = null
    private var callDialog: AlertDialog? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private lateinit var header: TextView
    private lateinit var peerAdapter: ArrayAdapter<String>
    private lateinit var chatView: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var callBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("funk", Context.MODE_PRIVATE)
        myCode = prefs.getString("code", null)
            ?: (1000..9999).random().toString().also { prefs.edit().putString("code", it).apply() }
        buildUi()
        if (!hasMic()) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("funk").apply { setReferenceCounted(false); acquire() }

        thread {
            try {
                ctrlSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(CTRL_PORT))
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Netzwerkfehler: ${e.message}") }
                return@thread
            }
            thread { helloLoop() }
            receiveLoop()
        }
    }

    // ---------- Oberfläche ----------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        header = TextView(this).apply {
            textSize = 20f
            setOnLongClickListener { editCode(); true }
        }
        root.addView(header)
        root.addView(TextView(this).apply { text = "Code lange drücken = ändern. Geräte im Hotspot:" })

        peerAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        root.addView(ListView(this).apply {
            adapter = peerAdapter
            setOnItemClickListener { _, _, pos, _ -> peerAdapter.getItem(pos)?.let { select(it) } }
        }, LinearLayout.LayoutParams(MATCH, 0, 1f))

        chatView = TextView(this).apply {
            textSize = 16f
            setTextIsSelectable(true)
            text = "Tippe oben auf einen Code, um zu schreiben oder anzurufen."
        }
        chatScroll = ScrollView(this).apply { addView(chatView) }
        root.addView(chatScroll, LinearLayout.LayoutParams(MATCH, 0, 2f))

        val row = LinearLayout(this)
        input = EditText(this).apply { hint = "Nachricht…" }
        row.addView(input, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(Button(this).apply { text = "Senden"; setOnClickListener { sendMsg() } })
        root.addView(row)

        callBtn = Button(this).apply { text = "Anrufen"; setOnClickListener { callClicked() } }
        root.addView(callBtn, LinearLayout.LayoutParams(MATCH, WRAP))

        setContentView(root)
        updateHeader()
    }

    private fun updateHeader() {
        header.text = "Dein Code: $myCode" + (selected?.let { "   →   $it" } ?: "")
    }

    private fun editCode() {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(4))
            setText(myCode)
        }
        AlertDialog.Builder(this)
            .setTitle("Dein Code (max. 4 Ziffern)")
            .setView(et)
            .setPositiveButton("Speichern") { _, _ -> setCode(et.text.toString().trim()) }
            .setNeutralButton("Zufällig") { _, _ -> setCode((1000..9999).random().toString()) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun setCode(c: String) {
        if (c.isEmpty()) return
        myCode = c
        getSharedPreferences("funk", Context.MODE_PRIVATE).edit().putString("code", c).apply()
        updateHeader()
    }

    private fun refreshPeers() {
        peerAdapter.clear()
        peerAdapter.addAll(peers.keys.sorted())
    }

    private fun select(code: String) {
        selected = code
        updateHeader()
        chatView.text = chats[code]?.toString() ?: ""
        scrollDown()
    }

    private fun addChat(code: String, line: String) {
        val sb = chats.getOrPut(code) { StringBuilder() }
        sb.append(line).append('\n')
        when (selected) {
            null -> select(code)
            code -> { chatView.text = sb.toString(); scrollDown() }
            else -> toast("Neue Nachricht von $code")
        }
    }

    private fun scrollDown() = chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
            if (peers.entries.removeIf { now - it.value.second > 8000 }) runOnUiThread { refreshPeers() }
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
                runOnUiThread {
                    if (isNew) refreshPeers()
                    when (type) {
                        "MSG" -> addChat(from, "$from: $body")
                        "CALL" -> incomingCall(from)
                        "ACCEPT" -> if (callPeer == from) startAudio(from)
                        "DECLINE" -> if (callPeer == from) { stopAudio(); toast("$from hat abgelehnt") }
                        "END" -> if (callPeer == from) { stopAudio(); toast("$from hat aufgelegt") }
                    }
                }
            } catch (_: Exception) {
                if (!running) return
            }
        }
    }

    private fun sendMsg() {
        val to = selected ?: return toast("Erst oben einen Code antippen")
        val ip = peers[to]?.first ?: return toast("$to ist gerade nicht erreichbar")
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        send("MSG|$myCode|$text", ip)
        addChat(to, "Ich: $text")
        input.setText("")
    }

    // ---------- Anrufe ----------

    private fun callClicked() {
        val active = callPeer
        if (active != null) {
            peers[active]?.let { send("END|$myCode", it.first) }
            stopAudio()
            return
        }
        val to = selected ?: return toast("Erst oben einen Code antippen")
        val ip = peers[to]?.first ?: return toast("$to ist gerade nicht erreichbar")
        if (!hasMic()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        callPeer = to
        callBtn.text = "Auflegen (rufe $to an …)"
        send("CALL|$myCode", ip)
    }

    private fun incomingCall(from: String) {
        if (callPeer == from) return
        if (callPeer != null) {
            peers[from]?.let { send("DECLINE|$myCode", it.first) }
            return
        }
        callPeer = from
        callBtn.text = "Auflegen"
        callDialog = AlertDialog.Builder(this)
            .setTitle("Anruf von $from")
            .setCancelable(false)
            .setPositiveButton("Annehmen") { _, _ ->
                callDialog = null
                peers[from]?.let { send("ACCEPT|$myCode", it.first) }
                startAudio(from)
            }
            .setNegativeButton("Ablehnen") { _, _ ->
                callDialog = null
                peers[from]?.let { send("DECLINE|$myCode", it.first) }
                stopAudio()
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun startAudio(peer: String) {
        if (inCall) return
        val ip = peers[peer]?.first
        if (ip == null || !hasMic()) {
            toast("Anruf nicht möglich (Mikrofon-Erlaubnis?)")
            ip?.let { send("END|$myCode", it) }
            stopAudio()
            return
        }
        inCall = true
        callPeer = peer
        val id = callId
        callBtn.text = "Auflegen ($peer)"
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode = AudioManager.MODE_IN_COMMUNICATION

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
    }

    private fun stopAudio() {
        inCall = false
        callId++
        callPeer = null
        callDialog?.dismiss()
        callDialog = null
        callBtn.text = "Anrufen"
        (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode = AudioManager.MODE_NORMAL
    }

    override fun onDestroy() {
        callPeer?.let { c -> peers[c]?.let { send("END|$myCode", it.first) } }
        running = false
        inCall = false
        callId++
        val s = ctrlSocket
        thread { try { Thread.sleep(300) } catch (_: Exception) {}; s?.close() }
        multicastLock?.release()
        super.onDestroy()
    }
}
