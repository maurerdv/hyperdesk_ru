package dev.hyperdesk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import dev.hyperdesk.shell.ShellClient

/**
 * Lets the pairing code be typed straight into a notification, so the system's pairing dialog (which closes as
 * soon as you leave it) can stay open. Runs as a foreground service so the app is not frozen while the user is
 * in Settings, and keeps the notification's text in step with what is happening.
 */
class PairingService : Service() {
    companion object {
        private const val CHANNEL = "setup"
        private const val ID = 41
        const val KEY_CODE = "code"
        const val ACTION_REPLY = "dev.hyperdesk.PAIR_REPLY"

        @Volatile var running = false
            private set

        @Volatile private var instance: PairingService? = null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, PairingService::class.java))
        }

        /** Force immediate notification update so the RemoteInput spinner clears right after reply. */
        fun refresh(ctx: Context) {
            instance?.forceNotify()
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var started = 0L
    private var lastText = ""
    private var finishedAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        running = true
        started = SystemClock.uptimeMillis()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Setup", NotificationManager.IMPORTANCE_HIGH))
        Adb.watchPairingPort(this)
        val initial = text()
        lastText = initial
        startForeground(ID, build(initial), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        handler.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY

    override fun onDestroy() {
        instance = null
        running = false
        handler.removeCallbacksAndMessages(null)
        Adb.stopWatching(this)
        super.onDestroy()
    }

    private fun done() = ShellClient.connected && Sys.canWrite(this) && Sys.flagsOn(this)

    private fun text(): String = when {
        done() -> "Настройка завершена. HyperDesk готов к работе."
        Adb.working && Adb.status.isNotEmpty() -> Adb.status
        Adb.working -> "Завершение настройки…"
        Adb.status.isNotEmpty() -> Adb.status
        Adb.pairingPort > 0 -> "Обнаружен диалог сопряжения (порт ${Adb.pairingPort}). Введите шестизначный код ниже."
        else -> "Откройте раздел «Беспроводная отладка» и нажмите «Привязать устройство с помощью кода сопряжения». Оставьте это диалоговое окно открытым."
    }

    fun forceNotify() {
        handler.post {
            val t = text()
            lastText = t
            getSystemService(NotificationManager::class.java).notify(ID, build(t))
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val t = text()
            if (t != lastText) {
                lastText = t
                getSystemService(NotificationManager::class.java).notify(ID, build(t))
            }
            val now = SystemClock.uptimeMillis()
            if (done() && finishedAt == 0L) finishedAt = now
            // Leave the result up briefly, and never linger for more than ten minutes.
            if ((finishedAt != 0L && now - finishedAt > 6000) || now - started > 10 * 60_000) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            handler.postDelayed(this, 700)
        }
    }

    private fun build(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra("guide", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("HyperDesk настройка")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (!done() && !Adb.working) {
            val reply = PendingIntent.getBroadcast(
                this, 1, Intent(this, PairingReceiver::class.java).setAction(ACTION_REPLY),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val label = if (Adb.pairingPort > 0) "6-значный код сопряжения" else "Код (или: код и порт)"
            val input = RemoteInput.Builder(KEY_CODE).setLabel(label).build()
            b.addAction(
                Notification.Action.Builder(null, "Введите код сопряжения", reply).addRemoteInput(input).build(),
            )
        }
        return b.build()
    }
}

/** Receives the code typed into the setup notification. */
class PairingReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != PairingService.ACTION_REPLY) return
        Prefs.init(ctx)
        val raw = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(PairingService.KEY_CODE)?.toString().orEmpty().trim()
        val parts = raw.split(Regex("\\D+")).filter { it.isNotEmpty() }
        val code = parts.firstOrNull().orEmpty()
        val manualPort = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val port = if (manualPort in 1..65535) manualPort else Adb.pairingPort

        when {
            code.length != 6 -> Adb.note("Код сопряжения состоит из шести цифр. Попробуйте ещё раз.")
            port <= 0 -> Adb.note("Порт не найден автоматически. Введите 6-значный код и 5-значный порт через пробел (например: 547129 40225).")
            else -> Adb.pair(ctx, port, code)
        }
        // Always update the notification immediately so the reply spinner stops spinning
        PairingService.refresh(ctx)
    }
}
