package com.pujosumantri.jejakcahaya

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var resultView: ImageView
    private lateinit var txtStatus: TextView
    private lateinit var btnMode: TextView
    private lateinit var btnDuration: TextView
    private lateinit var btnDelay: TextView
    private lateinit var btnRes: TextView
    private lateinit var btnLock: TextView
    private lateinit var btnShutter: ImageButton
    private lateinit var btnGallery: ImageView
    private lateinit var seekEv: SeekBar
    private lateinit var txtEv: TextView

    private lateinit var analysisExecutor: ExecutorService
    private val handler = Handler(Looper.getMainLooper())
    private val stacker = Stacker()

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageAnalysis: ImageAnalysis? = null

    // Pengaturan
    private var mode = Stacker.Mode.TRAIL
    private val durations = intArrayOf(0, 5, 10, 15, 20, 30, 60, 120) // 0 = manual
    private var durIndex = 2
    private val delays = intArrayOf(0, 2, 5)
    private var delayIndex = 1
    private var fullHd = true
    private var aeLocked = false

    // Status
    @Volatile private var recording = false
    private var counting = false
    private var startMs = 0L
    private var lastUri: Uri? = null
    private var targetRotation = Surface.ROTATION_0

    private val requestCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera()
            else txtStatus.text = "Izin kamera ditolak. Buka Pengaturan > Aplikasi > Jejak Cahaya > Izin."
        }

    private lateinit var orientationListener: OrientationEventListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        resultView = findViewById(R.id.resultView)
        txtStatus = findViewById(R.id.txtStatus)
        btnMode = findViewById(R.id.btnMode)
        btnDuration = findViewById(R.id.btnDuration)
        btnDelay = findViewById(R.id.btnDelay)
        btnRes = findViewById(R.id.btnRes)
        btnLock = findViewById(R.id.btnLock)
        btnShutter = findViewById(R.id.btnShutter)
        btnGallery = findViewById(R.id.btnGallery)
        seekEv = findViewById(R.id.seekEv)
        txtEv = findViewById(R.id.txtEv)

        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        analysisExecutor = Executors.newSingleThreadExecutor()

        btnMode.setOnClickListener {
            mode = if (mode == Stacker.Mode.TRAIL) Stacker.Mode.AVERAGE else Stacker.Mode.TRAIL
            refreshLabels(); showIdleTip()
        }
        btnDuration.setOnClickListener { durIndex = (durIndex + 1) % durations.size; refreshLabels() }
        btnDelay.setOnClickListener { delayIndex = (delayIndex + 1) % delays.size; refreshLabels() }
        btnRes.setOnClickListener {
            fullHd = !fullHd; refreshLabels(); bindCamera()
        }
        btnLock.setOnClickListener { aeLocked = !aeLocked; applyLock(); refreshLabels() }
        btnShutter.setOnClickListener { onShutter() }
        btnGallery.setOnClickListener { openGallery() }
        resultView.setOnClickListener {
            if (!recording) { resultView.visibility = View.GONE; showIdleTip() }
        }
        setupTapToFocus()

        seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                val cam = camera ?: return
                val range = cam.cameraInfo.exposureState.exposureCompensationRange
                val idx = range.lower + p
                if (fromUser) cam.cameraControl.setExposureCompensationIndex(idx)
                updateEvLabel(idx)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val rot = when (o) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rot != targetRotation && !recording) {
                    targetRotation = rot
                    imageAnalysis?.targetRotation = rot
                }
            }
        }

        refreshLabels()
        showIdleTip()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) startCamera() else requestCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
        if (counting) cancelCountdown()
        if (recording) stopRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
    }

    // ---------------- Kamera ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val size = if (fullHd) android.util.Size(1920, 1080) else android.util.Size(1280, 720)
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()

        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .build()
            )
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetRotation(targetRotation)
            .build()

        analysis.setAnalyzer(analysisExecutor) { image ->
            try {
                if (recording) {
                    stacker.add(image)
                    val n = stacker.frames
                    if (n == 1 || n % 12 == 0) {
                        val bmp = stacker.toBitmap(3)
                        if (bmp != null) runOnUiThread {
                            if (recording) resultView.setImageBitmap(bmp)
                        }
                    }
                }
            } catch (e: Throwable) {
                e.printStackTrace()
            } finally {
                image.close()
            }
        }

        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(
                this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis
            )
            imageAnalysis = analysis
            setupEvSeek()
            applyLock()
        } catch (e: Exception) {
            txtStatus.text = "Gagal membuka kamera: ${e.message}"
        }
    }

    private fun setupEvSeek() {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) {
            seekEv.isEnabled = false
            txtEv.text = "EV -"
            return
        }
        val range = state.exposureCompensationRange
        seekEv.max = range.upper - range.lower
        seekEv.progress = state.exposureCompensationIndex - range.lower
        updateEvLabel(state.exposureCompensationIndex)
    }

    private fun updateEvLabel(idx: Int) {
        val cam = camera ?: return
        val step = cam.cameraInfo.exposureState.exposureCompensationStep.toFloat()
        txtEv.text = String.format(Locale.US, "EV %+.1f", idx * step)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyLock() {
        val cam = camera ?: return
        try {
            val opts = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, aeLocked)
                .build()
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(opts)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTapToFocus() {
        previewView.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_UP) {
                val cam = camera
                if (cam != null && !recording) {
                    val point = previewView.meteringPointFactory.createPoint(ev.x, ev.y)
                    val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                        .setAutoCancelDuration(5, TimeUnit.SECONDS)
                        .build()
                    cam.cameraControl.startFocusAndMetering(action)
                    txtStatus.text = "Fokus diatur ke titik yang diketuk"
                }
                v.performClick()
            }
            true
        }
    }

    // ---------------- Rekam ----------------

    private fun onShutter() {
        when {
            recording -> stopRecording()
            counting -> cancelCountdown()
            else -> {
                if (camera == null) return
                val d = delays[delayIndex]
                if (d == 0) startRecording() else startCountdown(d)
            }
        }
    }

    private var countdownLeft = 0
    private val countdownTick = object : Runnable {
        override fun run() {
            if (!counting) return
            if (countdownLeft <= 0) {
                counting = false
                startRecording()
                return
            }
            txtStatus.text = "Mulai dalam $countdownLeft… jangan sentuh HP"
            countdownLeft--
            handler.postDelayed(this, 1000)
        }
    }

    private fun startCountdown(sec: Int) {
        counting = true
        countdownLeft = sec
        btnShutter.setBackgroundResource(R.drawable.shutter_rec)
        setSettingsEnabled(false)
        handler.post(countdownTick)
    }

    private fun cancelCountdown() {
        counting = false
        handler.removeCallbacks(countdownTick)
        btnShutter.setBackgroundResource(R.drawable.shutter_idle)
        setSettingsEnabled(true)
        showIdleTip()
    }

    private fun startRecording() {
        val m = mode
        analysisExecutor.execute { stacker.reset(m) }
        recording = true
        startMs = System.currentTimeMillis()
        resultView.setImageDrawable(null)
        resultView.visibility = View.VISIBLE
        btnShutter.setBackgroundResource(R.drawable.shutter_rec)
        setSettingsEnabled(false)
        handler.post(recordTick)
    }

    private val recordTick = object : Runnable {
        override fun run() {
            if (!recording) return
            val elapsed = (System.currentTimeMillis() - startMs) / 1000
            val dur = durations[durIndex]
            val target = if (dur == 0) "manual" else fmt(dur.toLong())
            txtStatus.text = "● MEREKAM ${fmt(elapsed)} / $target  •  ${stacker.frames} frame"
            if (dur > 0 && elapsed >= dur) {
                stopRecording()
                return
            }
            handler.postDelayed(this, 250)
        }
    }

    private fun stopRecording() {
        recording = false
        handler.removeCallbacks(recordTick)
        btnShutter.setBackgroundResource(R.drawable.shutter_idle)
        btnShutter.isEnabled = false
        txtStatus.text = "Menyimpan…"
        analysisExecutor.execute {
            val frames = stacker.frames
            val bmp = stacker.toBitmap(1)
            var uri: Uri? = null
            var err: String? = null
            if (bmp != null) {
                try { uri = saveJpeg(bmp) } catch (e: Exception) { err = e.message }
            }
            val thumb = bmp?.let {
                Bitmap.createScaledBitmap(it, it.width / 8, it.height / 8, true)
            }
            runOnUiThread {
                btnShutter.isEnabled = true
                setSettingsEnabled(true)
                when {
                    bmp == null -> {
                        resultView.visibility = View.GONE
                        txtStatus.text = "Tidak ada frame terekam. Coba lagi."
                    }
                    uri == null -> txtStatus.text = "Gagal menyimpan: $err"
                    else -> {
                        lastUri = uri
                        resultView.setImageBitmap(bmp)
                        btnGallery.setImageBitmap(thumb)
                        txtStatus.text = "Tersimpan ($frames frame) di Galeri › JejakCahaya\nKetuk foto untuk kembali ke kamera"
                    }
                }
            }
        }
    }

    private fun saveJpeg(bmp: Bitmap): Uri {
        val name = "JejakCahaya_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/JejakCahaya")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore menolak file")
        resolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
        } ?: throw IllegalStateException("Tidak bisa menulis file")
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }

    private fun openGallery() {
        val uri = lastUri
        try {
            val intent = if (uri != null) {
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Tidak ada aplikasi galeri", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- UI ----------------

    private fun refreshLabels() {
        btnMode.text = if (mode == Stacker.Mode.TRAIL) "Jejak Cahaya" else "Air Halus"
        val d = durations[durIndex]
        btnDuration.text = if (d == 0) "Manual" else if (d >= 60) "${d / 60} mnt" else "$d dtk"
        btnDelay.text = "Tunda ${delays[delayIndex]}"
        btnRes.text = if (fullHd) "1080p" else "720p"
        btnLock.text = if (aeLocked) "AE Terkunci" else "Kunci AE"
        btnLock.setBackgroundResource(if (aeLocked) R.drawable.pill_on else R.drawable.pill_bg)
        btnLock.setTextColor(if (aeLocked) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
    }

    private fun showIdleTip() {
        txtStatus.text = if (mode == Stacker.Mode.TRAIL)
            "Jejak Cahaya: lampu yang bergerak jadi garis.\nPasang HP di tripod, geser EV ke minus agar latar gelap."
        else
            "Air Halus: rata-rata frame, air/awan jadi lembut & noise turun.\nWajib tripod."
    }

    private fun setSettingsEnabled(on: Boolean) {
        val a = if (on) 1f else 0.4f
        for (v in listOf(btnMode, btnDuration, btnDelay, btnRes)) {
            v.isEnabled = on; v.alpha = a
        }
    }

    private fun fmt(s: Long) = String.format(Locale.US, "%02d:%02d", s / 60, s % 60)
}
