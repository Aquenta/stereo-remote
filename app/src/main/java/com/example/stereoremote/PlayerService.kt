package com.example.stereoremote

import android.app.*
import android.content.ContentUris
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.provider.MediaStore
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

const val PORT = 8765
const val SVC_TYPE = "_stereoremote._tcp."

data class Track(val title: String, val artist: String, val uri: Uri)

class PlayerService : Service() {
    private var mp: MediaPlayer? = null
    private var tracks = listOf<Track>()
    private var index = -1
    private var server: Http? = null
    private var reg: NsdManager.RegistrationListener? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("play", "Playback", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "play")
            .setContentTitle("Stereo player running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(1, n)

        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "stereo:wl").apply { acquire() }
        @Suppress("DEPRECATION")
        wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "stereo:wf").apply { acquire() }

        loadTracks()
        server = Http().also { it.start() }
        registerNsd()
    }

    private fun loadTracks() {
        val list = mutableListOf<Track>()
        try {
            val base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            contentResolver.query(
                base,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST),
                "${MediaStore.Audio.Media.IS_MUSIC}!=0", null,
                "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE"
            )?.use { c ->
                while (c.moveToNext())
                    list.add(Track(c.getString(1) ?: "?", c.getString(2) ?: "", ContentUris.withAppendedId(base, c.getLong(0))))
            }
        } catch (e: Exception) { /* permission missing -> empty list */ }
        tracks = list
    }

    private fun registerNsd() {
        val info = NsdServiceInfo().apply {
            serviceName = "Stereo-" + Build.MODEL
            serviceType = SVC_TYPE
            port = PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        reg = listener
        getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Synchronized
    private fun playIndex(i: Int) {
        if (tracks.isEmpty()) return
        index = ((i % tracks.size) + tracks.size) % tracks.size
        mp?.release()
        mp = null
        try {
            mp = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(this@PlayerService, tracks[index].uri)
                setOnCompletionListener { playIndex(index + 1) }
                setOnErrorListener { _, _, _ -> playIndex(index + 1); true }
                prepare()
                start()
            }
        } catch (e: Exception) { /* unplayable file: stay idle */ }
    }

    @Synchronized
    private fun status(): String {
        if (external()) return extStatus()
        val am = getSystemService(AudioManager::class.java)
        val m = mp
        return JSONObject()
            .put("playing", m?.isPlaying == true)
            .put("index", index)
            .put("count", tracks.size)
            .put("title", tracks.getOrNull(index)?.title ?: "")
            .put("artist", tracks.getOrNull(index)?.artist ?: "")
            .put("pos", m?.currentPosition ?: 0)
            .put("dur", m?.duration ?: 0)
            .put("external", false)
            .put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            .toString()
    }

    private fun handle(uri: String, p: Map<String, String>): String {
        synchronized(this) {
            if (uri == "/mode") {
                val e = p["external"] == "1"
                getSharedPreferences("p", 0).edit().putBoolean("external", e).apply()
                if (e) mp?.pause() else controller()?.transportControls?.pause()
                return status()
            }
            if (external()) {
                val c = controller()
                val t = c?.transportControls
                when (uri) {
                    "/play" -> t?.play()
                    "/pause" -> t?.pause()
                    "/next" -> t?.skipToNext()
                    "/prev" -> t?.skipToPrevious()
                    "/seek" -> t?.seekTo(p["pos"]!!.toLong())
                    "/volume" -> setVol(p["level"]!!.toInt())
                    "/playtrack" -> c?.queue?.getOrNull(p["i"]!!.toInt())?.let { t?.skipToQueueItem(it.queueId) }
                    "/tracks" -> {
                        val a = JSONArray()
                        c?.queue?.forEach {
                            a.put(JSONObject()
                                .put("title", it.description.title?.toString() ?: "?")
                                .put("artist", it.description.subtitle?.toString() ?: ""))
                        }
                        return a.toString()
                    }
                }
                if (uri != "/tracks") Thread.sleep(150) // let the other app update its state
                return extStatus()
            }
            when (uri) {
                "/play" -> { val m = mp; if (m == null) playIndex(maxOf(index, 0)) else m.start() }
                "/pause" -> mp?.pause()
                "/next" -> playIndex(index + 1)
                "/prev" -> playIndex(index - 1)
                "/playtrack" -> playIndex(p["i"]!!.toInt())
                "/seek" -> mp?.seekTo(p["pos"]!!.toInt())
                "/volume" -> {
                    val am = getSystemService(AudioManager::class.java)
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, max * p["level"]!!.toInt() / 100, 0)
                }
                "/tracks" -> {
                    val a = JSONArray()
                    tracks.forEach { a.put(JSONObject().put("title", it.title).put("artist", it.artist)) }
                    return a.toString()
                }
                else -> {}
            }
        }
        return status()
    }

    // ---------- Control another app's player (VLC, etc.) ----------
    private fun external() = getSharedPreferences("p", 0).getBoolean("external", false)

    private fun hasAccess(): Boolean =
        (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)

    private fun controller(): MediaController? {
        if (!hasAccess()) return null
        return try {
            val l = getSystemService(MediaSessionManager::class.java)
                .getActiveSessions(ComponentName(this, MediaAccess::class.java))
            l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
        } catch (e: SecurityException) { null }
    }

    private fun setVol(level: Int) {
        val am = getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, max * level / 100, 0)
    }

    private fun extStatus(): String {
        val am = getSystemService(AudioManager::class.java)
        val c = controller()
        val st = c?.playbackState
        val md = c?.metadata
        val playing = st?.state == PlaybackState.STATE_PLAYING
        val dur = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        var pos = st?.position ?: 0L
        if (playing && st != null) pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        pos = if (dur > 0) pos.coerceIn(0L, dur) else maxOf(pos, 0L)
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        return JSONObject()
            .put("playing", playing)
            .put("index", if (title.isNotEmpty()) 0 else -1)
            .put("count", c?.queue?.size ?: 0)
            .put("title", title)
            .put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "")
            .put("pos", pos)
            .put("dur", dur)
            .put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
            .put("external", true)
            .put("app", c?.packageName ?: "")
            .put("needsAccess", !hasAccess())
            .put("noSession", c == null)
            .toString()
    }

    private inner class Http : NanoHTTPD(PORT) {
        override fun serve(s: IHTTPSession): Response {
            val body = try { handle(s.uri, s.parms) } catch (e: Exception) { JSONObject().put("error", e.toString()).toString() }
            return newFixedLengthResponse(Response.Status.OK, "application/json", body)
        }
    }

    override fun onDestroy() {
        server?.stop()
        try { reg?.let { getSystemService(NsdManager::class.java).unregisterService(it) } } catch (e: Exception) {}
        mp?.release()
        wake?.release()
        wifi?.release()
        super.onDestroy()
    }
}
