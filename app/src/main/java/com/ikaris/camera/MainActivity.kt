package com.ikaris.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaMetadataRetriever
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import java.io.OutputStream
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val thread = HandlerThread("camera").apply { start() }
    private val handler by lazy { Handler(thread.looper) }

    private lateinit var texture: TextureView
    private lateinit var previewBox: FrameLayout
    private lateinit var grid: Guides
    private lateinit var status: TextView
    private lateinit var timer: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var lensBar: LinearLayout
    private lateinit var shutterButton: View
    private lateinit var modeButton: TextView
    private lateinit var uiButton: TextView

    /** Which adjustment is open in the bottom panel. */
    private var open: String? = null
    private var pro = false
    private var chosenFps = 30
    private var bitrate = 80
    private var useAvc = false
    private var audioOn = true
    private var showGrid = false
    private var frames = 0
    private var recordStart = 0L
    private var lenses = listOf<String>()
    private var lens = 0
    private lateinit var chars: CameraCharacteristics
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var videoUri: Uri? = null
    private var videoFd: ParcelFileDescriptor? = null

    private var videoMode = false
    private var manual = false
    private var saveRaw = true
    private var sizeIndex = 0
    @Volatile private var recording = false
    private var busy = false
    private var opening = false
    private var resumed = false
    private var rotation = 0

    // Manual values, seeded from the last auto result
    private var iso = 400
    private var exposure = 20_000_000L
    private var focus = 0f
    private var redGain = 2f
    private var blueGain = 2f
    private var transform: ColorSpaceTransform? = null
    @Volatile private var lastResult: TotalCaptureResult? = null

    private var pendingRaw: Image? = null
    private var pendingResult: TotalCaptureResult? = null

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) rotation = ((o + 45) / 90 * 90) % 360
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lenses = findLenses()
        buildUi()
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) requestPermissions(needed, 1)
    }

    /** Listed cameras plus any unlisted IDs that still answer. */
    private fun findLenses(): List<String> {
        val ids = LinkedHashSet(manager.cameraIdList.toList())
        for (i in 0..15) {
            try {
                manager.getCameraCharacteristics("$i")
                ids.add("$i")
            } catch (_: Exception) {
            }
        }
        return ids.toList()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(value: String, size: Float = 13f, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun chip(value: String, selected: Boolean, onClick: () -> Unit) =
        label(value, 13f, if (selected) Color.BLACK else Color.WHITE).apply {
            background = rounded(if (selected) ACCENT else 0x66333333, 16)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), dp(3), dp(4), dp(3)) }
        }

    private fun shutterDrawable(): Drawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(4), Color.WHITE)
        }
        val core = GradientDrawable().apply {
            setColor(if (videoMode) RED else Color.WHITE)
            cornerRadius = dp(if (recording) 6 else 40).toFloat()
        }
        val inset = dp(if (recording) 22 else 9)
        return LayerDrawable(arrayOf<Drawable>(ring, core)).apply { setLayerInset(1, inset, inset, inset, inset) }
    }

    private fun buildUi() {
        texture = TextureView(this).also { it.surfaceTextureListener = this }
        grid = Guides(this)
        previewBox = FrameLayout(this).apply {
            addView(texture, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(grid, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        }
        status = label("", 12f).apply { setShadowLayer(4f, 0f, 0f, Color.BLACK) }
        timer = label("", 16f).apply {
            background = rounded(RED, 6)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            visibility = View.GONE
        }
        topBar = LinearLayout(this).apply { setBackgroundColor(0x99000000.toInt()) }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt())
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        lensBar = LinearLayout(this).apply { gravity = Gravity.CENTER }

        uiButton = label("", 14f).apply {
            setOnClickListener { if (!recording && !busy) setPro(!pro) }
        }
        modeButton = label("", 13f).apply {
            setOnClickListener {
                if (!recording && !busy) {
                    videoMode = !videoMode
                    open = null
                    switchCamera()
                }
            }
        }
        shutterButton = View(this).apply {
            setOnClickListener {
                if (videoMode) { if (recording) stopRecording() else startRecording() } else takePhoto()
            }
        }
        val side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.BLACK)
            addView(uiButton, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(shutterButton, LinearLayout.LayoutParams(dp(72), dp(72)))
            addView(modeButton, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(status)
            addView(lensBar)
            addView(panel, LinearLayout.LayoutParams(-1, -2))
        }
        val main = FrameLayout(this).apply {
            addView(previewBox, FrameLayout.LayoutParams(-1, -1))
            addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(timer, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(56)
            })
            addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        }
        setContentView(LinearLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(main, LinearLayout.LayoutParams(0, -1, 1f))
            addView(side, LinearLayout.LayoutParams(dp(100), -1))
        })
        updateLabels()
    }

    private fun setPro(on: Boolean) {
        pro = on
        manual = false
        open = null
        frames = 0
        updateLabels()
        updatePreview()
    }

    /** Pro mode starts from the values auto had just chosen. */
    private fun enterManual() {
        if (!pro || manual || !::chars.isInitialized) return
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) {
            pro = false
            message("This lens has no manual controls")
        } else {
            val r = lastResult ?: return
            r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso = it }
            r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exposure = it }
            r.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focus = it }
            r.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { redGain = it.red; blueGain = it.blue }
            transform = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            manual = true
        }
        updateLabels()
        updatePreview()
    }

    private fun lensName(id: String): String {
        val c = manager.getCameraCharacteristics(id)
        if (c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT) return "FRONT"
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (focal == null || sensor == null) return "CAM $id"
        // 35 mm equivalent focal length
        return "${(focal * 43.27f / hypot(sensor.width, sensor.height)).roundToInt()}mm"
    }

    private fun shutterText(ns: Long) =
        if (ns < 500_000_000L) "1/${(1e9 / ns).roundToInt()}" else "%.1fs".format(ns / 1e9)

    private fun isoText() = if (manual) "$iso"
        else lastResult?.get(CaptureResult.SENSOR_SENSITIVITY)?.toString() ?: "-"

    private fun exposureText() = if (manual) shutterText(exposure)
        else lastResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { shutterText(it) } ?: "-"

    private fun focusText() = if (focus < 0.05f) "INF" else "%.2fm".format(1 / focus)

    /** Updates the numbers in place, so buttons are not rebuilt under the finger. */
    private fun refreshValues() {
        topBar.findViewWithTag<TextView>("iso")?.text = isoText()
        topBar.findViewWithTag<TextView>("shutter")?.text = exposureText()
        topBar.findViewWithTag<TextView>("focus")?.text = focusText()
    }

    private fun updateLabels() {
        uiButton.text = if (pro) "PRO\nmanual" else "AUTO\nminimal"
        uiButton.setTextColor(if (pro) ACCENT else Color.WHITE)
        modeButton.text = if (videoMode) "VIDEO" else "PHOTO"
        shutterButton.background = shutterDrawable()
        grid.visibility = if (showGrid) View.VISIBLE else View.GONE
        buildTopBar()
        buildLensBar()
        buildPanel()
    }

    private fun buildTopBar() {
        topBar.removeAllViews()
        fun cell(key: String, title: String, value: String) {
            topBar.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(5), 0, dp(5))
                addView(label(title, 10f, 0xFF999999.toInt()))
                addView(label(value, 14f, if (open == key) ACCENT else Color.WHITE).also { it.tag = key })
                setOnClickListener {
                    if (!recording || key in LIVE) {
                        open = if (open == key) null else key
                        updateLabels()
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val size = videoSize()
        val resolution = "${size.first}x${size.second}"
        if (videoMode) {
            cell("res", "RES", resolution)
            if (pro) {
                cell("fps", "FPS", "${videoFps()}")
                cell("codec", "CODEC", if (mime(size.first, size.second) == "video/avc") "H.264" else "HEVC")
            }
            cell("rate", "MBPS", "$bitrate")
        } else cell("raw", "FORMAT", if (saveRaw) "RAW+JPG" else "JPG")
        if (pro) {
            cell("shutter", "SHUTTER", exposureText())
            cell("iso", "ISO", isoText())
            cell("focus", "FOCUS", focusText())
            cell("wb", "WB", if (manual) "MANUAL" else "AUTO")
            cell("more", "MORE", "...")
        }
    }

    private fun buildLensBar() {
        lensBar.removeAllViews()
        if (recording) return
        lenses.forEachIndexed { index, id ->
            lensBar.addView(chip(lensName(id), index == lens) {
                if (!busy && index != lens) { lens = index; open = null; switchCamera() }
            })
        }
    }

    private fun switchCamera() {
        manual = false
        frames = 0
        lastResult = null
        restart()
        updateLabels()
    }

    private fun buildPanel() {
        panel.removeAllViews()
        panel.visibility = if (open == null) View.GONE else View.VISIBLE
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun choice(value: String, selected: Boolean, pick: () -> Unit) {
            row.addView(chip(value, selected) { pick(); updateLabels() })
        }
        when (open) {
            "res" -> videoSizes().forEachIndexed { i, (w, h) ->
                choice("${w}x$h" + if (w * 3 == h * 4) " OG" else "", i == sizeIndex % videoSizes().size) {
                    sizeIndex = i
                    restart()
                }
            }
            "fps" -> videoSize().let { (w, h) ->
                listOf(24, 30).filter { it == 24 || encodes(w, h, it) }.forEach {
                    choice("$it fps", it == videoFps()) { chosenFps = it; updatePreview() }
                }
            }
            "codec" -> {
                choice("HEVC", !useAvc) { useAvc = false; restart() }
                choice("H.264", useAvc) { useAvc = true; restart() }
            }
            "rate" -> listOf(30, 50, 80, 100, 130).forEach {
                choice("$it Mbps", it == bitrate) { bitrate = it }
            }
            "raw" -> {
                choice("RAW + JPG", saveRaw) { saveRaw = true }
                choice("JPG only", !saveRaw) { saveRaw = false }
            }
            "more" -> {
                choice("Grid", showGrid) { showGrid = !showGrid }
                choice("Audio", audioOn) { audioOn = !audioOn }
            }
            "shutter", "iso", "focus", "wb" -> if (manual) manualSliders()
                else panel.addView(label("Waiting for manual controls"))
        }
        if (row.childCount > 0) panel.addView(HorizontalScrollView(this).apply {
            isFillViewport = true
            addView(row)
        })
    }

    private fun manualSliders() {
        when (open) {
            "iso" -> chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { range ->
                slider(range.lower.toDouble(), range.upper.toDouble(), iso.toDouble(), true,
                    { "ISO ${it.roundToInt()}" }) { iso = it.roundToInt() }
            }
            "shutter" -> chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { range ->
                val longest: Long = if (videoMode) 1_000_000_000L / videoFps() else range.upper
                slider(range.lower.toDouble(), longest.toDouble(), exposure.toDouble(), true,
                    { "Shutter " + shutterText(it.toLong()) }) { exposure = it.toLong() }
            }
            "focus" -> {
                val nearest = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                if (nearest > 0f) slider(0.0, nearest.toDouble(), focus.toDouble(), false,
                    { if (it < 0.05) "Infinity" else "%.2f m".format(1 / it) }) { focus = it.toFloat() }
                else panel.addView(label("This lens has fixed focus"))
            }
            "wb" -> {
                slider(1.0, 4.0, redGain.toDouble(), false, { "Red %.2f".format(it) }) { redGain = it.toFloat() }
                slider(1.0, 4.0, blueGain.toDouble(), false, { "Blue %.2f".format(it) }) { blueGain = it.toFloat() }
            }
        }
    }

    private val encoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.isHardwareAccelerated }
    }

    /** The largest open gate size records in H.264 (AVC), everything else in HEVC. */
    private fun mime(w: Int, h: Int) = if (useAvc || (w == 3264 && h == 2448)) "video/avc" else "video/hevc"

    /**
     * Open gate (4:3) and 16:9 sizes this camera lists. 3264x2448 is offered even if the
     * encoder does not report it, so it can be tried; it then goes last in the list.
     */
    private fun videoSizes(): List<Pair<Int, Int>> {
        val fallback = listOf(1920 to 1080)
        if (!::chars.isInitialized) return fallback
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaRecorder::class.java) ?: return fallback
        fun listed(p: Pair<Int, Int>) = sizes.any { it.width == p.first && it.height == p.second }
        fun reported(p: Pair<Int, Int>) = encodes(p.first, p.second, 30) || encodes(p.first, p.second, 24)
        val big = (3264 to 2448).takeIf { listed(it) }
        val others = listOf(1920 to 1440, 3840 to 2160, 2560 to 1440, 1920 to 1080)
            .filter { listed(it) && reported(it) }
        val all = if (big != null && reported(big)) listOf(big) + others else others + listOfNotNull(big)
        return all.ifEmpty { fallback }
    }

    /** 30 fps where the encoder reports it, otherwise try 24. */
    private fun videoFps(): Int = videoSize().let { (w, h) -> if (chosenFps == 30 && !encodes(w, h, 30)) 24 else chosenFps }

    private fun encodes(w: Int, h: Int, fps: Int) =
        encoders.any { codec ->
            mime(w, h) in codec.supportedTypes && codec.getCapabilitiesForType(mime(w, h))
                .videoCapabilities?.areSizeAndRateSupported(w, h, fps.toDouble()) == true
        }

    private fun videoSize() = videoSizes().let { it[sizeIndex % it.size] }

    private fun message(text: String) = runOnUiThread { status.text = text }

    private fun slider(min: Double, max: Double, start: Double, log: Boolean,
                       format: (Double) -> String, set: (Double) -> Unit) {
        val steps = 1000
        fun value(p: Int) = if (log) min * (max / min).pow(p / steps.toDouble()) else min + (max - min) * p / steps
        val current = start.coerceIn(min, max)
        val position = if (log) ln(current / min) / ln(max / min) else (current - min) / (max - min)
        val text = label(format(current))
        val bar = SeekBar(this).apply {
            this.max = steps
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            progress = (position * steps).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    set(value(p))
                    text.text = format(value(p))
                    updatePreview()
                    refreshValues()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        panel.addView(LinearLayout(this).apply {
            addView(text, LinearLayout.LayoutParams(0, -2, 1f))
            addView(bar, LinearLayout.LayoutParams(0, -2, 2f))
        })
    }

    private fun applySettings(b: CaptureRequest.Builder) {
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (manual) {
            // In video the shutter cannot be slower than one frame
            val frame = if (videoMode) 1_000_000_000L / videoFps() else 33_333_333L
            val time = if (videoMode) exposure.coerceAtMost(frame) else exposure
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(frame, time))
            if (CameraMetadata.CONTROL_AF_MODE_OFF in afModes) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
            }
            transform?.let {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(redGain, 1f, 1f, blueGain))
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            val af = if (videoMode) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                     else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            if (af in afModes) b.set(CaptureRequest.CONTROL_AF_MODE, af)
            if (videoMode) {
                val fps = videoFps()
                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                val range = ranges?.firstOrNull { it.lower == fps && it.upper == fps }
                    ?: ranges?.firstOrNull { it.lower == fps }
                range?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!resumed || opening || device != null || !texture.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val id = lenses[lens]
            chars = manager.getCameraCharacteristics(id)
            updateLabels()
            opening = true
            manager.openCamera(id, mainExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    if (!resumed) { camera.close(); return }
                    device = camera
                    startPreview()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    opening = false
                    camera.close()
                    device = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    opening = false
                    camera.close()
                    device = null
                    message("Camera $id error $error")
                }
            })
        } catch (e: Exception) {
            opening = false
            message("Cannot open camera: ${e.message}")
        }
    }

    /** Preview matches the shape of what is being recorded (4:3 for photos). */
    private fun previewWidthHeight(): Pair<Int, Int> {
        val (vw, vh) = if (videoMode) videoSize() else 4 to 3
        val all = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            .getOutputSizes(SurfaceTexture::class.java)
        val size = all.filter { it.width.toLong() * vh == it.height.toLong() * vw && it.height <= 1080 }
            .maxByOrNull { it.width } ?: all[0]
        return size.width to size.height
    }

    private fun sizePreview() {
        if (!::chars.isInitialized || previewBox.width == 0) return
        val (w, h) = previewWidthHeight()
        val scale = minOf(previewBox.width / w.toFloat(), previewBox.height / h.toFloat())
        val vw = (w * scale).toInt()
        val vh = (h * scale).toInt()
        texture.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
        grid.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
        texture.post { rotatePreview() }
    }

    /** The camera delivers a portrait-oriented picture; turn it to match the landscape screen. */
    private fun rotatePreview() {
        if (!::chars.isInitialized) return
        val (w, h) = previewWidthHeight()
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        val turn = display?.rotation ?: Surface.ROTATION_90
        val view = RectF(0f, 0f, vw, vh)
        val buffer = RectF(0f, 0f, h.toFloat(), w.toFloat())
        buffer.offset(view.centerX() - buffer.centerX(), view.centerY() - buffer.centerY())
        val matrix = Matrix()
        matrix.setRectToRect(view, buffer, Matrix.ScaleToFit.FILL)
        val scale = maxOf(vh / h, vw / w)
        matrix.postScale(scale, scale, view.centerX(), view.centerY())
        matrix.postRotate(90f * (turn - 2), view.centerX(), view.centerY())
        texture.setTransform(matrix)
    }

    private fun largest(format: Int) = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }

    private fun createSession(surfaces: List<Surface>, ready: (CameraCaptureSession) -> Unit) {
        val camera = device ?: return
        try {
            camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                surfaces.map { OutputConfiguration(it) }, mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (device !== camera) return
                        session = s
                        ready(s)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (recording) {
                            message("Record failed: camera rejected this size")
                            stopRecording()
                        } else message("Camera setup failed")
                    }
                }))
        } catch (e: Exception) {
            message("Camera setup failed: ${e.message}")
        }
    }

    private fun startPreview() {
        sizePreview()
        // Runs after the layout pass, so the buffer size set next is not overwritten
        previewBox.post { configurePreview() }
    }

    private fun configurePreview() {
        if (device == null) return
        val st = texture.surfaceTexture ?: return
        val (w, h) = previewWidthHeight()
        st.setDefaultBufferSize(w, h)
        previewSurface?.release()
        val preview = Surface(st).also { previewSurface = it }
        val surfaces = mutableListOf(preview)
        closeReaders()
        if (!videoMode) {
            largest(ImageFormat.JPEG)?.let { size ->
                jpegReader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also {
                    it.setOnImageAvailableListener({ r -> r.acquireNextImage()?.let(::saveJpeg) }, handler)
                    surfaces.add(it.surface)
                }
            }
            largest(ImageFormat.RAW_SENSOR)?.let { size ->
                rawReader = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 2).also {
                    it.setOnImageAvailableListener({ r ->
                        pendingRaw = r.acquireNextImage()
                        saveDngIfReady()
                    }, handler)
                    surfaces.add(it.surface)
                }
            }
        }
        createSession(surfaces) {
            updatePreview()
            if (!status.text.startsWith("Record failed")) message("Ready")
        }
    }

    private fun updatePreview() {
        val camera = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        try {
            val template = if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val b = camera.createCaptureRequest(template)
            b.addTarget(preview)
            if (recording) recorder?.let { b.addTarget(it.surface) }
            applySettings(b)
            s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (!manual) {
                        lastResult = result
                        frames++
                        if (pro && frames == 20) runOnUiThread { enterManual() }
                        else if (frames % 15 == 0) runOnUiThread { refreshValues() }
                    }
                }
            }, handler)
        } catch (e: Exception) {
            message("Preview error: ${e.message}")
        }
    }

    private fun takePhoto() {
        val camera = device ?: return
        val s = session ?: return
        val jpeg = jpegReader ?: return
        if (busy) return
        try {
            val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(jpeg.surface)
            val wantRaw = saveRaw && rawReader != null
            if (wantRaw) b.addTarget(rawReader!!.surface)
            applySettings(b)
            val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            b.set(CaptureRequest.JPEG_ORIENTATION, outputRotation(sensor))
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            busy = true
            shutterButton.isEnabled = false
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (wantRaw) { pendingResult = result; saveDngIfReady() }
                    finishShot()
                }
                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    message("Capture failed")
                    finishShot()
                }
            }, handler)
        } catch (e: Exception) {
            busy = false
            shutterButton.isEnabled = true
            message("Capture failed: ${e.message}")
        }
    }

    private fun finishShot() = runOnUiThread {
        shutterButton.postDelayed({ busy = false; shutterButton.isEnabled = true }, 700)
    }

    private fun outputRotation(sensor: Int): Int {
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        return if (front) (sensor - rotation + 360) % 360 else (sensor + rotation) % 360
    }

    private fun save(collection: Uri, name: String, mime: String, folder: String, write: (OutputStream) -> Unit) {
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = contentResolver.insert(collection, values)!!
            contentResolver.openOutputStream(uri)!!.use(write)
            publish(uri)
            message("Saved $name")
        } catch (e: Exception) {
            uri?.let { contentResolver.delete(it, null, null) }
            message("Save failed: ${e.message}")
        }
    }

    private fun publish(uri: Uri) {
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    private val images get() = MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    private fun saveJpeg(image: Image) = image.use {
        val buffer = it.planes[0].buffer
        val bytes = ByteArray(buffer.remaining()).also { b -> buffer.get(b) }
        save(images, "IKARIS_${System.currentTimeMillis()}.jpg", "image/jpeg", "DCIM/Ikaris") { o -> o.write(bytes) }
    }

    private fun saveDngIfReady() {
        val image = pendingRaw ?: return
        val result = pendingResult ?: return
        pendingRaw = null
        pendingResult = null
        image.use {
            val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val exif = when (outputRotation(sensor)) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            save(images, "IKARIS_${System.currentTimeMillis()}.dng", "image/x-adobe-dng", "DCIM/Ikaris") { o ->
                DngCreator(chars, result).use { dng -> dng.setOrientation(exif); dng.writeImage(o, image) }
            }
        }
    }

    private fun startRecording() {
        if (device == null || busy) return
        val st = texture.surfaceTexture ?: return
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "IKARIS_${System.currentTimeMillis()}.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Ikaris")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            videoUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
            videoFd = contentResolver.openFileDescriptor(videoUri!!, "rw")!!
            val audio = audioOn && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val r = MediaRecorder(this)
            recorder = r
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(videoFd!!.fileDescriptor)
            val (width, height) = videoSize()
            val avc = mime(width, height) == "video/avc"
            r.setVideoEncoder(if (avc) MediaRecorder.VideoEncoder.H264 else MediaRecorder.VideoEncoder.HEVC)
            // 8 MP at 30 fps needs H.264 High profile, level 5.1
            if (avc) r.setVideoEncodingProfileLevel(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                MediaCodecInfo.CodecProfileLevel.AVCLevel51)
            r.setVideoSize(width, height)
            r.setVideoFrameRate(videoFps())
            r.setVideoEncodingBitRate(bitrate * 1_000_000)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(48000)
                r.setAudioEncodingBitRate(192_000)
            }
            val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            r.setOrientationHint(outputRotation(sensor))
            r.prepare()

            session?.close()
            session = null
            recording = true
            open = null
            updateLabels()
            createSession(listOf(previewSurface!!, r.surface)) {
                updatePreview()
                try {
                    r.start()
                    recordStart = SystemClock.elapsedRealtime()
                    timer.visibility = View.VISIBLE
                    tick()
                    message("Recording")
                } catch (e: Exception) {
                    message("Record failed: ${e.message}")
                    stopRecording()
                }
            }
        } catch (e: Exception) {
            message("Record failed: ${e.message}")
            stopRecording()
        }
    }

    private fun stopRecording() {
        recording = false
        timer.visibility = View.GONE
        var ok = false
        try {
            session?.stopRepeating()
            recorder?.stop()
            ok = true
        } catch (_: Exception) {
        }
        recorder?.release()
        recorder = null
        videoFd?.close()
        videoFd = null
        var measured = ""
        videoUri?.let {
            if (ok) {
                publish(it)
                measured = measuredBitrate(it)
            } else contentResolver.delete(it, null, null)
        }
        videoUri = null
        updateLabels()
        if (ok) message("Video saved $measured")
        else if (!status.text.startsWith("Record failed")) message("Record failed: no video saved")
        session?.close()
        session = null
        if (resumed) startPreview()
    }

    private fun tick() {
        if (!recording) return
        val seconds = (SystemClock.elapsedRealtime() - recordStart) / 1000
        timer.text = "%02d:%02d".format(seconds / 60, seconds % 60)
        timer.postDelayed({ tick() }, 500)
    }

    private fun measuredBitrate(uri: Uri): String = try {
        MediaMetadataRetriever().use { m ->
            m.setDataSource(this, uri)
            val bits = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)!!.toLong()
            "at ${bits / 1_000_000} Mbps (set $bitrate)"
        }
    } catch (e: Exception) {
        ""
    }

    private fun closeReaders() {
        pendingRaw?.close()
        pendingRaw = null
        pendingResult = null
        jpegReader?.close()
        jpegReader = null
        rawReader?.close()
        rawReader = null
    }

    private fun close() {
        if (recorder != null) stopRecording()
        session?.close()
        session = null
        device?.close()
        device = null
        closeReaders()
        lastResult = null
        busy = false
        shutterButton.isEnabled = true
    }

    private fun restart() {
        close()
        openCamera()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientationListener.enable()
        openCamera()
    }

    override fun onPause() {
        resumed = false
        orientationListener.disable()
        close()
        super.onPause()
    }

    override fun onDestroy() {
        thread.quitSafely()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = openCamera()

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = openCamera()
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = rotatePreview()
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
}

private val ACCENT = 0xFFFFB300.toInt()
private val RED = 0xFFE53935.toInt()
/** Settings that may be changed while recording. */
private val LIVE = setOf("shutter", "iso", "focus", "wb")

/** Rule-of-thirds guide lines. */
class Guides(context: android.content.Context) : View(context) {
    private val paint = Paint().apply { color = 0x66FFFFFF; strokeWidth = 2f }

    override fun onDraw(canvas: Canvas) {
        for (i in 1..2) {
            canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
            canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
        }
    }
}
