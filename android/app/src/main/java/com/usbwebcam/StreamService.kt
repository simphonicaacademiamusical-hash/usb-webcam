package com.usbwebcam

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Protocolo (por TCP, porta 5000), repetido continuamente:
 *   [1 byte tipo][4 bytes tamanho, big-endian][payload]
 *   tipo 1 = quadro de vídeo em JPEG
 *   tipo 2 = áudio PCM 16-bit, mono, 48000 Hz, little-endian
 */
class StreamService : LifecycleService() {

    companion object {
        @Volatile var running = false
        @Volatile var extraRotation = 0
        @Volatile var useFront = false
        @Volatile var resolutionIndex = 1
        @Volatile var qualityIndex = 1
        val RESOLUTIONS = listOf(
            "360p" to Size(640, 360),
            "720p" to Size(1280, 720),
            "1080p" to Size(1920, 1080)
        )
        val QUALITIES = listOf(60, 80, 95)
        const val ACTION_SWITCH = "com.usbwebcam.SWITCH"
        const val PORT = 5000
        const val TYPE_VIDEO = 1
        const val TYPE_AUDIO = 2
        private const val CHANNEL_ID = "stream"
        private const val SAMPLE_RATE = 48000
    }

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val writeLock = Any()
    private var client: Socket? = null
    private var output: DataOutputStream? = null
    private var serverSocket: ServerSocket? = null
    private var audioRecord: AudioRecord? = null
    private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var audioActive = false
    private val jpegBuffer = ByteArrayOutputStream(256 * 1024)

    override fun onCreate() {
        super.onCreate()
        running = true
        startAsForeground()
        startServer()
        startCamera()
        startAudio()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_SWITCH) bindCamera()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Transmissão", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("USB Webcam")
            .setContentText("Transmitindo câmera e microfone na porta $PORT")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(pi)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                1, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(1, notification)
        }
    }

    private fun startServer() {
        Thread {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT))
                serverSocket = ss
                while (!ss.isClosed) {
                    val s = ss.accept()
                    s.tcpNoDelay = true
                    synchronized(writeLock) {
                        closeClient()
                        client = s
                        output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun closeClient() {
        try { client?.close() } catch (_: Exception) {}
        client = null
        output = null
    }

    private fun send(type: Int, data: ByteArray, length: Int) {
        synchronized(writeLock) {
            val o = output ?: return
            try {
                o.writeByte(type)
                o.writeInt(length)
                o.write(data, 0, length)
                o.flush()
            } catch (_: Exception) {
                closeClient()
            }
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val analysis = ImageAnalysis.Builder()
            .setTargetResolution(RESOLUTIONS[resolutionIndex].second)
            .setTargetRotation(Surface.ROTATION_90)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(analysisExecutor) { image -> processImage(image) }
        val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA
                       else CameraSelector.DEFAULT_BACK_CAMERA
        provider.unbindAll()
        try {
            provider.bindToLifecycle(this, selector, analysis)
        } catch (_: Exception) {
        }
    }

    private fun processImage(image: ImageProxy) {
        try {
            if (output == null) return // ninguém conectado: não gasta processamento
            var bmp = image.toBitmap()
            val deg = (image.imageInfo.rotationDegrees + extraRotation) % 360
            if (deg != 0) {
                val m = Matrix().apply { postRotate(deg.toFloat()) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                bmp.recycle()
                bmp = rotated
            }
            jpegBuffer.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, QUALITIES[qualityIndex], jpegBuffer)
            bmp.recycle()
            val bytes = jpegBuffer.toByteArray()
            send(TYPE_VIDEO, bytes, bytes.size)
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudio() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val chunk = SAMPLE_RATE / 50 * 2 // 20 ms de áudio
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, chunk * 4)
        )
        audioRecord = record
        record.startRecording()
        audioActive = true
        Thread {
            val buf = ByteArray(chunk)
            while (audioActive) {
                val n = record.read(buf, 0, buf.size)
                if (n > 0) send(TYPE_AUDIO, buf, n)
            }
        }.start()
    }

    override fun onDestroy() {
        running = false
        audioActive = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        synchronized(writeLock) { closeClient() }
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}