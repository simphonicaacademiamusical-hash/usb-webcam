package com.usbwebcam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var rotate: Button
    private lateinit var switchCam: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
        }
        toggle = Button(this)
        rotate = Button(this)
        switchCam = Button(this)
        layout.addView(status)
        layout.addView(toggle)
        layout.addView(rotate)
        layout.addView(switchCam)
        setContentView(layout)

        toggle.setOnClickListener {
            if (StreamService.running) stopStream() else startWithPermissions()
        }
        rotate.setOnClickListener {
            StreamService.extraRotation = (StreamService.extraRotation + 90) % 360
            refresh()
        }
        switchCam.setOnClickListener {
            StreamService.useFront = !StreamService.useFront
            if (StreamService.running) {
                startService(
                    Intent(this, StreamService::class.java).setAction(StreamService.ACTION_SWITCH)
                )
            }
            refresh()
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val on = StreamService.running
        toggle.text = if (on) "Parar transmissão" else "Iniciar transmissão"
        rotate.text = "Girar imagem (${StreamService.extraRotation}°)"
        switchCam.text = if (StreamService.useFront) "Câmera: frontal (trocar)" else "Câmera: traseira (trocar)"
        status.text = if (on) {
            "Transmitindo na porta ${StreamService.PORT}.\n\nNo PC, rode:\nadb forward tcp:${StreamService.PORT} tcp:${StreamService.PORT}"
        } else {
            "Parado.\n\nConecte o cabo USB, ative a depuração USB e toque em Iniciar."
        }
    }

    private fun startWithPermissions() {
        val needed = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startStream() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val camOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (camOk && micOk) {
            startStream()
        } else {
            status.text = "Permissões de câmera e microfone são necessárias."
        }
    }

    private fun startStream() {
        startForegroundService(Intent(this, StreamService::class.java))
        toggle.postDelayed({ refresh() }, 400)
    }

    private fun stopStream() {
        stopService(Intent(this, StreamService::class.java))
        toggle.postDelayed({ refresh() }, 400)
    }
}