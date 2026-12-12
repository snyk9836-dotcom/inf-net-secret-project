package com.netbridge.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class MainActivity : AppCompatActivity() {
    private val node by lazy { Mesh.get(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable { override fun run() { render(); handler.postDelayed(this, 1000) } }
    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startMesh() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_main)
        findViewById<EditText>(R.id.etPass).setText(node.prefs.getString("pass", ""))
        findViewById<SwitchMaterial>(R.id.swShare).apply { isChecked = node.sharing; setOnCheckedChangeListener { _, v -> node.sharing = v } }
        findViewById<SwitchMaterial>(R.id.swCell).apply { isChecked = node.shareCellular; setOnCheckedChangeListener { _, v -> node.shareCellular = v } }
        findViewById<SwitchMaterial>(R.id.swAuto).apply { isChecked = node.autoApprove; setOnCheckedChangeListener { _, v -> node.autoApprove = v } }
        findViewById<MaterialButton>(R.id.btnToggle).setOnClickListener { toggle() }
        findViewById<MaterialButton>(R.id.btnHost).setOnClickListener {
            if (!node.running) toast("Start the mesh first") else node.hotspot.toggleHost()
        }
        findViewById<MaterialButton>(R.id.btnJoin).setOnClickListener { if (!node.running) toast("Start the mesh first") else joinDialog() }
        findViewById<MaterialButton>(R.id.btnTether).setOnClickListener { openTether() }
        findViewById<MaterialButton>(R.id.btnBt).setOnClickListener { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        findViewById<MaterialButton>(R.id.btnBrowser).setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
    }

    override fun onResume() { super.onResume(); handler.post(ticker) }
    override fun onPause() { handler.removeCallbacks(ticker); super.onPause() }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun toggle() {
        if (node.running) { stopService(Intent(this, MeshService::class.java)); node.stop(); return }
        val pass = findViewById<EditText>(R.id.etPass).text.toString()
        if (pass.length < 8) { toast("Set a mesh passphrase of at least 8 characters"); return }
        node.prefs.edit().putString("pass", pass).apply()
        val missing = MeshNode.requiredPermissions().filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startMesh() else perms.launch(missing.toTypedArray())
    }

    private fun startMesh() { ContextCompat.startForegroundService(this, Intent(this, MeshService::class.java)) }

    private fun openTether() {
        try {
            startActivity(Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"))
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } catch (_: ActivityNotFoundException) { toast("Open Settings > Network > Hotspot & tethering") }
        }
    }

    private fun joinDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val ssid = EditText(this).apply { hint = "Hotspot name (SSID) or WIFI:… string" }
        val pass = EditText(this).apply { hint = "Password (blank for open)" }
        box.addView(ssid); box.addView(pass)
        AlertDialog.Builder(this).setTitle("Join hotspot").setView(box)
            .setPositiveButton("Join") { _, _ ->
                var s = ssid.text.toString().trim(); var p = pass.text.toString()
                if (s.startsWith("WIFI:")) {
                    p = Regex("P:([^;]*)").find(s)?.groupValues?.get(1) ?: p
                    s = Regex("S:([^;]*)").find(s)?.groupValues?.get(1) ?: s
                }
                if (s.isNotEmpty()) node.hotspot.join(s, p, true)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun row(t: String, s: String, a: Pair<String, () -> Unit>? = null, b: Pair<String, () -> Unit>? = null): View {
        val v = layoutInflater.inflate(R.layout.item_row, null, false)
        v.findViewById<TextView>(R.id.tvTitle).text = t
        val sub = v.findViewById<TextView>(R.id.tvSub)
        if (s.isEmpty()) sub.visibility = View.GONE else sub.text = s
        if (a != null) {
            v.findViewById<View>(R.id.llBtns).visibility = View.VISIBLE
            v.findViewById<MaterialButton>(R.id.btnA).apply { text = a.first; setOnClickListener { a.second() } }
            v.findViewById<MaterialButton>(R.id.btnB).apply {
                if (b == null) visibility = View.GONE else { text = b.first; setOnClickListener { b.second() } }
            }
        }
        return v
    }

    private fun fill(id: Int, rows: List<Row>, empty: String) {
        val c = findViewById<LinearLayout>(id)
        c.removeAllViews()
        if (rows.isEmpty()) c.addView(row(empty, "")) else rows.forEach { c.addView(row(it.title, it.sub)) }
    }

    private fun render() {
        val s = node.snapshot()
        findViewById<TextView>(R.id.tvHeadline).text = s.headline
        findViewById<TextView>(R.id.tvRole).text = s.role
        findViewById<TextView>(R.id.tvStats).text = s.stats
        findViewById<MaterialButton>(R.id.btnToggle).text = if (s.running) "Stop mesh" else "Start mesh"
        fill(R.id.llPeers, s.peers, "No linked devices yet")
        fill(R.id.llPaths, s.paths, "No local internet path")
        fill(R.id.llNearby, s.nearby, "No NetBridge devices seen over BLE")
        val tr = findViewById<LinearLayout>(R.id.llTransports)
        tr.removeAllViews()
        s.transports.forEach { t ->
            val extra = if (t.title == "Wi-Fi Hotspot") node.hotspot.hosted?.let { "\n$it" } ?: "" else ""
            tr.addView(row(t.title, t.sub + extra))
        }
        val pend = findViewById<LinearLayout>(R.id.llPending)
        pend.removeAllViews()
        if (s.pending.isEmpty()) pend.addView(row("None", "Devices asking to use this phone's connection appear here."))
        s.pending.forEach { (id, name) ->
            pend.addView(row("$name ($id)", "wants to route internet traffic through this phone",
                "Allow" to { node.allow(id) }, "Deny" to { node.deny(id) }))
        }
    }
}
