package com.vocaltrace.android.engine

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vocaltrace.android.MainActivity
import com.vocaltrace.android.R
import kotlin.math.abs

internal object PlaybackCaptureBridge {
    @Volatile var active: Boolean = false
        private set

    @Volatile var lastDataTimeSec: Double = 0.0
        private set

    @Volatile var nonZeroSampleSeen: Boolean = false
        private set

    @Volatile private var processor = LivePitchProcessor()
    @Volatile private var resampler: LoopbackResampler? = null

    @Volatile var vocalFocus: Boolean = false
        set(value) {
            field = value
            resampler?.vocalFocus = value
        }

    @Volatile var onExternalStop: ((String?) -> Unit)? = null

    val currentMidi: Float get() = processor.lastMidi
    val inputLevel: Float get() = processor.inputLevel

    fun drainFrames(out: MutableList<LivePitchFrame>) {
        processor.drain(out)
    }

    internal fun beginSession(proc: LivePitchProcessor, rs: LoopbackResampler) {
        processor = proc
        resampler = rs
        nonZeroSampleSeen = false
        lastDataTimeSec = System.nanoTime() / 1_000_000_000.0
        active = true
    }

    internal fun markPacket(hasSignal: Boolean, nowSec: Double) {
        lastDataTimeSec = nowSec
        if (hasSignal) nonZeroSampleSeen = true
    }

    internal fun endSession(notifyCallback: Boolean, message: String?) {
        val wasActive = active
        active = false
        resampler = null
        processor = LivePitchProcessor()
        lastDataTimeSec = 0.0
        if (notifyCallback && (wasActive || message != null)) {
            onExternalStop?.invoke(message)
        }
    }
}

class PlaybackCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null
    @Volatile private var running = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture(notifyCallback = false, message = null)
            stopSelf()
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            PlaybackCaptureBridge.endSession(true, "手机内录需要 Android 10 及以上系统。")
            stopSelf()
            return START_NOT_STICKY
        }

        ensureNotificationChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Throwable) {
            PlaybackCaptureBridge.endSession(true, "无法启动内录前台服务：${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        val focus = intent?.getBooleanExtra(EXTRA_VOCAL_FOCUS, false) ?: false

        if (resultData == null) {
            stopCapture(notifyCallback = true, message = "未获取到系统内录授权令牌。")
            stopSelf()
            return START_NOT_STICKY
        }

        startCaptureApi29(resultCode, resultData, focus)
        return START_NOT_STICKY
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun startCaptureApi29(resultCode: Int, resultData: Intent, vocalFocus: Boolean) {
        stopCapture(notifyCallback = false, message = null)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val mp = try {
            mpm?.getMediaProjection(resultCode, resultData)
        } catch (e: Throwable) {
            stopCapture(notifyCallback = true, message = "获取内录授权失败：${e.message}")
            stopSelf()
            return
        }
        if (mp == null) {
            stopCapture(notifyCallback = true, message = "无法创建系统内录会话，请重新授权。")
            stopSelf()
            return
        }

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture(notifyCallback = true, message = "系统已停止音频内录授权。")
                stopSelf()
            }
        }
        projection = mp
        projectionCallback = cb
        mp.registerCallback(cb, mainHandler)

        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (e: Throwable) {
            stopCapture(notifyCallback = true, message = "初始化内录配置失败：${e.message}")
            stopSelf()
            return
        }

        val captureRate = 48000
        val minBuf = AudioRecord.getMinBufferSize(
            captureRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3840)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(captureRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val ar = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Throwable) {
            stopCapture(notifyCallback = true, message = "无法创建系统音频内录器：${e.message}")
            stopSelf()
            return
        }

        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            stopCapture(notifyCallback = true, message = "系统音频内录器初始化失败。")
            stopSelf()
            return
        }

        val proc = LivePitchProcessor()
        val rs = LoopbackResampler(captureRate, 2, proc, vocalFocus)
        PlaybackCaptureBridge.vocalFocus = vocalFocus
        PlaybackCaptureBridge.beginSession(proc, rs)

        audioRecord = ar
        running = true
        try {
            ar.startRecording()
        } catch (e: Throwable) {
            stopCapture(notifyCallback = true, message = "启动内录失败：${e.message}")
            stopSelf()
            return
        }

        readerThread = Thread({
            val buf = ShortArray(960 * 2) // 20 ms stereo @ 48 kHz
            while (running) {
                val n = ar.read(buf, 0, buf.size)
                if (n < 0) {
                    if (running) {
                        mainHandler.post {
                            stopCapture(notifyCallback = true, message = "内录音频流已中断（错误码 $n）。")
                            stopSelf()
                        }
                    }
                    break
                }
                if (n == 0) continue
                var hasSignal = false
                var i = 0
                while (i < n) {
                    if (abs(buf[i].toInt()) > 8) {
                        hasSignal = true
                        break
                    }
                    i += 4
                }
                val nowSec = System.nanoTime() / 1_000_000_000.0
                PlaybackCaptureBridge.markPacket(hasSignal, nowSec)
                rs.pushPcm16(buf, n, nowSec)
            }
        }, "VocalTrace-Loopback").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun stopCapture(notifyCallback: Boolean, message: String?) {
        running = false
        val ar = audioRecord
        audioRecord = null
        try { ar?.stop() } catch (_: Exception) {}
        val t = readerThread
        readerThread = null
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(400) } catch (_: InterruptedException) {}
        }
        try { ar?.release() } catch (_: Exception) {}

        val mp = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        if (mp != null) {
            if (cb != null) {
                try { mp.unregisterCallback(cb) } catch (_: Exception) {}
            }
            try { mp.stop() } catch (_: Exception) {}
        }

        PlaybackCaptureBridge.endSession(notifyCallback, message)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        stopCapture(notifyCallback = false, message = null)
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "手机内录测音",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "实时识别系统播放音频的音高（仅处理音频，不录制屏幕）"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 1, openIntent, openFlags)

        val stopIntent = Intent(this, PlaybackCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(this, 2, stopIntent, openFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_vocaltrace)
            .setContentTitle("声迹 · 手机内录测音中")
            .setContentText("正在实时识别系统播放音频音高（仅音频，不录屏）")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    companion object {
        const val ACTION_START = "com.vocaltrace.android.action.LOOPBACK_START"
        const val ACTION_STOP = "com.vocaltrace.android.action.LOOPBACK_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_VOCAL_FOCUS = "vocal_focus"
        private const val CHANNEL_ID = "vocaltrace_loopback"
        private const val NOTIF_ID = 4109

        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        fun start(context: Context, resultCode: Int, resultData: Intent, vocalFocus: Boolean) {
            val intent = Intent(context, PlaybackCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_VOCAL_FOCUS, vocalFocus)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, PlaybackCaptureService::class.java))
            } catch (_: Exception) {}
        }
    }
}
