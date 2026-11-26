package app.gaday.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.json.JSONObject

/**
 * "Play in the background". While a video plays with this on, the service keeps the app alive and awake.
 * When the screen locks or the app is left, the page hands the sound over to this service, which plays just the
 * audio with Android's MediaPlayer (like a music app), so it keeps going with the screen off. Coming back,
 * the page takes over again at the same position. The notification has a Play/Pause button.
 */
class PlaybackService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val stopLater = Runnable { stopSelf() }
    private val letWakeGo = Runnable { wake?.let { if (it.isHeld) it.release() }; wake = null }
    private var wake: PowerManager.WakeLock? = null
    private var player: MediaPlayer? = null
    private var ended = false
    private var pageSaysPlaying = true
    private var focusListener: AudioManager.OnAudioFocusChangeListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val act = intent?.action
        if (act == ACTION_PREV || act == ACTION_NEXT) {
            // the page decides what comes before / after; the app tells it (see MainActivity.pipReceiver)
            val which = if (act == ACTION_PREV) "app.gaday.downloader.PIP_PREV" else "app.gaday.downloader.PIP_NEXT"
            sendBroadcast(Intent(which).setPackage(packageName))
            render(if (player != null) isNativePlaying() else pageSaysPlaying)
            return START_NOT_STICKY
        }
        if (act == ACTION_TOGGLE) {
            val mp = player
            if (mp != null) {
                try { if (mp.isPlaying) mp.pause() else if (!ended) mp.start() } catch (_: Exception) {}
                render(isNativePlaying())
            } else {
                sendBroadcast(Intent("app.gaday.downloader.PIP_TOGGLE").setPackage(packageName))
                render(pageSaysPlaying)
            }
            return START_NOT_STICKY
        }
        pageSaysPlaying = intent?.getBooleanExtra("playing", true) ?: true
        render(if (player != null) isNativePlaying() else pageSaysPlaying)
        return START_NOT_STICKY
    }

    private fun isNativePlaying(): Boolean = try { player?.isPlaying == true } catch (_: Exception) { false }

    private fun action(code: Int, action: String, icon: Int, label: String): Notification.Action =
        Notification.Action.Builder(
            Icon.createWithResource(this, icon), label,
            PendingIntent.getService(
                this, code, Intent(this, PlaybackService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()

    // holdWake: a track just ended and the next one is being found, so the phone must not fall asleep for a moment
    private fun render(playing: Boolean, holdWake: Boolean = false) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Playing in the background", NotificationManager.IMPORTANCE_LOW))

        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("GadayBox")
            .setContentText(if (playing) "Playing in the background" else "Paused")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(action(2, ACTION_PREV, R.drawable.ic_pip_prev, "Previous"))
            .addAction(action(1, ACTION_TOGGLE, if (playing) R.drawable.ic_pip_pause else R.drawable.ic_pip_play, if (playing) "Pause" else "Play"))
            .addAction(action(3, ACTION_NEXT, R.drawable.ic_pip_next, "Next"))
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(2, notification)
        }

        handler.removeCallbacks(stopLater)
        handler.removeCallbacks(letWakeGo)
        if (playing) {
            if (wake == null) {
                wake = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gadaybox:playback")
                    .also { it.acquire(6 * 60 * 60 * 1000L) }
            }
        } else {
            if (holdWake) {
                handler.postDelayed(letWakeGo, 45 * 1000L)      // the next track should start within this time
            } else {
                wake?.let { if (it.isHeld) it.release() }
                wake = null
            }
            handler.postDelayed(stopLater, 5 * 60 * 1000L)      // paused for 5 minutes: let go
        }
    }

    // ------------------------------------------------------------ audio only

    /** Starts playing [url] (this phone's media server) from [posMs]. */
    fun playAudio(url: String, posMs: Long) {
        releasePlayer()
        ended = false
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                try { player?.let { if (it.isPlaying) it.pause() } } catch (_: Exception) {}
                handler.post { render(false) }
            }
        }
        focusListener = listener
        @Suppress("DEPRECATION")
        audio.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)

        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setOnPreparedListener {
                try {
                    if (posMs > 0) it.seekTo(posMs.toInt())
                    it.start()
                } catch (_: Exception) {}
                render(true)
            }
            mp.setOnCompletionListener {
                ended = true
                render(false, holdWake = true)
                // the page moves on to the next video's sound if it should (autoplay); see window.__audioEnded
                sendBroadcast(Intent("app.gaday.downloader.AUDIO_ENDED").setPackage(packageName))
            }
            mp.setOnErrorListener { _, _, _ -> releasePlayer(); true }
            mp.setDataSource(url)
            mp.prepareAsync()
        } catch (_: Exception) {
            releasePlayer()
        }
    }

    /** Stops the audio and says where it got to, so the page can carry on from there. */
    fun stopAudio(): String {
        val mp = player
        val out = JSONObject()
        if (mp == null) {
            out.put("pos", -1).put("playing", true).put("ended", false)
        } else {
            val pos = try { mp.currentPosition } catch (_: Exception) { -1 }
            out.put("pos", pos).put("playing", isNativePlaying()).put("ended", ended)
        }
        releasePlayer()
        pageSaysPlaying = true
        handler.post { render(true) }
        return out.toString()
    }

    private fun releasePlayer() {
        player?.let { try { it.release() } catch (_: Exception) {} }
        player = null
        focusListener?.let {
            @Suppress("DEPRECATION")
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocus(it)
        }
        focusListener = null
    }

    override fun onDestroy() {
        handler.removeCallbacks(stopLater)
        handler.removeCallbacks(letWakeGo)
        releasePlayer()
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "playback"
        const val ACTION_TOGGLE = "app.gaday.downloader.PLAYBACK_TOGGLE"
        const val ACTION_PREV = "app.gaday.downloader.PLAYBACK_PREV"
        const val ACTION_NEXT = "app.gaday.downloader.PLAYBACK_NEXT"

        @Volatile var instance: PlaybackService? = null
        val audioActive: Boolean get() = instance?.player != null
    }
}
