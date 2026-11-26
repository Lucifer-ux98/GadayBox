package app.gaday.downloader

import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

class GadayApp : Application() {

    lateinit var backend: Backend
        private set

    val mediaServer: LocalMediaServer by lazy { LocalMediaServer(backend) }

    private val main = Handler(Looper.getMainLooper())
    private val stopRunnable = Runnable {
        if (!backend.hasActiveJobs()) {
            stopService(Intent(this, DownloadService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        backend = Backend(this)

        // Keep the process alive (with a notification) while downloads are running.
        backend.onActiveChanged = { active ->
            main.post {
                if (active) {
                    main.removeCallbacks(stopRunnable)
                    try {
                        ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java))
                    } catch (_: Exception) {
                        // not allowed while in the background; downloads still run while the app is open
                    }
                } else {
                    main.postDelayed(stopRunnable, 3000)
                }
            }
        }
        backend.startEngine()
    }
}
