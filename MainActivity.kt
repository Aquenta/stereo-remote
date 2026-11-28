package com.example.stereoremote

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.ArrayDeque

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var screen = "home"
    private var host = ""
    private var polling = false
    private var dragging = false
    private var playing = false
    private var external = false
    private var lastTitle = ""
    private var modeBtn: Button? = null
    private var reloadTracks: (() -> Unit)? = null

    private lateinit var nsd: NsdManager
    private var discovery: NsdManager.DiscoveryListener? = null
    private val found = mutableListOf<Pair<String, String>>()
    private val resolveQ = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var adapter: ArrayAdapter<String>? = null

    private var titleTv: TextView? = null
    private var seek: SeekBar? = null
    private var vol: SeekBar? = null
    private var playBtn: Button? = null

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun root(): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(16))
        }
        setContentView(l)
        return l
    }
    private fun label(t: String, size: Float = 16f) = TextView(this).apply { text = t; textSize = size; setPadding(0, dp(8), 0, dp(8)) }
    private fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }

    override fun onCreate(b: android.os.Bundle?) {
        super.onCreate(b)
        showHome()
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }
    @Deprecated("") override fun onBackPressed() { if (screen != "home") showHome() else super.onBackPressed() }

    private fun stopAll() { polling = false; stopDiscovery() }

    // ---------- Home ----------
    private fun showHome() {
        stopAll(); screen = "home"
        val r = root()
        r.addView(label("Stereo Remote", 26f))
        r.addView(btn("This phone is the PLAYER (on the stereo)") { showPlayer() })
        r.addView(btn("This phone is the REMOTE") { showRemoteSetup() })
    }

    // ---------- Player mode ----------
    private fun showPlayer() {
        screen = "player"
        val r = root()
        r.addView(label("Player mode", 24f))
        r.addView(label("Address: ${localIp()}:$PORT\nMusic keeps playing with the screen off. Keep this phone plugged in and on Wi-Fi."))
        r.addView(btn("Allow background running (battery)") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        r.addView(label("To control VLC or another music app instead of the built-in player:"))
        r.addView(btn("1) Allow restricted settings (Android 13+)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        r.addView(btn("2) Grant Notification access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        r.addView(btn("Reload built-in music library") { restartPlayer() })
        r.addView(btn("Stop player") { stopService(Intent(this, PlayerService::class.java)); showHome() })
        val need = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (need.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) requestPermissions(need, 1)
        else startPlayer()
    }

    override fun onRequestPermissionsResult(c: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(c, p, g)
        if (screen == "player") startPlayer()
    }

    private fun startPlayer() = startForegroundService(Intent(this, PlayerService::class.java))
    private fun restartPlayer() {
        stopService(Intent(this, PlayerService::class.java))
        ui.postDelayed({ startPlayer() }, 500)
    }

    private fun localIp(): String =
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }?.hostAddress ?: "?"

    // ---------- Remote: find player ----------
    private fun showRemoteSetup() {
        screen = "setup"
        val r = root()
        r.addView(label("Remote mode", 24f))
        r.addView(label("Searching for players on Wi-Fi… tap one to connect:"))
        val lv = ListView(this)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        lv.adapter = adapter
        lv.setOnItemClickListener { _, _, i, _ -> connect(found[i].second) }
        r.addView(lv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val et = EditText(this).apply {
            hint = "or type IP, e.g. 192.168.1.50"
            setText(getSharedPreferences("p", 0).getString("host", ""))
        }
        r.addView(et)
        r.addView(btn("Connect to this IP") { connect(et.text.toString().trim()) })
        found.clear()
        startDiscovery()
    }

    private fun connect(ip: String) {
        if (ip.isEmpty()) return
        host = ip
        getSharedPreferences("p", 0).edit().putString("host", ip).apply()
        stopDiscovery()
        showControls()
    }

    private fun refreshList() {
        adapter?.clear()
        adapter?.addAll(found.map { "${it.first}  (${it.second})" })
    }

    private fun startDiscovery() {
        nsd = getSystemService(NsdManager::class.java)
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onServiceFound(s: NsdServiceInfo) { synchronized(resolveQ) { resolveQ.add(s) }; resolveNext() }
            override fun onServiceLost(s: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStopped(t: String) {}
        }
        discovery = l
        nsd.discoverServices(SVC_TYPE, NsdManager.PROTOCOL_DNS_SD, l)
    }

    private fun stopDiscovery() {
        val l = discovery ?: return
        try { nsd.stopServiceDiscovery(l) } catch (e: Exception) {}
        discovery = null
    }

    private fun resolveNext() {
        val s: NsdServiceInfo? = synchronized(resolveQ) {
            if (resolving) null else resolveQ.poll()?.also { resolving = true }
        }
        if (s == null) return
        @Suppress("DEPRECATION")
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) = resolved()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val ip = i.host?.hostAddress ?: ""
                ui.post { if (ip.isNotEmpty() && found.none { it.second == ip }) { found.add(i.serviceName to ip); refreshList() } }
                resolved()
            }
        })
    }

    private fun resolved() { synchronized(resolveQ) { resolving = false }; resolveNext() }

    // ---------- Remote: controls ----------
    private fun showControls() {
        screen = "controls"
        val r = root()
        titleTv = label("Connecting…", 20f).also { r.addView(it) }
        modeBtn = btn("Source…") { http("/mode?external=${if (external) 0 else 1}") { reloadTracks?.invoke() } }
            .also { r.addView(it) }

        seek = SeekBar(this).also { sb ->
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; http("/seek?pos=${s.progress}") }
            })
            r.addView(sb)
        }

        val row = LinearLayout(this)
        row.addView(btn("⏮") { http("/prev") }, LinearLayout.LayoutParams(0, dp(64), 1f))
        val pb = btn("▶") { http(if (playing) "/pause" else "/play") }
        playBtn = pb
        row.addView(pb, LinearLayout.LayoutParams(0, dp(64), 1f))
        row.addView(btn("⏭") { http("/next") }, LinearLayout.LayoutParams(0, dp(64), 1f))
        r.addView(row)

        r.addView(label("Volume"))
        vol = SeekBar(this).also { sb ->
            sb.max = 100
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; http("/volume?level=${s.progress}") }
            })
            r.addView(sb)
        }

        val lv = ListView(this)
        val ad = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        lv.adapter = ad
        lv.setOnItemClickListener { _, _, i, _ -> http("/playtrack?i=$i") }
        r.addView(lv, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        reloadTracks = {
            http("/tracks") { t ->
                val a = JSONArray(t)
                ad.clear()
                ad.addAll((0 until a.length()).map { val o = a.getJSONObject(it); "${it + 1}. ${o.getString("title")} — ${o.getString("artist")}" })
            }
        }
        reloadTracks?.invoke()
        polling = true
        poll()
    }

    private fun poll() {
        if (!polling) return
        http("/status") { t ->
            val j = JSONObject(t)
            playing = j.getBoolean("playing")
            external = j.optBoolean("external")
            playBtn?.text = if (playing) "⏸" else "▶"
            modeBtn?.text = if (external) "Source: other app ${j.optString("app")} (tap: built-in)"
                            else "Source: built-in player (tap: VLC / other app)"
            val title = j.getString("title")
            if (external && title != lastTitle) { lastTitle = title; reloadTracks?.invoke() }
            titleTv?.text = when {
                external && j.optBoolean("needsAccess") -> "Player phone needs Notification access (see its Player screen)"
                external && j.optBoolean("noSession") -> "No active player. Start music in VLC or your music app on the stereo phone."
                j.getInt("index") < 0 -> "Nothing playing (${j.getInt("count")} tracks)"
                else -> "$title\n${j.getString("artist")}"
            }
            if (!dragging) {
                seek?.max = j.getInt("dur"); seek?.progress = j.getInt("pos")
                vol?.progress = j.getInt("volume")
            }
        }
        ui.postDelayed({ poll() }, 1000)
    }

    private fun http(path: String, cb: ((String) -> Unit)? = null) {
        val h = host
        Thread {
            try {
                val c = URL("http://$h:$PORT$path").openConnection() as HttpURLConnection
                c.connectTimeout = 2000; c.readTimeout = 4000
                val t = c.inputStream.bufferedReader().readText()
                if (cb != null) ui.post { try { cb(t) } catch (e: Exception) {} }
            } catch (e: Exception) {
                ui.post { if (screen == "controls") titleTv?.text = "Cannot reach player at $h" }
            }
        }.start()
    }
}
