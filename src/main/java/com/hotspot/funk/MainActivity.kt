package com.hotspot.funk

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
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

/* Oberfläche. Die eigentliche Arbeit macht der FunkService im Hintergrund. */
class MainActivity : Activity() {

    companion object {
        var visible: MainActivity? = null
        val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }

    var selected: String? = null
    private var pending: Intent? = null
    private var callDialog: AlertDialog? = null
    private val svc get() = FunkService.instance

    private lateinit var header: TextView
    private lateinit var peerAdapter: ArrayAdapter<String>
    private lateinit var chatView: TextView
    private lateinit var chatScroll: ScrollView
    private lateinit var input: EditText
    private lateinit var callBtn: Button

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
    }

    fun refresh() {
        val s = svc ?: return
        header.text = "Dein Code: ${s.myCode}" + (selected?.let { "   →   $it" } ?: "")
        peerAdapter.clear()
        peerAdapter.addAll(s.peers.keys.sorted())
        val sel = selected
        chatView.text = if (sel == null) "Tippe oben auf einen Code, um zu schreiben oder anzurufen."
        else s.chats[sel]?.toString() ?: ""
        scrollDown()
        callBtn.text = when (s.callState) {
            "outgoing" -> "Auflegen (rufe ${s.callPeer} an …)"
            "active" -> "Auflegen (${s.callPeer})"
            "incoming" -> "Anruf von ${s.callPeer} – antippen"
            else -> "Anrufen"
        }
        if (s.callState == "incoming") {
            s.callPeer?.let { showIncoming(it) }
        } else {
            callDialog?.dismiss()
            callDialog = null
            if (s.callState == "idle") showOverLockScreen(false)
        }
    }

    fun onMessage(from: String) {
        if (selected == null) selected = from
        else if (selected != from) toast("Neue Nachricht von $from")
    }

    private fun select(code: String) {
        selected = code
        refresh()
    }

    private fun scrollDown() = chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
        val to = selected ?: return toast("Erst oben einen Code antippen")
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        if (s.sendMessage(to, text)) input.setText("") else toast("$to ist gerade nicht erreichbar")
    }

    private fun callClicked() {
        val s = svc ?: return
        when (s.callState) {
            "idle" -> {
                val to = selected ?: return toast("Erst oben einen Code antippen")
                if (!hasMic()) {
                    askPermissions()
                    return
                }
                s.startCall(to)
            }
            "incoming" -> s.callPeer?.let { showIncoming(it) }
            else -> s.hangUp()
        }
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
