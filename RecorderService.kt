package com.replayclip

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class Sample(val pts: Long, val flags: Int, val data: ByteArray)

class Snap(
    val v: List<Sample>,
    val a: List<Sample>,
    val vf: MediaFormat?,
    val af: MediaFormat?
)

/**
 * Grava a tela continuamente, guarda só os últimos segundos na memória (buffer circular
 * de quadros já codificados) e, quando pedido, escreve um MP4 com o trecho final.
 */
class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.replayclip.START"
        const val ACTION_SAVE = "com.replayclip.SAVE"
        const val ACTION_STOP = "com.replayclip.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val CHANNEL = "rec"
        const val MAX_SECS = 60

        @Volatile
        var running = false
    }

    private val lock = Any()
    private val video = ArrayDeque<Sample>()
    private val audio = ArrayDeque<Sample>()
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var overlay: View? = null
    private var clipSecs = 15
    private var wakeLock: PowerManager.WakeLock? = null
    private val ui = Handler(Looper.getMainLooper())

    // Manutenção só impede NOVAS gravações; não derruba quem já está gravando.
    private val maintenanceListener: () -> Unit = { }

    override fun onCreate() {
        super.onCreate()
        MaintenanceMonitor.addListener(maintenanceListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_SAVE -> saveClip()
            ACTION_STOP -> stopAll()
            null -> {
                // O Android matou o processo e recriou o serviço. A permissão de captura de tela
                // não sobrevive a isso, então avisa para abrir o app e gravar de novo.
                if (!running) notifyEnded("O Android fechou o app. Abra e toque em Iniciar.")
            }
        }
        // Se o serviço foi iniciado sem gravação ativa (ex.: botão "Salvar" depois de parar), encerra.
        if (!running) stopSelf()
        return START_STICKY
    }

    // Tirar o app dos recentes NÃO para a gravação: só o botão "Parar" para.
    override fun onTaskRemoved(rootIntent: Intent?) {
        // intencionalmente vazio
    }

    override fun onDestroy() {
        MaintenanceMonitor.removeListener(maintenanceListener)
        running = false
        releaseWakeLock()
        super.onDestroy()
    }

    private fun releaseWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (e: Exception) { }
        wakeLock = null
    }

    // Aviso fixo na barra para você saber que a gravação parou (e por quê).
    private fun notifyEnded(msg: String) {
        toast(msg)
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("end", "Avisos", NotificationManager.IMPORTANCE_DEFAULT)
            )
            nm.notify(
                2,
                Notification.Builder(this, "end")
                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                    .setContentTitle("Cold Clipador parou de gravar")
                    .setContentText(msg)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (e: Exception) { }
    }

    private fun toast(msg: String) {
        ui.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    private fun buildNotification(): Notification {
        fun pi(action: String, code: Int): PendingIntent = PendingIntent.getService(
            this, code,
            Intent(this, RecorderService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val save = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_save), "Salvar clipe", pi(ACTION_SAVE, 1)
        ).build()
        val stop = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Parar", pi(ACTION_STOP, 2)
        ).build()
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Cold Clipador gravando")
            .setContentText("Toque em “Salvar clipe” para guardar os últimos segundos")
            .addAction(save)
            .addAction(stop)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }

    @Suppress("DEPRECATION")
    private fun start(i: Intent) {
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        clipSecs = prefs.getInt("secs", 15)
        val landscape = prefs.getBoolean("landscape", true)
        val hasAudioPerm =
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val wantMic = prefs.getBoolean("mic", false) && hasAudioPerm

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Gravação", NotificationManager.IMPORTANCE_LOW))
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (hasAudioPerm) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        // Sempre chamar startForeground logo, senão o Android derruba o app (ForegroundServiceDidNotStart).
        startForeground(1, buildNotification(), type)
        // Em manutenção: não começa a gravar.
        if (MaintenanceMonitor.active) {
            stopAll()
            return
        }
        if (running) return

        // Mantém a CPU ligada com a tela apagada / jogo pesado em primeiro plano.
        releaseWakeLock()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "replayclip:rec")
            .apply { setReferenceCounted(false); acquire() }

        try {
            val data = i.getParcelableExtra<Intent>(EXTRA_DATA)!!
            val mgr = getSystemService(MediaProjectionManager::class.java)
            val proj = mgr.getMediaProjection(i.getIntExtra(EXTRA_CODE, 0), data)
            projection = proj
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (running) notifyEnded("O Android encerrou a captura de tela.")
                    stopAll()
                }
            }, ui)

            synchronized(lock) {
                video.clear(); audio.clear(); videoFormat = null; audioFormat = null
            }

            // Tamanho do vídeo: lado curto 720 px, proporção igual à da tela
            val dm = resources.displayMetrics
            val longSide = max(dm.widthPixels, dm.heightPixels)
            val shortSide = min(dm.widthPixels, dm.heightPixels)
            val vShort = 720
            val vLong = (longSide * 720f / shortSide).toInt() / 16 * 16
            val w = if (landscape) vLong else vShort
            val h = if (landscape) vShort else vLong

            val vfmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            vfmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            vfmt.setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            vfmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            vfmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            vfmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(vfmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = enc.createInputSurface()
            enc.start()

            display = proj.createVirtualDisplay(
                "replayclip", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )

            running = true

            Thread {
                val info = MediaCodec.BufferInfo()
                try {
                    while (running) {
                        val idx = enc.dequeueOutputBuffer(info, 100_000)
                        if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            synchronized(lock) { videoFormat = enc.outputFormat }
                        } else if (idx >= 0) {
                            val buf = enc.getOutputBuffer(idx)
                            if (buf != null && info.size > 0 &&
                                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            ) {
                                val bytes = ByteArray(info.size)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                buf.get(bytes)
                                addSample(video, Sample(info.presentationTimeUs, info.flags, bytes))
                            }
                            enc.releaseOutputBuffer(idx, false)
                        }
                    }
                } catch (e: Exception) {
                    if (running) {
                        notifyEnded("Erro na gravação: ${e.message}")
                        ui.post { stopAll() }
                    }
                } finally {
                    try { enc.stop(); enc.release() } catch (e: Exception) { }
                    try { surface.release() } catch (e: Exception) { }
                }
            }.start()

            if (hasAudioPerm) {
                Thread { audioLoop(proj, wantMic) }.start()
            }

            addOverlay()
            toast("Gravando. Abra o jogo e use o botão ou a notificação para salvar.")
        } catch (e: Exception) {
            toast("Não foi possível iniciar: ${e.message}")
            stopAll()
        }
    }

    private fun addSample(q: ArrayDeque<Sample>, s: Sample) {
        synchronized(lock) {
            q.addLast(s)
            val cutoff = s.pts - (clipSecs + 5) * 1_000_000L
            while (q.isNotEmpty() && q.first().pts < cutoff) q.removeFirst()
        }
    }

    // Áudio interno (Android 10+) e, se escolhido, microfone, misturados e codificados em AAC.
    private fun audioLoop(proj: MediaProjection, wantMic: Boolean) {
        val rate = 44100
        var sys: AudioRecord? = null
        var mic: AudioRecord? = null
        var aenc: MediaCodec? = null
        try {
            val stereo = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            sys = AudioRecord.Builder()
                .setAudioFormat(stereo)
                .setBufferSizeInBytes(minBuf * 4)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (wantMic) {
                val mono = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                val monoMin = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                mic = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(mono)
                    .setBufferSizeInBytes(monoMin * 4)
                    .build()
            }

            val afmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2)
            afmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            afmt.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            afmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(afmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            aenc = enc

            sys.startRecording()
            mic?.startRecording()

            val chunk = 2048                       // 1024 quadros estéreo
            val sBuf = ShortArray(chunk)
            val mBuf = ShortArray(chunk / 2)
            val info = MediaCodec.BufferInfo()
            var frames = 0L
            var base = -1L

            while (running) {
                val n = sys.read(sBuf, 0, chunk)
                if (n < 0) { toast("O áudio parou (código $n)"); break }
                if (n == 0) continue
                val frameCount = n / 2

                if (mic != null) {
                    val m = mic.read(mBuf, 0, frameCount)
                    for (k in 0 until m) {
                        sBuf[2 * k] = (sBuf[2 * k] + mBuf[k]).coerceIn(-32768, 32767).toShort()
                        sBuf[2 * k + 1] = (sBuf[2 * k + 1] + mBuf[k]).coerceIn(-32768, 32767).toShort()
                    }
                }

                if (base < 0) base = System.nanoTime() / 1000 - frameCount * 1_000_000L / rate
                val pts = base + frames * 1_000_000L / rate
                frames += frameCount

                val ii = enc.dequeueInputBuffer(10_000)
                if (ii >= 0) {
                    val ib = enc.getInputBuffer(ii)!!
                    ib.clear()
                    ib.order(ByteOrder.nativeOrder())
                    ib.asShortBuffer().put(sBuf, 0, n)
                    enc.queueInputBuffer(ii, 0, n * 2, pts, 0)
                }

                while (true) {
                    val o = enc.dequeueOutputBuffer(info, 0)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { audioFormat = enc.outputFormat }
                    } else if (o >= 0) {
                        val ob = enc.getOutputBuffer(o)
                        if (ob != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            val bytes = ByteArray(info.size)
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            ob.get(bytes)
                            addSample(audio, Sample(info.presentationTimeUs, info.flags, bytes))
                        }
                        enc.releaseOutputBuffer(o, false)
                    } else {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            toast("Sem áudio: ${e.message}")
        } finally {
            try { sys?.stop(); sys?.release() } catch (e: Exception) { }
            try { mic?.stop(); mic?.release() } catch (e: Exception) { }
            try { aenc?.stop(); aenc?.release() } catch (e: Exception) { }
        }
    }

    private fun saveClip() {
        if (!running) {
            toast("Comece a gravar primeiro.")
            return
        }
        val snap = synchronized(lock) {
            Snap(video.toList(), audio.toList(), videoFormat, audioFormat)
        }
        toast("Salvando clipe…")
        Thread { writeClip(snap) }.start()
    }

    private fun writeClip(s: Snap) {
        try {
            val vf = s.vf
            if (vf == null || s.v.isEmpty()) {
                toast("O buffer ainda está vazio. Tente de novo.")
                return
            }
            val key = MediaCodec.BUFFER_FLAG_KEY_FRAME
            val target = s.v.last().pts - clipSecs * 1_000_000L
            var start = s.v.indexOfLast { it.pts <= target && (it.flags and key) != 0 }
            if (start < 0) start = s.v.indexOfFirst { (it.flags and key) != 0 }
            if (start < 0) {
                toast("O buffer ainda está vazio. Tente de novo.")
                return
            }
            val t0 = s.v[start].pts
            val vs = s.v.subList(start, s.v.size)
            val af = s.af
            val aSamples = if (af != null) s.a.filter { it.pts >= t0 } else emptyList()

            val name = "clipe_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date()) + ".mp4"
            val values = ContentValues()
            values.put(MediaStore.Video.Media.DISPLAY_NAME, name)
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            values.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ReplayClip")
            values.put(MediaStore.Video.Media.IS_PENDING, 1)
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!

            contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val vt = mux.addTrack(vf)
                val at = if (af != null && aSamples.isNotEmpty()) mux.addTrack(af) else -1
                mux.start()
                val info = MediaCodec.BufferInfo()
                var i = 0
                var j = 0
                val aList = if (at >= 0) aSamples else emptyList()
                while (i < vs.size || j < aList.size) {
                    val takeVideo = j >= aList.size || (i < vs.size && vs[i].pts <= aList[j].pts)
                    val smp = if (takeVideo) vs[i++] else aList[j++]
                    info.set(0, smp.da
