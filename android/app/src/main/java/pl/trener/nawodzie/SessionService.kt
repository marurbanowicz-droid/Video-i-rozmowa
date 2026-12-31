package pl.trener.nawodzie

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService

/**
 * Usługa pierwszoplanowa: trzyma sesję przy życiu w tle i przy zgaszonym ekranie
 * (mikrofon, rozmowa, a u trenera także kamera i nagrywanie).
 */
class SessionService : LifecycleService() {
    companion object {
        const val CHANNEL = "session"
        private const val ID = 7
        @Volatile var running = false; private set

        /** [camera] – czy jest zgoda na kamerę (bez niej usługa nie może zadeklarować typu „kamera”). */
        fun start(ctx: Context, coach: Boolean, camera: Boolean) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, SessionService::class.java).putExtra("coach", coach).putExtra("camera", camera))

        fun refresh(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, SessionService::class.java).setAction("REFRESH"))
        }

        /** Kończy sesję: zatrzymuje nagrywanie, rozłącza, zamyka usługę. */
        fun endSession(ctx: Context) {
            val app = ctx.applicationContext
            val wasRec = CamRec.recording != null
            CamRec.stopRec()
            VoiceNote.stop(app)   // niedokończona notatka też zostaje zapisana
            Prefs.clearSession()
            Prefs.lastSession = System.currentTimeMillis()
            Engine.stop()
            if (wasRec && running) try { app.startService(Intent(app, SessionService::class.java).setAction("SAVING")) } catch (_: Exception) {}
            // usługa zostaje przy życiu, dopóki nagranie nie zostanie zapisane w Galerii – system nie zabije aplikacji w połowie zapisu
            val t0 = android.os.SystemClock.elapsedRealtime()
            val stopper = object : Runnable {
                override fun run() {
                    if (Engine.active) return   // w międzyczasie zaczęła się nowa sesja – usługa jest jej potrzebna
                    val busy = CamRec.recording != null || CamRec.muxing || VoiceNote.processing
                    if (busy && android.os.SystemClock.elapsedRealtime() - t0 < 15 * 60_000) { mainHandler.postDelayed(this, 500); return }
                    app.stopService(Intent(app, SessionService::class.java))
                }
            }
            mainHandler.postDelayed(stopper, 700)
            mainHandler.postDelayed({ StandbyService.ensure(app) }, 2000)
        }
    }

    private var wl: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var coach = false
    private var camera = false
    private val ui = Engine.Ui { updateNotification() }
    private val budgetR = object : Runnable { override fun run() { Budget.tick(this@SessionService); mainHandler.postDelayed(this, 15_000) } }

    private val micR = object : Runnable { override fun run() { MicWatch.tick(this@SessionService); mainHandler.postDelayed(this, 2_000) } }

    override fun onCreate() {
        super.onCreate()
        CpuDiag.startSampling()
        running = true
        Engine.addUi(ui)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            "STOP" -> { endSession(this); return START_NOT_STICKY }
            "QUIT" -> { AppExit.quit(this); return START_NOT_STICKY }
            "REC" -> { if (CamRec.recording != null) CamRec.stopRec() else CamRec.startRec(this); return START_NOT_STICKY }
            "REFRESH" -> { updateNotification(); return START_NOT_STICKY }
            "SAVING" -> {
                getSystemService(android.app.NotificationManager::class.java).notify(ID, NotificationCompat.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notif).setContentTitle("Trener na wodzie")
                    .setContentText("Zapisuję nagranie w Galerii…").setOngoing(true).setOnlyAlertOnce(true).setProgress(0, 0, true).build())
                return START_NOT_STICKY
            }
        }
        coach = intent?.getBooleanExtra("coach", false) ?: false
        camera = intent?.getBooleanExtra("camera", false) ?: false
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 30) {
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or (if (camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
            startForeground(ID, n, type)
        } else startForeground(ID, n)
        acquireLocks()
        Controls.start(this)
        if (coach && camera) { CamRec.bind(this, this); mainHandler.removeCallbacks(budgetR); mainHandler.postDelayed(budgetR, 1500) }
        if (coach) { mainHandler.removeCallbacks(micR); mainHandler.postDelayed(micR, 2_000) }
        return START_NOT_STICKY
    }

    private fun acquireLocks() {
        if (wl == null) wl = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TrenerNaWodzie:session").apply { setReferenceCounted(false); acquire(10 * 60 * 60 * 1000L) }
        if (wifi == null) try {
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TrenerNaWodzie:wifi").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
    }

    private fun pi(action: String, code: Int) = PendingIntent.getService(this, code,
        Intent(this, SessionService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, if (coach) CoachActivity::class.java else AthleteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = if (coach) {
            val on = Engine.athletesView.count { it.status == "online" }
            (if (CamRec.recording != null) "● Nagrywanie · " else "") + "Zawodnicy online: $on · ${fmtBytes(Engine.bytesSent + Engine.bytesRecv)}"
        } else Engine.athStatus.ifEmpty { "Połączenie z trenerem" }
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(if (coach) "Sesja trenera – ${if (Engine.role == Engine.Role.COACH) Prefs.currentRoom().name else Engine.athRoomName.ifEmpty { "Pokój" }}" else "Trener na wodzie")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (coach && camera) b.addAction(0, if (CamRec.recording != null) "⏹ Stop nagrywania" else "⏺ Nagrywaj", pi("REC", 1))
        b.addAction(0, "Zakończ", pi("STOP", 2))
        b.addAction(0, "Zamknij aplikację", pi("QUIT", 3))
        return b.build()
    }

    private var lastText = ""
    private fun updateNotification() {
        if (!running || Engine.role == Engine.Role.NONE) return
        val n = buildNotification()
        val key = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString() + n.actions?.size
        if (key == lastText) return
        lastText = key
        getSystemService(android.app.NotificationManager::class.java).notify(ID, n)
    }

    override fun onDestroy() {
        Engine.removeUi(ui)
        mainHandler.removeCallbacks(budgetR); mainHandler.removeCallbacks(micR)
        Controls.stop()
        running = false
        if (coach) CamRec.unbind()
        try { wl?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        wl = null; wifi = null
        super.onDestroy()
    }
}
