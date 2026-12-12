package com.hotspot.funk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/* Oberfläche. Die eigentliche Arbeit macht der FunkService im Hintergrund. */
class MainActivity : Activity() {

    companion object {
        var visible: MainActivity? = null
        val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        private val BLUE = Color.parseColor("#0D47A1")
        private val BLUE_DARK = Color.parseColor("#0A3A8A")
        private val BLUE_LIGHT = Color.parseColor("#B3D4FF")
        private val BG = Color.parseColor("#F4F6FA")
        private val GREEN = Color.parseColor("#00A152")
        private val RED = Color.parseColor("#D32F2F")
        private val AMBER = Color.parseColor("#E65100")
        private val TEXT = Color.parseColor("#1B2433")
        private val GREY = Color.parseColor("#6B7686")
        private val BUBBLE_IN = Color.parseColor("#E3E9F2")
    }

    var selected: String? = null
    private var pending: Intent? = null
    private var callDialog: AlertDialog? = null
    private val svc get() = FunkService.instance

    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var callBanner: LinearLayout
    private lateinit var bannerText: TextView
    private lateinit var bannerBtn: TextView
    private lateinit var chips: LinearLayout
    private lateinit var convHeader: LinearLayout
    private lateinit var convName: TextView
    private lateinit var convSub: TextView
    private lateinit var callBtn: TextView
    private lateinit var chatBox: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var inputRow: LinearLayout
    private lateinit var input: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        pending = intent
        checkLockScreen(intent)
        askPermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pending = intent
        checkLockScreen(intent)
    }

    override fun onResume() {
        super.onResume()
        visible = this
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancel(FunkService.ID_MSG)
        if (svc == null) startFunk() else onServiceReady()
    }

    override fun onPause() {
        if (visible === this) visible = null
        super.onPause()
    }

    override fun onDestroy() {
        callDialog?.dismiss()
        if (visible === this) visible = null
        super.onDestroy()
    }

    private fun startFunk() {
        val i = Intent(this, FunkService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (e: Exception) {
            toast("Dienst konnte nicht starten: ${e.message}")
        }
    }

    /* Wird aufgerufen, sobald der Hintergrunddienst bereit ist. */
    fun onServiceReady() {
        val s = svc ?: return
        val i = pending
        pending = null
        if (i != null) {
            i.getStringExtra("peer")?.let { selected = it }
            if (i.action == FunkService.ACT_ACCEPT) s.acceptCall()
        }
        refresh()
    }

    private fun checkLockScreen(i: Intent?) {
        val a = i?.action
        if (a == FunkService.ACT_INCOMING || a == FunkService.ACT_ACCEPT) showOverLockScreen(true)
    }

    private fun showOverLockScreen(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(on)
            setTurnScreenOn(on)
        }
    }

    // ---------- kleine Helfer fürs Aussehen ----------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun shape(color: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun pill(t: String, bg: Int, fg: Int, onClick: () -> Unit) = TextView(this).apply {
        text = t
        textSize = 15f
        setTextColor(fg)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(10), dp(18), dp(10))
        background = shape(bg, 22)
        setOnClickListener { onClick() }
    }

    // ---------- Oberfläche aufbauen ----------

    private fun buildUi() {
        window.statusBarColor = BLUE_DARK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }

        // Kopfbereich mit Code
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BLUE)
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        header.addView(label("HOTSPOTFUNK", 12f, BLUE_LIGHT, true).apply { letterSpacing = 0.15f })
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val codeCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        codeCol.addView(label("Dein Code", 13f, BLUE_LIGHT))
        codeView = label("", 38f, Color.WHITE, true).apply { letterSpacing = 0.12f }
        codeCol.addView(codeView)
        codeRow.addView(codeCol, lp(0, WRAP, 1f))
        codeRow.addView(pill("Ändern", Color.parseColor("#1E5CC6"), Color.WHITE) { editCode() })
        header.addView(codeRow)
        statusView = label("", 13f, BLUE_LIGHT)
        header.addView(statusView)
        root.addView(header, lp(MATCH, WRAP))

        // Anruf-Leiste (nur sichtbar während eines Anrufs)
        callBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        bannerText = label("", 16f, Color.WHITE, true)
        callBanner.addView(bannerText, lp(0, WRAP, 1f))
        bannerBtn = pill("Auflegen", Color.WHITE, TEXT) { bannerClicked() }
        callBanner.addView(bannerBtn)
        root.addView(callBanner, lp(MATCH, WRAP))

        // Gefundene Geräte als Chips
        chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.WHITE)
            addView(chips)
        }
        root.addView(chipScroll, lp(MATCH, WRAP))

        // Kopf des Chats mit Anrufen-Knopf
        convHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20), dp(8), dp(16), dp(10))
            visibility = View.GONE
        }
        val nameCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        convName = label("", 20f, TEXT, true)
        convSub = label("", 13f, GREY)
        nameCol.addView(convName)
        nameCol.addView(convSub)
        convHeader.addView(nameCol, lp(0, WRAP, 1f))
        callBtn = pill("Anrufen", GREEN, Color.WHITE) { callClicked() }
        convHeader.addView(callBtn)
        root.addView(convHeader, lp(MATCH, WRAP))
        root.addView(View(this).apply { setBackgroundColor(Color.parseColor("#E1E6EE")) }, lp(MATCH, dp(1)))

        // Nachrichten
        chatBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        chatScroll = ScrollView(this).apply { addView(chatBox) }
        root.addView(chatScroll, lp(MATCH, 0, 1f))

        // Eingabe
        inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }
        input = EditText(this).apply {
            hint = "Nachricht schreiben …"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            textSize = 16f
            setTextColor(TEXT)
            background = shape(Color.parseColor("#EEF1F6"), 24)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) {
                    sendMsg()
                    true
                } else false
            }
        }
        inputRow.addView(input, lp(0, WRAP, 1f).apply { rightMargin = dp(8) })
        inputRow.addView(pill("Senden", BLUE, Color.WHITE) { sendMsg() })
        root.addView(inputRow, lp(MATCH, WRAP))

        setContentView(root)
    }

    // ---------- Anzeige aktualisieren ----------

    fun refresh() {
        val s = svc ?: return
        codeView.text = s.myCode
        val n = s.peers.size
        statusView.text = when (n) {
            0 -> "Suche Geräte im Hotspot …"
            1 -> "1 Gerät gefunden"
            else -> "$n Geräte gefunden"
        }
        buildChips(s)
        buildChat(s)
        updateCallUi(s)
        if (s.callState == "incoming") {
            s.callPeer?.let { showIncoming(it) }
        } else {
            callDialog?.dismiss()
            callDialog = null
            if (s.callState == "idle") showOverLockScreen(false)
        }
    }

    private fun buildChips(s: FunkService) {
        chips.removeAllViews()
        val codes = s.peers.keys.sorted()
        if (codes.isEmpty()) {
            chips.addView(label("Noch kein Gerät – gleicher Hotspot?", 14f, GREY))
            return
        }
        for (c in codes) {
            val on = c == selected
            val chip = TextView(this).apply {
                text = c
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (on) Color.WHITE else BLUE)
                setPadding(dp(20), dp(9), dp(20), dp(9))
                background = shape(if (on) BLUE else Color.WHITE, 20, BLUE)
                setOnClickListener { select(c) }
            }
            chips.addView(chip, lp(WRAP, WRAP).apply { rightMargin = dp(8) })
        }
    }

    private fun buildChat(s: FunkService) {
        chatBox.removeAllViews()
        val sel = selected
        if (sel == null) {
            convHeader.visibility = View.GONE
            inputRow.visibility = View.GONE
            chatBox.addView(
                label("Tippe oben auf ein Gerät,\num zu schreiben oder anzurufen.", 16f, GREY).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(60), 0, 0)
                }, lp(MATCH, WRAP)
            )
            return
        }
        convHeader.visibility = View.VISIBLE
        inputRow.visibility = View.VISIBLE
        convName.text = "Code $sel"
        val online = s.peers.containsKey(sel)
        convSub.text = if (online) "online" else "nicht erreichbar"
        convSub.setTextColor(if (online) GREEN else RED)

        val lines = s.chats[sel]?.toString()?.split("\n")?.filter { it.isNotEmpty() } ?: emptyList()
        if (lines.isEmpty()) {
            chatBox.addView(
                label("Noch keine Nachrichten.", 15f, GREY).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(40), 0, 0)
                }, lp(MATCH, WRAP)
            )
        }
        val maxW = (resources.displayMetrics.widthPixels * 0.75f).toInt()
        val big = dp(18).toFloat()
        val small = dp(4).toFloat()
        for (line in lines) {
            val mine = line.startsWith("Ich: ")
            val body = if (mine) line.removePrefix("Ich: ") else line.removePrefix("$sel: ")
            val bubble = TextView(this).apply {
                text = body
                textSize = 16f
                setTextColor(if (mine) Color.WHITE else TEXT)
                maxWidth = maxW
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = GradientDrawable().apply {
                    setColor(if (mine) BLUE else BUBBLE_IN)
                    cornerRadii = if (mine) floatArrayOf(big, big, big, big, small, small, big, big)
                    else floatArrayOf(big, big, big, big, big, big, small, small)
                }
            }
            chatBox.addView(bubble, lp(WRAP, WRAP).apply {
                gravity = if (mine) Gravity.END else Gravity.START
                topMargin = dp(4)
            })
        }
        scrollDown()
    }

    private fun updateCallUi(s: FunkService) {
        val peer = s.callPeer
        when (s.callState) {
            "outgoing" -> showBanner("Rufe $peer an …", AMBER, "Auflegen")
            "active" -> showBanner("Im Gespräch mit $peer", GREEN, "Auflegen")
            "incoming" -> showBanner("Anruf von $peer", AMBER, "Öffnen")
            else -> callBanner.visibility = View.GONE
        }
        callBtn.visibility = if (s.callState == "idle") View.VISIBLE else View.GONE
    }

    private fun showBanner(t: String, color: Int, btn: String) {
        callBanner.visibility = View.VISIBLE
        callBanner.setBackgroundColor(color)
        bannerText.text = t
        bannerBtn.text = btn
    }

    private fun bannerClicked() {
        val s = svc ?: return
        if (s.callState == "incoming") s.callPeer?.let { showIncoming(it) } else s.hangUp()
    }

    fun onMessage(from: String) {
        if (selected == null) selected = from
        else if (selected != from) toast("Neue Nachricht von $from")
    }

    private fun select(code: String) {
        selected = code
        refresh()
    }

    private fun scrollDown() {
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ---------- Aktionen ----------

    private fun editCode() {
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(4))
            setText(svc?.myCode ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("Dein Code (max. 4 Ziffern)")
            .setView(et)
            .setPositiveButton("Speichern") { _, _ -> svc?.setCode(et.text.toString().trim()) }
            .setNeutralButton("Zufällig") { _, _ -> svc?.setCode((1000..9999).random().toString()) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun sendMsg() {
        val s = svc ?: return
        val to = selected ?: return toast("Erst oben ein Gerät antippen")
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        if (s.sendMessage(to, text)) input.setText("") else toast("$to ist gerade nicht erreichbar")
    }

    private fun callClicked() {
        val s = svc ?: return
        val to = selected ?: return toast("Erst oben ein Gerät antippen")
        if (!hasMic()) {
            askPermissions()
            return
        }
        s.startCall(to)
    }

    private fun showIncoming(from: String) {
        if (callDialog != null) return
        callDialog = AlertDialog.Builder(this)
            .setTitle("Anruf von $from")
            .setCancelable(false)
            .setPositiveButton("Annehmen") { _, _ ->
                callDialog = null
                svc?.acceptCall()
            }
            .setNegativeButton("Ablehnen") { _, _ ->
                callDialog = null
                svc?.declineCall()
            }
            .show()
    }

    // ---------- Erlaubnisse ----------

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (!hasMic()) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else askBattery()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        askBattery()
    }

    /* Fragt einmalig, ob Android die App im Hintergrund in Ruhe lassen soll. */
    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val prefs = getSharedPreferences("funk", MODE_PRIVATE)
        if (prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
            }
        }
    }
}
