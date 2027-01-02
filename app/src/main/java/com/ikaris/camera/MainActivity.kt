package com.ikaris.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.hardware.camera2.*
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.hardware.display.DisplayManager
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.view.KeyEvent
import android.os.BatteryManager
import android.os.*
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.*
import android.widget.*
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.OutputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.*

private var ACCENT = 0xFFFFB300.toInt()
private val RED = 0xFFE53935.toInt()

class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val thread = HandlerThread("camera").apply { start() }
    private val handler by lazy { Handler(thread.looper) }

    // Views that stay alive across rotation
    private lateinit var root: FrameLayout
    private lateinit var texture: TextureView
    private lateinit var grid: Guides
    private lateinit var controls: FrameLayout
    private lateinit var level: Level
    private lateinit var histogram: Histogram

    // Views rebuilt with the controls
    private var status: TextView? = null
    private var timer: TextView? = null
    private var shutterButton: View? = null
    private var thumb: ImageView? = null

    private var lenses = listOf<String>()
    private var lens = 0
    private var lastBackLens = 0
    private lateinit var chars: CameraCharacteristics
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var videoUri: Uri? = null
    private var videoFd: ParcelFileDescriptor? = null
    private var lastUri: Uri? = null
    private var lastMime = "image/jpeg"

    private var videoMode = true
    private var pro = true
    private var saveRaw = true
    private var logOn = false
    private var chosenFps = 30
    private var ev = 0 // exposure compensation, in the camera's own steps
    private var shownExpanded = false
    private var shownPanel: String? = null
    private var shownRecording = false
    private var shownShutterColor = -1
    private var shownLens = -1
    private lateinit var wheel: ModeWheel
    private lateinit var veil: View
    private var bitrate = 80
    private var useAvc = false
    private var audioOn = true
    private var gridStyle = "Off"
    private var sharpenLevel = -1 // -1 follows the processing mode
    private var noiseLevel = -1
    private var vignetteFix = true
    private var phoneCurve: FloatArray? = null
    private var showHistogram = false
    private var angle = 0f // how far text and icons are turned
    private val turning = ArrayList<View>()
    private val captions = ArrayList<View>()
    private var zoom = 1f
    private var flicker = "Auto"
    private var volumeAction = "Record"
    private var startedAt = 0L
    private var dropView: TextView? = null
    @Volatile private var missed = 0 // frames the camera skipped in this clip
    @Volatile private var lastStamp = 0L
    private var sizeIndex = 0
    private var process = "Standard"
    private var boost = 100
    private var rawVideo = false
    private var rawHalf = true
    private var rawSize = 0 to 0
    private var rawRecorder: McrawRecorder? = null
    private var rawAudio: McrawAudio? = null
    private var rawUri: Uri? = null
    private var lastClip: Uri? = null
    private val rawThread = HandlerThread("raw").apply { start() }
    private val rawHandler by lazy { Handler(rawThread.looper) }
    private var expanded = false
    private var stabMode = "OIS"
    private var flash = "Off"
    private var assistPeak = false
    private var assistZoom = false
    private lateinit var peaks: Peaking
    private var battery: TextView? = null
    private var videoRatio = 0f // 0 keeps the shape of the chosen size
    private var photoRatio = 0f
    private var cropPipe: CropPipe? = null
    private val previewMatrix = Matrix()
    private lateinit var theme: Theme
    private var steadyAf = true
    private var holding = false
    private var heldFocus = 0f
    private var settled = 0
    private var heldPattern: FloatArray? = null
    private var panel: String? = null
    private var message = ""
    @Volatile private var recording = false
    private var recordStart = 0L
    private var busy = false
    private var opening = false
    private var resumed = false
    private var rotation = 0

    // Each control is locked (manual) or automatic on its own
    private var lockIso = false
    private var lockShutter = false
    private var lockFocus = false
    private var lockWb = false
    private var iso = 400
    private var exposure = 20_000_000L
    private var focus = 0f
    private var redGain = 2f
    private var blueGain = 1.8f
    private var kelvin = 5600
    private var tint = 0
    private var transform: ColorSpaceTransform? = null
    @Volatile private var lastResult: TotalCaptureResult? = null
    private var targetLight = 0.18f
    private var ticks = 0

    private var pendingRaw: Image? = null
    private var pendingResult: TotalCaptureResult? = null

    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                // Needs to pass well beyond 45° before turning, so it does not flutter
                if (abs((o - rotation + 540) % 360 - 180) > 55) {
                    rotation = ((o + 45) / 90 * 90) % 360
                    turnControls()
                }
                var tilt = (o % 90)
                if (tilt > 45) tilt -= 90
                if (::level.isInitialized) level.tilt = if (abs(tilt) <= 1) 0 else tilt
            }
        }
    }

    // Reverse landscape and upside down do not send a configuration change
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (::texture.isInitialized) rotatePreview() }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        theme = Theme.load(this)
        ACCENT = theme.accent
        val prefs = getSharedPreferences("ikaris", MODE_PRIVATE)
        flicker = prefs.getString("flicker", "Auto") ?: "Auto"
        volumeAction = prefs.getString("volume", "Record") ?: "Record"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lenses = findLenses()
        lens = lenses.indexOf("0").coerceAtLeast(0)
        lastBackLens = lens

        texture = TextureView(this).also { it.surfaceTextureListener = this }
        grid = Guides(this)
        peaks = Peaking(this, previewMatrix)
        level = Level(this)
        wheel = ModeWheel(this)
        wheel.allowed = { !recording && !busy }
        wheel.onPick = { index -> setVideoMode(index == 0) }
        veil = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
        histogram = Histogram(this)
        controls = FrameLayout(this)
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(texture, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(peaks, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(grid, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(veil, FrameLayout.LayoutParams(-1, -1))
            addView(controls, FrameLayout.LayoutParams(-1, -1))
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
                if (r - l != orr - ol || b - t != ob - ot) post { sizePreview() }
            }
        }
        controls.setOnApplyWindowInsetsListener { v, insets ->
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            v.setPadding(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }
        setContentView(root)
        hideBars()
        buildOverlay()

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) requestPermissions(needed, 1)
    }

    private fun hideBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        buildOverlay()
        root.post { sizePreview() }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientationListener.enable()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
        openCamera()
        root.postDelayed(meter, 300)
    }

    override fun onPause() {
        resumed = false
        root.removeCallbacks(meter)
        orientationListener.disable()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        close()
        super.onPause()
    }

    override fun onDestroy() {
        thread.quitSafely()
        rawThread.quitSafely()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = openCamera()
    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = openCamera()
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = rotatePreview()
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}

    // ---------------------------------------------------------------- lenses

    private fun equivalent(c: CameraCharacteristics): Int {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0
        return (focal * 43.27f / hypot(sensor.width, sensor.height)).roundToInt()
    }

    /** Listed and unlisted cameras, keeping one per facing and focal length. */
    private fun findLenses(): List<String> {
        val ids = LinkedHashSet(manager.cameraIdList.toList())
        for (i in 0..15) ids.add("$i")
        val seen = HashSet<String>()
        return ids.filter { id ->
            try {
                val c = manager.getCameraCharacteristics(id)
                seen.add("${c.get(CameraCharacteristics.LENS_FACING)}:${equivalent(c)}")
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun isFront(id: String) = manager.getCameraCharacteristics(id)
        .get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT

    private fun zoomName(id: String): String {
        val main = if ("0" in lenses) equivalent(manager.getCameraCharacteristics("0")) else 0
        val mine = equivalent(manager.getCameraCharacteristics(id))
        if (main == 0 || mine == 0) return id
        val ratio = (mine * 10f / main).roundToInt() / 10f
        return if (ratio == ratio.toInt().toFloat()) "${ratio.toInt()}" else "$ratio"
    }

    private fun selectLens(index: Int) {
        if (recording || busy || index == lens) return
        lens = index
        zoom = 1f
        if (!isFront(lenses[index])) lastBackLens = index
        lastResult = null
        phoneCurve = null
        transform = null
        panel = null
        restart()
        buildOverlay()
    }

    private fun flip() {
        val front = lenses.indexOfFirst { isFront(it) }
        if (front < 0) return
        selectLens(if (lens == front) lastBackLens else front)
    }

    // ---------------------------------------------------------------- interface

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()
    private val portrait get() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private fun glass(radius: Int = 24, color: Int = theme.panel) = theme.shape(this, radius, color)

    private fun ratios() = if (videoMode)
        listOf("Full" to 0f, "16:9" to 16f / 9, "1:1" to 1f, "1.85" to 1.85f, "2.35" to 2.35f,
            "2.37" to 2.37f, "2.39" to 2.39f, "2.76" to 2.76f)
    else listOf("4:3" to 0f, "3:2" to 1.5f, "16:9" to 16f / 9, "1:1" to 1f, "2.35" to 2.35f,
            "2.37" to 2.37f, "2.39" to 2.39f, "2.76" to 2.76f)

    private fun ratio() = if (videoMode) videoRatio else photoRatio

    /** Centre crop of the camera size, in multiples of 16 for the encoder. */
    private fun cropSize(width: Int, height: Int, wanted: Float): Pair<Int, Int> {
        if (wanted == 0f) return width to height
        fun aligned(v: Float) = (v / 16).roundToInt() * 16
        return if (wanted > width / height.toFloat() + 0.001f) width to minOf(height, aligned(width / wanted))
        else minOf(width, aligned(height * wanted)) to height
    }

    private fun label(value: String, size: Float = 13f, color: Int = Color.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun pill(value: String, key: String?, onClick: () -> Unit) =
        label(value, 13f, if (key != null && panel == key) ACCENT else Color.WHITE).apply {
            background = glass()
            setPadding(dp(14), dp(6), dp(14), dp(6))
            minWidth = dp(44)
            minHeight = dp(40)
            pressable()
            setOnClickListener { onClick() }
        }

    private fun toggle(key: String) {
        panel = if (panel == key) null else key
        buildOverlay()
    }

    private fun linear(vertical: Boolean) = LinearLayout(this).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }

    private fun LinearLayout.add(v: View, w: Int = -2, h: Int = -2, margin: Int = 4, weight: Float = 0f) {
        addView(v, LinearLayout.LayoutParams(w, h, weight).apply {
            setMargins(dp(margin), dp(margin), dp(margin), dp(margin))
        })
    }

    private fun detach(v: View) { (v.parent as? ViewGroup)?.removeView(v) }

    private val sideways get() = abs(angle) % 180f > 45f

    /** Registers a view that should stay upright as the phone is turned. */
    private fun <T : View> T.turns(): T {
        rotation = angle
        turning.add(this)
        return this
    }

    private fun turnControls() {
        // Take the short way round
        angle += ((-rotation - angle) % 360f + 540f) % 360f - 180f
        turning.forEach {
            it.animate().rotation(angle).setStartDelay(0).setDuration(620).setInterpolator(SPRING).start()
        }
        captions.forEach { it.animate().alpha(if (sideways) 0f else 1f).setStartDelay(0).setDuration(200).start() }
        status?.animate()?.translationY(statusOffset())?.setStartDelay(0)?.setDuration(300)?.start()
        level.animate().rotation(angle).setDuration(300).start()
        android.animation.ValueAnimator.ofFloat(wheel.turn, angle).apply {
            duration = 620
            interpolator = SPRING
            addUpdateListener { wheel.turn = it.animatedValue as Float }
            start()
        }
    }

    // Below the middle when upright; on the middle when sideways, where it reads across the picture
    private fun statusOffset() = if (sideways) 0f else dp(120).toFloat()

    /** A rounded button whose content turns inside it while the button stays put. */
    private fun tile(content: View, radius: Int, color: Int = theme.panel, inner: Int = -2) =
        FrameLayout(this).apply {
            background = glass(radius, color)
            addView(content.turns(), FrameLayout.LayoutParams(inner, -2, Gravity.CENTER))
            pressable()
        }

    private fun fire() {
        if (!videoMode) return takePhoto()
        val now = SystemClock.elapsedRealtime()
        if (recording) {
            // A clip stopped at once has no frames and would be thrown away
            if (now - startedAt > 1000) stopRecording()
        } else {
            startedAt = now
            missed = 0
            lastStamp = 0L
            startRecording()
        }
    }

    private fun buildOverlay() {
        controls.removeAllViews()
        turning.clear()
        captions.clear()
        detach(level)
        detach(wheel)
        detach(histogram)
        val size = if (videoMode) videoSize() else null
        val format = if (size != null) (if (rawVideo) "MCRAW"
                         else if (mime(size.first, size.second) == "video/avc") "H.264" else "HEVC")
                     else if (saveRaw) "RAW" else "JPG"

        // Header: a wide settings bar, lock, battery. While recording: time, drops, battery.
        val power = label(batteryText(), 11f)
        power.background = glass(25)
        battery = power
        val header = linear(false)
        timer = null
        dropView = null
        if (recording) {
            val clock = label("00:00", 13f)
            val drops = label("0\ndrop", 11f)
            timer = clock
            dropView = drops
            header.add(Space(this), dp(50), 1, 2)
            header.add(Space(this), 0, 1, 0, 1f)
            listOf(tile(clock, 16, RED, dp(52)), tile(drops, 16, inner = dp(52))).forEach {
                header.add(it, dp(60), dp(56), 3)
                if (!shownRecording) it.appear(-dp(24).toFloat())
            }
            header.add(Space(this), 0, 1, 0, 1f)
        } else {
            // Each part turns on its own, so the long bar still reads when the phone is sideways
            val parts = if (size != null) {
                val out = outputSize(size)
                listOfNotNull("${out.first}\n${out.second}" to 1.15f, "$chosenFps\nfps" to 1f,
                    format to 1.15f, if (rawVideo) null else "$bitrate\nMbps" to 1f)
            } else listOf("PHOTO" to 1f, format to 1f)
            val bar = linear(false)
            bar.background = glass(18, theme.panel)
            bar.addView(label(if (expanded) "▴" else "☰", 14f, ACCENT).turns(), LinearLayout.LayoutParams(dp(28), -2))
            parts.forEach { (text, weight) ->
                val part = label(text, 11f, if (expanded) ACCENT else Color.WHITE)
                part.maxLines = 2
                val box = FrameLayout(this)
                box.addView(part.turns(), FrameLayout.LayoutParams(dp(48), -2, Gravity.CENTER))
                bar.addView(box, LinearLayout.LayoutParams(0, -1, weight))
            }
            bar.pressable()
            bar.setOnClickListener { expanded = !expanded; panel = null; buildOverlay() }
            header.add(bar, 0, dp(54), 2, 1f)
            if (pro) {
                // One button: locks everything, or puts everything back to automatic
                val held = anythingHeld()
                val mark = label(if (held) "↺" else "🔒", if (held) 22f else 16f,
                    if (held) Color.BLACK else Color.WHITE)
                val lockButton = tile(mark, 25, if (held) ACCENT else theme.panel)
                lockButton.contentDescription = if (held) "Reset all" else "Lock all"
                lockButton.setOnClickListener { if (anythingHeld()) resetAll() else lockAll() }
                header.add(lockButton, dp(50), dp(50), 2)
            }
        }
        header.add(power.turns(), dp(50), dp(50), 2)

        val top = linear(true).apply { setPadding(dp(4), dp(4), dp(4), 0) }
        top.add(header, -1, -2, 2)
        // The processing panel is tall, so it takes the place of the other rows
        val open = expanded && panel != "process" && !recording
        if (open) buildSettings(top, size, format)

        // Exposure on one card, focus and colour on another
        if (pro && !open && !recording && panel != "process") {
            val values = linear(false)
            listOf(listOf("iso" to "ISO", "shutter" to "SHUTTER", "ev" to "EV"),
                listOf("focus" to "FOCUS", "wb" to "WB", "tint" to "TINT")).forEach { group ->
                val card = linear(false).apply { setPadding(dp(3), dp(2), dp(3), dp(2)) }
                card.background = glass(18)
                group.forEach { (key, title) ->
                    val cell = linear(true)
                    val locked = isLocked(key)
                    val changed = locked || panel == key || (key == "ev" && ev != 0)
                    cell.add(label(if (locked) "$title 🔒" else title, 9f, 0xFFBBBBBB.toInt()), -2, -2, 0)
                    cell.add(label(valueText(key), 13f, if (changed) ACCENT else Color.WHITE)
                        .also { it.tag = key; it.maxLines = 1 }, -2, -2, 1)
                    val box = FrameLayout(this)
                    box.addView(cell.turns(), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                    box.pressable()
                    box.setOnClickListener { toggle(key) }
                    card.add(box, 0, dp(56), 0, 1f)
                }
                values.add(card, 0, -2, 4, 1f)
            }
            top.add(values, -1, -2, 2)
        }
        buildPanel()?.let {
            top.add(it, -2, -2, 4)
            (it.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
            if (panel != shownPanel) it.appear(-dp(24).toFloat())
        }

        // Lens switcher, centred
        val lensRow = linear(false).apply { setPadding(dp(4), dp(2), dp(4), dp(2)) }
        lensRow.background = glass(28)
        if (recording || open) lensRow.visibility = View.GONE
        else lenses.indices.filter { !isFront(lenses[it]) }
            .sortedBy { equivalent(manager.getCameraCharacteristics(lenses[it])) }
            .forEach { i ->
                val on = i == lens
                val dot = label(zoomName(lenses[i]) + if (on) "x" else "", if (on) 14f else 12f,
                    if (on) ACCENT else Color.WHITE)
                dot.background = glass(24, if (on) 0xFF000000.toInt() else theme.panel)
                dot.turns()
                dot.pressable()
                dot.setOnClickListener { selectLens(i) }
                if (on && lens != shownLens) dot.appear(0f)
                lensRow.add(dot, dp(if (on) 44 else 38), dp(if (on) 44 else 38), 3)
            }

        wheel.set(listOf("VIDEO", "PHOTO"), if (videoMode) 0 else 1, ACCENT)
        wheel.turn = angle
        wheel.visibility = if (recording) View.INVISIBLE else View.VISIBLE

        // Capture buttons
        val gallery = ImageView(this).apply {
            background = glass(12)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            setOnClickListener { openLast() }
        }.turns()
        gallery.pressable()
        gallery.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        thumb = gallery
        loadThumbnail()
        val shutter = ShutterView(this)
        val color = if (videoMode) ACCENT else Color.WHITE
        shutter.show(color, recording, shownRecording, shownShutterColor)
        shutter.pressable()
        shutter.setOnClickListener { fire() }
        shutterButton = shutter
        val flipButton = FlipView(this).turns()
        flipButton.background = glass(28)
        flipButton.contentDescription = "Switch camera"
        flipButton.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        flipButton.pressable()
        flipButton.setOnClickListener {
            if (recording || busy) return@setOnClickListener
            flipButton.animate().rotationBy(180f).setStartDelay(0).setDuration(420)
                .setInterpolator(SPRING).start()
            root.postDelayed({ flip() }, 220)
        }

        val bottom = linear(true)
        level.rotation = angle
        level.visibility = if (recording) View.INVISIBLE else View.VISIBLE
        bottom.add(level, dp(220), dp(30), 0)
        bottom.add(lensRow, -2, -2, 6)
        bottom.add(wheel, dp(220), dp(58), 0)
        val buttons = linear(false)
        buttons.add(gallery, dp(56), dp(56))
        buttons.add(Space(this), 0, 1, 0, 1f)
        buttons.add(shutter, dp(78), dp(78))
        buttons.add(Space(this), 0, 1, 0, 1f)
        buttons.add(flipButton, dp(56), dp(56))
        buttons.setPadding(dp(28), 0, dp(28), dp(14))
        bottom.add(buttons, -1, -2)
        controls.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        controls.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val statusView = label(message, 12f).apply { setShadowLayer(4f, 0f, 0f, Color.BLACK) }.turns()
        statusView.translationY = statusOffset()
        statusView.visibility = if (recording) View.GONE else View.VISIBLE
        status = statusView
        controls.addView(statusView, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        if (showHistogram && !recording) controls.addView(histogram.turns(),
            FrameLayout.LayoutParams(dp(128), dp(64), Gravity.CENTER_VERTICAL or Gravity.END).apply {
                rightMargin = dp(12)
            })
        updateGuides()
        applyZoomAssist()
        if (recording) tick()
        shownExpanded = open
        shownPanel = panel
        shownRecording = recording
        shownShutterColor = color
        shownLens = lens
    }

    /** The expanded settings, one card per group. */
    private fun buildSettings(top: LinearLayout, size: Pair<Int, Int>?, format: String) {
        val groups = LinkedHashMap<String, ArrayList<View>>()
        var cells = ArrayList<View>()
        fun group(name: String) { cells = groups.getOrPut(name) { ArrayList() } }
        fun cell(title: String, value: String, key: String?, on: Boolean = false, click: () -> Unit) {
            val content = linear(true)
            val name = label(title, 9f, 0xFFBBBBBB.toInt())
            name.maxLines = 1
            name.setAutoSizeTextTypeUniformWithConfiguration(6, 9, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            val text = label(value, 12f, if (on || (key != null && panel == key)) ACCENT else Color.WHITE)
            text.maxLines = 1
            text.setAutoSizeTextTypeUniformWithConfiguration(7, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            content.add(name, -1, dp(14), 0)
            content.add(text, -1, dp(18), 0)
            val box = tile(content, 14, inner = dp(54))
            box.setOnClickListener { click() }
            cells.add(box)
        }
        group("RECORDING")
        if (size != null) {
            val out = outputSize(size)
            cell("$chosenFps FPS", "${out.first}×${out.second}", "res") { toggle("res") }
        }
        cell(if (videoMode) "CODEC" else "FORMAT", format, "format") { toggle("format") }
        if (videoMode && !rawVideo) cell("BITRATE", "$bitrate Mbps", "rate") { toggle("rate") }
        cell("RATIO", ratios().first { it.second == ratio() }.first, "ratio") { toggle("ratio") }

        group("IMAGE")
        if (videoMode && !rawVideo) cell("PROCESSING", process, "process", process != "Standard") { toggle("process") }
        if (videoMode && pro && !rawVideo) cell("PROFILE", if (logOn) "Log" else "Std", "log") { toggle("log") }
        cell("STABILIZE", activeStab(), "stab") { toggle("stab") }
        cell("VIGNETTE", if (!canDisableShading()) "Phone" else if (vignetteFix) "On" else "Off", null) {
            if (!canDisableShading()) say("This lens cannot turn vignette correction off")
            else { vignetteFix = !vignetteFix; updatePreview(); buildOverlay() }
        }
        cell("FLICKER", flicker, "flicker", flicker != "Auto") { toggle("flicker") }

        group("ASSIST")
        cell("FOCUS", assistName(), "assist") { toggle("assist") }
        cell("GRID", gridStyle, "grid", gridStyle != "Off") { toggle("grid") }
        cell("SCOPE", if (showHistogram) "On" else "Off", null, showHistogram) {
            showHistogram = !showHistogram; buildOverlay()
        }
        cell("FLASH", activeFlash(), "flash") { toggle("flash") }

        group("APP")
        cell("PRO", if (pro) "On" else "Off", null, pro) {
            if (!recording) { pro = !pro; ev = 0; panel = null; updatePreview(); buildOverlay() }
        }
        cell("RENDER", "MCRAW", null) { openRenderer() }
        cell("VOL KEYS", volumeAction, "keys") { toggle("keys") }
        cell("MORE", "⋯", "settings") { expanded = false; toggle("settings") }

        groups.entries.forEachIndexed { line, (name, members) ->
            val card = linear(true).apply { setPadding(dp(4), dp(4), dp(4), dp(3)) }
            card.background = glass(16)
            val caption = label(name, 9f, ACCENT).apply { gravity = Gravity.START; letterSpacing = 0.12f }
            caption.alpha = if (sideways) 0f else 1f
            captions.add(caption)
            card.add(caption, -1, -2, 2)
            val items = linear(false)
            members.forEach { items.add(it, 0, dp(60), 2, 1f) }
            // Same cell width on every card
            repeat(5 - members.size) { items.add(Space(this), 0, 1, 2, 1f) }
            card.add(items, -1, -2, 0)
            if (!shownExpanded) card.appear(-dp(30).toFloat(), line * 60L)
            top.add(card, -1, -2, 3)
        }
    }

    // ---------------------------------------------------------------- stabilization, flash, assist, battery

    private fun hasOis() = ::chars.isInitialized && CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in
        (chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf())

    private fun videoStabModes() = if (::chars.isInitialized)
        chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf() else intArrayOf()

    /** Only what the selected lens reports. */
    private fun stabOptions(): List<String> {
        val ois = hasOis()
        val eis = videoMode && CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in videoStabModes()
        val max = videoMode && CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in videoStabModes()
        return listOfNotNull("Off", "OIS".takeIf { ois }, "EIS".takeIf { eis },
            "OIS+EIS".takeIf { ois && eis }, "Max".takeIf { max })
    }

    private fun activeStab() = if (stabMode in stabOptions()) stabMode else "Off"

    private fun hasFlash() = ::chars.isInitialized && chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

    private fun flashOptions() = if (!hasFlash()) listOf("Off")
        else if (videoMode) listOf("Off", "Torch") else listOf("Off", "Auto", "On", "Torch")

    private fun activeFlash() = if (flash in flashOptions()) flash else "Off"

    private fun assistName() = when {
        assistPeak && assistZoom -> "Both"
        assistPeak -> "Peaking"
        assistZoom -> "Zoom 2x"
        else -> "Off"
    }

    private fun applyZoomAssist() {
        val scale = if (assistZoom) 2f else 1f
        texture.scaleX = scale
        texture.scaleY = scale
        peaks.scaleX = scale
        peaks.scaleY = scale
    }

    private fun updatePeaking() {
        if (!assistPeak) {
            if (peaks.image != null) peaks.image = null
            return
        }
        val frame = texture.getBitmap(256, 256) ?: return
        val pixels = IntArray(256 * 256)
        frame.getPixels(pixels, 0, 256, 0, 0, 256, 256)
        frame.recycle()
        peaks.image = Bitmap.createBitmap(edges(pixels, 256), 256, 256, Bitmap.Config.ARGB_8888)
    }

    private fun batteryText(): String {
        val info = getSystemService(BatteryManager::class.java)
        val level = info.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return "${if (info.isCharging) "⚡" else "🔋"} $level%"
    }

    private fun openRenderer() {
        if (recording) return
        val intent = Intent(this, RenderActivity::class.java)
        lastClip?.let { intent.data = it; intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        startActivity(intent)
    }

    private fun reveal() {
        veil.animate().alpha(0f).setStartDelay(90).setDuration(260).start()
    }

    private fun updateGuides() {
        grid.style = if (recording) "Off" else gridStyle
        grid.matte = ratio()
        grid.invalidate()
    }

    private fun setVideoMode(video: Boolean) {
        if (recording || busy || video == videoMode) return
        videoMode = video
        panel = null
        restart()
        buildOverlay()
    }

    private fun buildPanel(): View? {
        val key = panel ?: return null
        val box = linear(true).apply { setPadding(dp(10), dp(4), dp(10), dp(4)) }
        box.background = glass(18)
        fun chips(title: String, options: List<Triple<String, Boolean, () -> Unit>>) {
            if (title.isNotEmpty()) box.add(label(title, 10f, 0xFFBBBBBB.toInt()), -2, -2, 1)
            val row = linear(false)
            options.forEachIndexed { i, (name, on, pick) ->
                val chip = label(name, 13f, if (on) Color.BLACK else Color.WHITE)
                chip.background = glass(18, if (on) ACCENT else theme.panel)
                chip.setPadding(dp(4), dp(4), dp(4), dp(4))
                chip.maxLines = 2
                chip.setAutoSizeTextTypeUniformWithConfiguration(7, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                chip.turns()
                chip.pressable()
                chip.setOnClickListener { pick(); buildOverlay() }
                if (panel != shownPanel) chip.appear(0f, 40L * i)
                row.add(chip, dp(58), dp(58), 3)
            }
            box.add(HorizontalScrollView(this).apply { addView(row) }, -2, -2, 0)
        }
        fun option(name: String, on: Boolean, pick: () -> Unit) = Triple(name, on, pick)
        when (key) {
            "rate" -> if (!recording) {
                chips("MBPS", listOf(30, 50, 80, 100, 130).map { b -> option("$b", b == bitrate) { bitrate = b } })
                addBitrateSlider(box)
            }
            "grid" -> chips("GRID", listOf("Off", "3x3", "4x4", "Golden", "Diagonal", "Center", "Safe area")
                .map { name -> option(name, name == gridStyle) { gridStyle = name } })
            "process" -> if (!recording) {
                chips("PROCESSING", listOf("Standard", "Safe", "Minimal", "Native").map { name ->
                    option(name, name == process) {
                        if (name == "Native" && !canLog()) say("This lens has no custom curve; use Minimal")
                        else { process = name; updatePreview() }
                    }
                })
                box.add(label(processHint(), 11f, 0xFFBBBBBB.toInt()))
                chips("SHARPEN", listOf(-1, 0, 1, 2, 3).map { level ->
                    option(levelName(level), level == sharpenLevel) { sharpenLevel = level; updatePreview() }
                })
                chips("NOISE REDUCTION", (listOf(-1) + noiseChoices()).map { level ->
                    option(levelName(level), level == noiseLevel) { noiseLevel = level; updatePreview() }
                })
                if (sharpenLevel > 0) box.add(label("Sharpening 1-3 is added to the recording, not the preview", 11f))
                box.add(label(processReport(), 11f, ACCENT).also { it.tag = "processReport" })
                chips("", listOf(option("Done", false) { panel = null }))
            }
            "res" -> if (!recording && videoMode && rawVideo) {
                chips("RAW SIZE", listOf(
                    option("Half", rawHalf) { rawHalf = true },
                    option("Full", !rawHalf) { rawHalf = false }))
                box.add(label("Full size may drop frames", 11f))
                chips("FPS", listOf(24, 30, 60).map { f -> option("$f", f == chosenFps) { chosenFps = f; updatePreview() } })
            } else if (!recording && videoMode) {
                val sizes = videoSizes()
                chips("SIZE", sizes.mapIndexed { i, (w, h) ->
                    option("$w\n$h" + if (w * 3 == h * 4) " OG" else "", i == sizeIndex % sizes.size) {
                        sizeIndex = i; restart()
                    }
                })
                chips("FPS", listOf(24, 30, 60).map { f -> option("$f", f == chosenFps) { chosenFps = f; updatePreview() } })
            }
            "stab" -> if (!recording) chips("STABILIZE", stabOptions().map { name ->
                option(name, name == activeStab()) { stabMode = name; updatePreview() }
            })
            "flash" -> if (hasFlash()) chips("FLASH", flashOptions().map { name ->
                option(name, name == activeFlash()) { flash = name; updatePreview() }
            }) else box.add(label("This lens has no flash"))
            "assist" -> chips("FOCUS ASSIST", listOf(
                option("Off", !assistPeak && !assistZoom) { assistPeak = false; assistZoom = false },
                option("Peaking", assistPeak) { assistPeak = !assistPeak },
                option("Zoom 2x", assistZoom) { assistZoom = !assistZoom }))
            "ratio" -> if (!recording) chips("", ratios().map { (name, value) ->
                option(name, value == ratio()) {
                    if (videoMode) { videoRatio = value } else { photoRatio = value }
                    Unit
                }
            })
            "format" -> if (!recording) {
                if (videoMode) chips("CODEC", listOf(
                    option("HEVC", !useAvc && !rawVideo) { useAvc = false; rawVideo = false; restart() },
                    option("H.264", useAvc && !rawVideo) { useAvc = true; rawVideo = false; restart() },
                    option("MCRAW", rawVideo) { rawVideo = true; restart() }))
                else chips("PHOTO", listOf(
                    option("RAW + JPG", saveRaw) { saveRaw = true },
                    option("JPG only", !saveRaw) { saveRaw = false }))
            }
            "log" -> if (!recording) chips("PROFILE", listOf(
                option("Standard", !logOn) { logOn = false; updatePreview() },
                option("Ikaris Log", logOn) { if (canLog()) { logOn = true; updatePreview() } else say("This lens has no custom curve") }))
            "settings" -> {
                if (!recording) chips("MBPS", listOf(30, 50, 80, 100, 130).map { b -> option("$b", b == bitrate) { bitrate = b } })
                chips("THEME", Theme.all.map { t -> option(t.title, t.title == theme.title) {
                    theme = t
                    ACCENT = t.accent
                    Theme.save(this, t)
                } })
                chips("", listOf(option("Audio", audioOn) { audioOn = !audioOn },
                    option("Render", false) { openRenderer() },
                    option("Done", false) { panel = null }))
            }
            "flicker" -> if (!recording) {
                chips("FLICKER-FREE", listOf("Auto", "50 Hz", "60 Hz").map { name ->
                    option(name, name == flicker) {
                        flicker = name
                        getSharedPreferences("ikaris", MODE_PRIVATE).edit().putString("flicker", name).apply()
                        exposure = steady(exposure)
                        updatePreview()
                    }
                })
                box.add(label(if (flicker == "Auto") "The phone handles flicker while exposure is automatic"
                    else "Shutter moves in 1/${mains() * 2} s steps. Use Auto in daylight.", 11f, 0xFFBBBBBB.toInt()))
            }
            "keys" -> {
                chips("VOLUME BUTTONS", listOf("Record", "Zoom", "EV", "Focus", "Volume").map { name ->
                    option(name, name == volumeAction) {
                        volumeAction = name
                        getSharedPreferences("ikaris", MODE_PRIVATE).edit().putString("volume", name).apply()
                    }
                })
                box.add(label(when (volumeAction) {
                    "Record" -> "Either button records or takes a photo"
                    "Volume" -> "Buttons change the phone's volume"
                    else -> "Up increases, down decreases"
                }, 11f, 0xFFBBBBBB.toInt()))
            }
            "ev" -> {
                if (!::chars.isInitialized) return null
                if (evRange().first == evRange().last) box.add(label("This lens has no exposure compensation"))
                else if (isLocked("iso") && isLocked("shutter"))
                    box.add(label("ISO and shutter are both locked. Unlock one to use EV."))
                else {
                    chips("", listOf(option("RESET 0", ev == 0) { ev = 0; updatePreview() }))
                    addSlider(box, "ev")
                }
            }
            else -> {
                if (!::chars.isInitialized) return null
                val exposureKey = key == "iso" || key == "shutter"
                if (exposureKey && !manualSensor()) box.add(label("This lens has no manual exposure"))
                else if (key == "focus" && nearest() <= 0f) box.add(label("This lens has fixed focus"))
                else {
                    chips("", listOf(
                        option("AUTO", !isLocked(key)) { unlock(key) },
                        option("LOCK", isLocked(key)) { lock(key) }))
                    if (key == "focus" && videoMode) chips("AUTO FOCUS", listOf(
                        option("Steady", steadyAf) { steadyAf = true },
                        option("Continuous", !steadyAf) { steadyAf = false; holding = false; updatePreview() }))
                    addSlider(box, key)
                    if (key == "iso" && maxBoost() > 100) chips("BOOST", listOf(100, 200, 400, 800)
                        .filter { it <= maxBoost() }.map { b ->
                            option("${b / 100}x", b == minOf(boost, maxBoost())) { boost = b; updatePreview() }
                        })
                }
            }
        }
        return box
    }

    private fun addSlider(box: LinearLayout, key: String) {
        val min: Double
        val max: Double
        val start: Double
        var log = false
        when (key) {
            "iso" -> {
                val r = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return
                min = r.lower.toDouble(); max = r.upper.toDouble(); start = iso.toDouble(); log = true
            }
            "shutter" -> {
                val r = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
                min = r.lower.toDouble()
                max = if (videoMode) (1_000_000_000L / chosenFps).toDouble() else r.upper.toDouble()
                start = exposure.toDouble(); log = true
            }
            "ev" -> { min = evRange().first.toDouble(); max = evRange().last.toDouble(); start = ev.toDouble() }
            "focus" -> { min = 0.0; max = nearest().toDouble(); start = focus.toDouble() }
            "wb" -> { min = 2300.0; max = 10000.0; start = kelvin.toDouble() }
            else -> { min = -50.0; max = 50.0; start = tint.toDouble() }
        }
        if (max <= min) return
        val bar = SeekBar(this)
        bar.max = 1000
        val current = start.coerceIn(min, max)
        bar.progress = ((if (log) ln(current / min) / ln(max / min) else (current - min) / (max - min)) * 1000).roundToInt()
        bar.progressTintList = ColorStateList.valueOf(ACCENT)
        bar.thumbTintList = ColorStateList.valueOf(ACCENT)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (key != "ev" && !isLocked(key)) lock(key)
                val v = if (log) min * (max / min).pow(p / 1000.0) else min + (max - min) * p / 1000
                when (key) {
                    "iso" -> iso = v.roundToInt()
                    "shutter" -> exposure = steady(v.toLong())
                    "ev" -> ev = v.roundToInt()
                    "focus" -> focus = v.toFloat()
                    "wb" -> { kelvin = (v / 50).roundToInt() * 50; applyKelvin() }
                    else -> { tint = v.roundToInt(); applyKelvin() }
                }
                updatePreview()
                refreshValues()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { buildOverlay() }
        })
        box.add(bar, dp(280), dp(32), 0)
    }

    private fun addBitrateSlider(box: LinearLayout) {
        val text = label("Custom: $bitrate Mbps", 12f)
        val bar = SeekBar(this)
        bar.max = 24 // 10 to 130 in steps of 5
        bar.progress = (bitrate - 10) / 5
        bar.progressTintList = ColorStateList.valueOf(ACCENT)
        bar.thumbTintList = ColorStateList.valueOf(ACCENT)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                bitrate = 10 + p * 5
                text.text = "Custom: $bitrate Mbps"
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { buildOverlay() }
        })
        box.add(text, -2, -2, 0)
        box.add(bar, dp(280), dp(32), 0)
    }

    private fun processHint() = when (process) {
        "Safe" -> "Normal contrast. Sharpening off, noise reduction at its lowest."
        "Minimal" -> "Phone colour and contrast. Sharpening and noise reduction off."
        "Native" -> "Lifted shadows and muted colour. Sharpening and noise reduction off."
        else -> "The phone's normal processing."
    }

    private fun levelName(level: Int) = when (level) { -1 -> "Auto"; 0 -> "Off"; else -> "$level" }

    private val noiseModes = intArrayOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF,
        CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_FAST,
        CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)

    private fun noiseAvailable() = if (::chars.isInitialized)
        chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf() else intArrayOf()

    private fun noiseChoices() = (0..3).filter { noiseModes[it] in noiseAvailable() }

    private fun canDisableShading() = ::chars.isInitialized && CameraMetadata.SHADING_MODE_OFF in
        (chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: intArrayOf())

    /** What the camera says it actually applied, which may differ from the request. */
    private fun processReport(): String {
        val r = lastResult ?: return ""
        val names = mapOf(0 to "off", 1 to "fast", 2 to "high", 3 to "minimal", 4 to "zero-lag")
        val noise = names[r.get(CaptureResult.NOISE_REDUCTION_MODE)] ?: "?"
        val edge = names[r.get(CaptureResult.EDGE_MODE)] ?: "?"
        val tone = if (r.get(CaptureResult.TONEMAP_MODE) == CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            "Ikaris" else "phone"
        return "Camera reports: noise $noise, sharpening $edge, curve $tone"
    }

    private fun maxBoost() = if (::chars.isInitialized)
        chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.upper ?: 100 else 100

    /** Asks the image processor to do less. Only modes the lens lists are requested. */
    private fun applyProcessing(b: CaptureRequest.Builder) {
        if (!vignetteFix && canDisableShading()) b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_OFF)
        if (!videoMode || rawVideo) return
        val noise = noiseAvailable()
        val wanted = when {
            noiseLevel >= 0 -> listOf(noiseModes[noiseLevel])
            process == "Safe" -> listOf(noiseModes[1], noiseModes[2], noiseModes[0])
            process != "Standard" -> listOf(noiseModes[0], noiseModes[1], noiseModes[2])
            else -> emptyList()
        }
        wanted.firstOrNull { it in noise }?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        // Chosen sharpening levels are added by Ikaris, so the phone's own is switched off
        val edge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        if ((sharpenLevel >= 0 || process != "Standard") && CameraMetadata.EDGE_MODE_OFF in edge)
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        if (process == "Native" && !logOn && canLog()) applyCurve(b) { x -> nativeCurve(x) }
    }

    private fun sharpenAmount() = floatArrayOf(0f, 0.25f, 0.5f, 0.9f)[sharpenLevel.coerceAtLeast(0)]

    private fun interpolate(x: Float, xs: FloatArray, ys: FloatArray): Float {
        if (x <= xs.first()) return ys.first()
        for (i in 1 until xs.size) if (x <= xs[i])
            return ys[i - 1] + (ys[i] - ys[i - 1]) * (x - xs[i - 1]) / (xs[i] - xs[i - 1]).coerceAtLeast(1e-6f)
        return ys.last()
    }

    /** Tone levels measured from a reference app: phone's normal output in, flat output out. */
    private val levelsIn = floatArrayOf(0f, 15f, 21f, 27f, 37f, 50f, 58f, 74f, 89f, 98f, 108f, 116f, 131f, 179f, 226f, 255f)
    private val levelsOut = floatArrayOf(52f, 68f, 77f, 85f, 95f, 106f, 112f, 122f, 131f, 137f, 142f, 147f, 164f, 212f, 228f, 245f)

    private fun nativeCurve(x: Float): Float {
        val reported = phoneCurve
        val normal = if (reported != null) interpolate(x, FloatArray(reported.size / 2) { reported[it * 2] },
            FloatArray(reported.size / 2) { reported[it * 2 + 1] })
        else if (x <= 0.0031308f) 12.92f * x else 1.055f * x.pow(1 / 2.4f) - 0.055f
        return interpolate(normal * 255f, levelsIn, levelsOut) / 255f
    }

    /** Keeps the phone's own tone curve, if the camera reports a believable one. */
    private fun rememberCurve(result: CaptureResult) {
        if (result.get(CaptureResult.TONEMAP_MODE) == CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE) return
        val curve = result.get(CaptureResult.TONEMAP_CURVE) ?: return
        val count = curve.getPointCount(TonemapCurve.CHANNEL_GREEN)
        val points = FloatArray(count * 2)
        for (i in 0 until count) curve.getPoint(TonemapCurve.CHANNEL_GREEN, i).let {
            points[i * 2] = it.x
            points[i * 2 + 1] = it.y
        }
        val grey = interpolate(0.18f, FloatArray(count) { points[it * 2] }, FloatArray(count) { points[it * 2 + 1] })
        if (count > 4 && grey in 0.3f..0.6f) phoneCurve = points
    }

    private fun applyCurve(b: CaptureRequest.Builder, curve: (Float) -> Float) {
        val count = minOf(64, chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 64)
        val points = FloatArray(count * 2)
        for (i in 0 until count) {
            val x = (i / (count - 1f)).pow(2) // more points in the shadows
            points[i * 2] = x
            points[i * 2 + 1] = curve(x).coerceIn(0f, 1f)
        }
        b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
        b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(points, points, points))
    }

    private fun say(text: String) = runOnUiThread { message = text; status?.text = text }

    private fun refreshValues() {
        listOf("iso", "shutter", "ev", "focus", "wb", "tint").forEach {
            controls.findViewWithTag<TextView>(it)?.text = valueText(it)
        }
    }

    private fun valueText(key: String): String {
        val r = lastResult
        return when (key) {
            "iso" -> if (lockIso) "$iso" else if (lockShutter) "$iso" else
                r?.get(CaptureResult.SENSOR_SENSITIVITY)?.toString() ?: "-"
            "shutter" -> {
                val ns = if (lockShutter || lockIso) steady(exposure) else r?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                if (ns == null) "-" else if (ns < 500_000_000L) "1/${(1e9 / ns).roundToInt()}" else "%.1fs".format(ns / 1e9)
            }
            "ev" -> if (isLocked("iso") && isLocked("shutter")) "—"
                else if (ev == 0) "0.0" else "%+.1f".format(ev * evStep())
            "focus" -> {
                val d = if (lockFocus) focus else r?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                if (d < 0.05f) "∞" else "%.2fm".format(1 / d)
            }
            "wb" -> if (lockWb) "${kelvin}K" else r?.get(CaptureResult.COLOR_CORRECTION_GAINS)
                ?.let { "${estimateKelvin(it.red, it.blue)}K" } ?: "AUTO"
            else -> if (lockWb) "$tint" else "0"
        }
    }

    // ---------------------------------------------------------------- flicker and volume keys

    private fun mains() = when (flicker) { "50 Hz" -> 50; "60 Hz" -> 60; else -> 0 }

    /** The nearest shutter time that takes in a whole number of light pulses. */
    private fun steady(time: Long): Long {
        if (mains() == 0) return time
        val step = 1_000_000_000L / (2 * mains())
        val longest = if (videoMode) 1_000_000_000L / chosenFps else 1_000_000_000L
        val most = maxOf(1L, (longest + 1000) / step)
        return ((time + step / 2) / step).coerceIn(1L, most) * step
    }

    private fun maxZoom() = if (::chars.isInitialized)
        chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 1f else 1f

    private fun volumeKey(code: Int) = volumeAction != "Volume" &&
        (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        volumeKey(keyCode) || super.onKeyUp(keyCode, event)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!volumeKey(keyCode)) return super.onKeyDown(keyCode, event)
        val step = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
        when (volumeAction) {
            // Holding the button down must not start and stop over and over
            "Record" -> if (event.repeatCount == 0 && !busy) fire()
            "Zoom" -> {
                zoom = (zoom * 1.06f.pow(step)).coerceIn(1f, maxOf(1f, maxZoom()))
                updatePreview()
                say(if (rawRecorder != null || rawVideo && videoMode) "Zoom is not recorded in MCRAW"
                    else "Zoom %.1f×".format(zoom))
            }
            "EV" -> if (evRange().first == evRange().last || isLocked("iso") && isLocked("shutter")) {
                say("EV is not available while ISO and shutter are locked")
            } else {
                ev = (ev + step).coerceIn(evRange())
                updatePreview()
                refreshValues()
                say("EV %+.1f".format(ev * evStep()))
            }
            "Focus" -> if (!pro) say("Turn on Pro to focus with the buttons")
            else if (nearest() <= 0f) say("This lens has fixed focus")
            else {
                val first = !isLocked("focus")
                if (first) lock("focus")
                // Up moves focus further away
                focus = (focus - step * nearest() / 60).coerceIn(0f, nearest())
                updatePreview()
                if (first) buildOverlay() else refreshValues()
                say("Focus " + valueText("focus"))
            }
        }
        return true
    }

    // ---------------------------------------------------------------- locking

    private fun manualSensor() = ::chars.isInitialized && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in
        (chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf())

    private fun nearest() = if (::chars.isInitialized)
        chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f else 0f

    private fun isLocked(key: String) = pro && when (key) {
        "iso" -> lockIso
        "shutter" -> lockShutter
        "focus" -> lockFocus
        "wb", "tint" -> lockWb
        else -> false
    }

    private fun lock(key: String) {
        val r = lastResult
        when (key) {
            "iso", "shutter" -> {
                if (!lockIso && !lockShutter) {
                    r?.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso = it }
                    r?.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exposure = it }
                }
                if (key == "iso") lockIso = true else lockShutter = true
            }
            "focus" -> {
                if (!lockFocus) r?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focus = it }
                lockFocus = true
            }
            else -> {
                if (!lockWb) r?.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let {
                    redGain = it.red; blueGain = it.blue
                    kelvin = estimateKelvin(it.red, it.blue); tint = 0
                }
                lockWb = true
            }
        }
        updatePreview()
    }

    private fun unlock(key: String) {
        when (key) {
            "iso" -> lockIso = false
            "shutter" -> lockShutter = false
            "focus" -> lockFocus = false
            else -> lockWb = false
        }
        updatePreview()
    }

    private fun evRange(): IntRange {
        val range = if (::chars.isInitialized)
            chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) else null
        return if (range == null) 0..0 else range.lower..range.upper
    }

    private fun evStep() = if (::chars.isInitialized)
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f else 0f

    /** EV only applies in Pro, where its control can be seen. */
    private fun bias() = if (pro) ev else 0

    private fun anythingHeld() = listOf("iso", "shutter", "focus", "wb").any { isLocked(it) } || ev != 0

    /** Freeze exposure, focus and white balance at what they are right now. */
    private fun lockAll() {
        if (lastResult == null) return say("Camera is still starting")
        if (manualSensor()) { lock("iso"); lock("shutter") }
        if (nearest() > 0f) lock("focus")
        if (transform != null) lock("wb")
        panel = null
        buildOverlay()
    }

    private fun resetAll() {
        lockIso = false
        lockShutter = false
        lockFocus = false
        lockWb = false
        ev = 0
        tint = 0
        boost = 100
        panel = null
        holding = false
        updatePreview()
        buildOverlay()
    }

    // ---------------------------------------------------------------- white balance

    private fun illuminant(code: Int) = when (code) {
        17 -> 2856.0; 23 -> 5003.0; 20 -> 5503.0; 21 -> 6504.0; 22 -> 7504.0; else -> 5000.0
    }

    /** Red and blue gains for a colour temperature, from the sensor's own colour matrices. */
    private fun gainsFor(k: Int): Pair<Float, Float> {
        val fallback = 2f * (k / 5600f).pow(0.5f) to 1.8f * (5600f / k).pow(0.7f)
        if (!::chars.isInitialized) return fallback
        val m1 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return fallback
        val m2 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2) ?: m1
        val t1 = illuminant(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 17)
        val t2 = illuminant(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 21)
        val t = k.toDouble()
        val w = if (t1 == t2) 0.0 else ((1 / t - 1 / t1) / (1 / t2 - 1 / t1)).coerceIn(0.0, 1.0)
        val x = if (t < 4000) -0.2661239e9 / t.pow(3) - 0.2343589e6 / t.pow(2) + 0.8776956e3 / t + 0.179910
                else -3.0258469e9 / t.pow(3) + 2.1070379e6 / t.pow(2) + 0.2226347e3 / t + 0.240390
        val y = when {
            t < 2222 -> -1.1063814 * x.pow(3) - 1.34811020 * x.pow(2) + 2.18555832 * x - 0.20219683
            t < 4000 -> -0.9549476 * x.pow(3) - 1.37418593 * x.pow(2) + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x.pow(3) - 5.87338670 * x.pow(2) + 3.75112997 * x - 0.37001483
        }
        val white = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val camera = DoubleArray(3) { row ->
            (0..2).sumOf { col ->
                val a = m1.getElement(col, row).toDouble()
                val b = m2.getElement(col, row).toDouble()
                (a + (b - a) * w) * white[col]
            }
        }
        if (camera.any { it <= 0.0 }) return fallback
        return (camera[1] / camera[0]).toFloat() to (camera[1] / camera[2]).toFloat()
    }

    private fun estimateKelvin(red: Float, blue: Float): Int = (23..100).map { it * 100 }.minByOrNull {
        val (r, b) = gainsFor(it)
        abs(ln(r / b) - ln(red / blue))
    } ?: 5600

    private fun applyKelvin() {
        val (r, b) = gainsFor(kelvin)
        val shift = 1f + tint / 200f
        redGain = (r * shift).coerceAtLeast(1f)
        blueGain = (b * shift).coerceAtLeast(1f)
    }

    // ---------------------------------------------------------------- metering

    /** Reads the preview for the histogram, and drives whichever of ISO or shutter is still auto. */
    private val meter = object : Runnable {
        override fun run() {
            if (!resumed) return
            measure()
            root.postDelayed(this, 120)
        }
    }

    private fun measure() {
        if (session == null || !texture.isAvailable) return
        val bitmap: Bitmap = texture.getBitmap(64, 64) ?: return
        val pixels = IntArray(64 * 64)
        bitmap.getPixels(pixels, 0, 64, 0, 0, 64, 64)
        bitmap.recycle()
        val bins = IntArray(64)
        var light = 0f
        val curved = logOn && videoMode
        for (p in pixels) {
            val luma = (0.2126f * Color.red(p) + 0.7152f * Color.green(p) + 0.0722f * Color.blue(p)) / 255f
            bins[(luma * 63).toInt().coerceIn(0, 63)]++
            light += if (curved) LogCurve.decode(luma) else luma.pow(2.2f)
        }
        light /= pixels.size
        if (rawRecorder == null) {
            updatePeaking()
        }
        if (ticks % 40 == 0) battery?.text = batteryText()
        holdFocus(pixels)
        if (showHistogram) histogram.bins = bins
        if (++ticks % 4 == 0) {
            refreshValues()
            controls.findViewWithTag<TextView>("processReport")?.text = processReport()
        }

        val isoLocked = isLocked("iso")
        val shutterLocked = isLocked("shutter")
        if (!isoLocked && !shutterLocked) {
            // Remember the brightness full auto chose, to hold it once one value is locked
            if (lastResult != null) targetLight = (light / 2f.pow(bias() * evStep())).coerceIn(0.08f, 0.3f)
            return
        }
        if (isoLocked && shutterLocked || !manualSensor()) return
        val error = ln(targetLight * 2f.pow(bias() * evStep()) / light.coerceAtLeast(0.001f))
        if (abs(error) < 0.12f) return
        val factor = exp(error * 0.4f).coerceIn(0.75f, 1.33f)
        if (isoLocked) {
            val range = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return
            val longest = if (videoMode) 1_000_000_000L / chosenFps else 66_666_666L
            if (mains() == 0) {
                exposure = (exposure * factor.toDouble()).toLong()
                    .coerceIn(range.lower, maxOf(range.lower, minOf(longest, range.upper)))
            } else {
                // Only move a step when the wanted time is clearly closer to it, to stop hunting
                val now = steady(exposure)
                val wanted = now * (targetLight * 2f.pow(bias() * evStep()) / light.coerceAtLeast(0.001f)).toDouble()
                val next = steady(wanted.toLong())
                if (next == now || abs(ln(wanted / now)) < 0.65 * abs(ln(next.toDouble() / now))) return
                exposure = next
            }
        } else {
            val range = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return
            var next = (iso * factor).roundToInt()
            if (next == iso) next += if (error > 0) 1 else -1
            iso = next.coerceIn(range.lower, range.upper)
        }
        updatePreview()
    }

    /**
     * Once video autofocus has settled, hold that distance until the picture changes.
     * This stops the small back-and-forth of continuous focus on a still scene.
     */
    private fun holdFocus(pixels: IntArray) {
        if (!videoMode || !steadyAf || isLocked("focus") || nearest() <= 0f) {
            holding = false
            settled = 0
            return
        }
        val pattern = FloatArray(pixels.size) { Color.green(pixels[it]) / 255f }
        val mean = pattern.average().toFloat()
        for (i in pattern.indices) pattern[i] -= mean
        val held = heldPattern
        if (holding && held != null) {
            var change = 0f
            for (i in pattern.indices) change += abs(pattern[i] - held[i])
            if (change / pattern.size > 0.045f) {
                holding = false
                settled = 0
                updatePreview()
            }
            return
        }
        val focused = lastResult?.get(CaptureResult.CONTROL_AF_STATE) ==
            CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED
        settled = if (focused) settled + 1 else 0
        if (settled >= 6) {
            heldFocus = lastResult?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: return
            heldPattern = pattern
            holding = true
            updatePreview()
        }
    }

    // ---------------------------------------------------------------- video sizes

    private val encoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && it.isHardwareAccelerated }
    }

    /** 3264x2448 records in H.264; other sizes follow the codec choice. */
    private fun mime(w: Int, h: Int) = if (useAvc || (w == 3264 && h == 2448)) "video/avc" else "video/hevc"

    private fun encodes(w: Int, h: Int, fps: Int) = encoders.any { codec ->
        mime(w, h) in codec.supportedTypes && codec.getCapabilitiesForType(mime(w, h))
            .videoCapabilities?.areSizeAndRateSupported(w, h, fps.toDouble()) == true
    }

    private fun videoSizes(): List<Pair<Int, Int>> {
        val fallback = listOf(1920 to 1080)
        if (!::chars.isInitialized) return fallback
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaRecorder::class.java) ?: return fallback
        fun listed(p: Pair<Int, Int>) = sizes.any { it.width == p.first && it.height == p.second }
        val big = listOf(3264 to 2448).filter { listed(it) }
        val others = listOf(1920 to 1440, 3840 to 2160, 2560 to 1440, 1920 to 1080)
            .filter { listed(it) && (encodes(it.first, it.second, 30) || encodes(it.first, it.second, 24)) }
        return (big + others).ifEmpty { fallback }
    }

    private fun videoSize() = videoSizes().let { it[sizeIndex % it.size] }

    private fun outputSize(encoded: Pair<Int, Int>) =
        if (rawVideo) rawOutput() else cropSize(encoded.first, encoded.second, videoRatio)

    private fun rawSensor() = if (::chars.isInitialized) largest(ImageFormat.RAW_SENSOR) else null

    private fun rawOutput(): Pair<Int, Int> {
        val sensor = rawSensor() ?: return 0 to 0
        val divide = if (rawHalf) 2 else 1
        val (w, h) = cropSize(sensor.width / divide, sensor.height / divide, videoRatio)
        return w / 64 * 64 to h / 16 * 16
    }

    // ---------------------------------------------------------------- capture settings

    private fun canLog() = ::chars.isInitialized && CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in
        (chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf())

    private fun applySettings(b: CaptureRequest.Builder) {
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val frame = 1_000_000_000L / chosenFps
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        if (videoMode) {
            val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val range: Range<Int>? = ranges?.firstOrNull { it.lower == chosenFps && it.upper == chosenFps }
                ?: ranges?.firstOrNull { it.lower == chosenFps }
            range?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }

        if ((isLocked("iso") || isLocked("shutter")) && manualSensor()) {
            val time = if (videoMode) steady(exposure).coerceAtMost(frame) else steady(exposure)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, if (videoMode) frame else maxOf(33_333_333L, time))
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, when {
                !videoMode && activeFlash() == "On" -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                !videoMode && activeFlash() == "Auto" -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            })
        }

        if (isLocked("focus") && CameraMetadata.CONTROL_AF_MODE_OFF in afModes) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, nearest()))
        } else if (holding && videoMode && CameraMetadata.CONTROL_AF_MODE_OFF in afModes) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, heldFocus)
        } else {
            val af = if (videoMode) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                     else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            if (af in afModes) b.set(CaptureRequest.CONTROL_AF_MODE, af)
        }

        val bands = when (mains()) {
            50 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
            60 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
            else -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
        }
        if (bands in (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: intArrayOf()))
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, bands)
        if (maxZoom() > 1f) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(1f, maxZoom()))

        b.set(CaptureRequest.FLASH_MODE,
            if (activeFlash() == "Torch") CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)

        val stab = activeStab()
        if (hasOis()) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (stab == "OIS" || stab == "OIS+EIS" || stab == "Max") CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        if (videoMode && videoStabModes().isNotEmpty()) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, when (stab) {
            "EIS", "OIS+EIS" -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            "Max" -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        })

        val matrix = transform
        if (isLocked("wb") && matrix != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(redGain, 1f, 1f, blueGain))
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        }

        if (evRange().first != evRange().last)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, bias().coerceIn(evRange()))
        applyProcessing(b)
        if (logOn && videoMode && canLog()) applyCurve(b) { x -> LogCurve.encode(x) }
        if (maxBoost() > 100) b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST,
            if (isLocked("iso") || isLocked("shutter")) minOf(boost, maxBoost()) else 100)
    }

    // ---------------------------------------------------------------- camera

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!resumed || opening || device != null || !texture.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val id = lenses[lens]
            chars = manager.getCameraCharacteristics(id)
            buildOverlay()
            opening = true
            manager.openCamera(id, mainExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    if (!resumed || camera.id != lenses[lens]) {
                        camera.close()
                        openCamera()
                        return
                    }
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
                    say("Camera $id error $error")
                }
            })
        } catch (e: Exception) {
            opening = false
            say("Cannot open camera: ${e.message}")
        }
    }

    private fun previewWidthHeight(): Pair<Int, Int> {
        val sensor = if (videoMode && rawVideo) rawSensor() else null
        val (vw, vh) = if (sensor != null) 4 to 3 else if (videoMode) videoSize() else 4 to 3
        val all = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            .getOutputSizes(SurfaceTexture::class.java)
        val size = all.filter { it.width.toLong() * vh == it.height.toLong() * vw && it.height <= 1080 }
            .maxByOrNull { it.width } ?: all[0]
        return size.width to size.height
    }

    private fun sizePreview() {
        if (!::chars.isInitialized || root.width == 0) return
        val (w, h) = previewWidthHeight()
        val across = if (portrait) h else w
        val down = if (portrait) w else h
        val scale = minOf(root.width / across.toFloat(), root.height / down.toFloat())
        val vw = (across * scale).toInt()
        val vh = (down * scale).toInt()
        val current = texture.layoutParams
        if (current.width != vw || current.height != vh) {
            texture.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
            grid.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
            peaks.layoutParams = FrameLayout.LayoutParams(vw, vh, Gravity.CENTER)
        }
        texture.post { rotatePreview() }
    }

    private fun rotatePreview() {
        if (!::chars.isInitialized) return
        val (w, h) = previewWidthHeight()
        val vw = texture.width.toFloat()
        val vh = texture.height.toFloat()
        val matrix = Matrix()
        val turn = display?.rotation ?: Surface.ROTATION_0
        val view = RectF(0f, 0f, vw, vh)
        if (turn == Surface.ROTATION_90 || turn == Surface.ROTATION_270) {
            val buffer = RectF(0f, 0f, h.toFloat(), w.toFloat())
            buffer.offset(view.centerX() - buffer.centerX(), view.centerY() - buffer.centerY())
            matrix.setRectToRect(view, buffer, Matrix.ScaleToFit.FILL)
            val scale = maxOf(vh / h, vw / w)
            matrix.postScale(scale, scale, view.centerX(), view.centerY())
            matrix.postRotate(90f * (turn - 2), view.centerX(), view.centerY())
        } else if (turn == Surface.ROTATION_180) {
            matrix.postRotate(180f, view.centerX(), view.centerY())
        }
        texture.setTransform(matrix)
        previewMatrix.set(matrix)
    }

    private fun largest(format: Int) = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(format)?.maxByOrNull { it.width.toLong() * it.height }

    private fun createSession(surfaces: List<Surface>, ready: () -> Unit) {
        val camera = device ?: return
        try {
            camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                surfaces.map { OutputConfiguration(it) }, mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (device !== camera) return
                        session = s
                        ready()
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (recording) {
                            stopRecording()
                            say("Record failed: camera rejected this size")
                        } else say("Camera setup failed")
                    }
                }))
        } catch (e: Exception) {
            say("Camera setup failed: ${e.message}")
        }
    }

    private fun startPreview() {
        sizePreview()
        // Runs after the layout pass, so the buffer size set next is not overwritten
        root.post { configurePreview() }
    }

    private fun configurePreview() {
        if (device == null || recording) return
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
        if (videoMode && rawVideo) {
            val size = rawSensor()
            if (size == null) say("This lens has no RAW") else {
                rawReader = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 5).also {
                    it.setOnImageAvailableListener({ r ->
                        try {
                            r.acquireNextImage()?.use { image -> rawRecorder?.accept(image, frameJson(image)) }
                        } catch (e: Exception) {
                            say("RAW error: ${e.message}")
                        }
                    }, rawHandler)
                    surfaces.add(it.surface)
                }
            }
        }
        createSession(surfaces) { updatePreview(); reveal() }
    }

    private fun updatePreview() {
        val camera = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        try {
            val b = camera.createCaptureRequest(
                if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview)
            if (recording) {
                if (rawRecorder != null) rawReader?.let { b.addTarget(it.surface) }
                else (cropPipe?.input ?: recorder?.surface)?.let { b.addTarget(it) }
            }
            applySettings(b)
            s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    lastResult = result
                    if (recording) countMissed(result)
                    rememberCurve(result)
                    if (r.get(CaptureRequest.CONTROL_AWB_MODE) == CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { transform = it }
                    }
                }
            }, handler)
        } catch (e: Exception) {
            say("Preview error: ${e.message}")
        }
    }

    /** A gap of more than one frame time between exposures means frames were skipped. */
    private fun countMissed(result: CaptureResult) {
        val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        val frame = 1_000_000_000.0 / chosenFps
        if (lastStamp != 0L) missed += maxOf(0, ((stamp - lastStamp) / frame).roundToInt() - 1)
        lastStamp = stamp
    }

    // ---------------------------------------------------------------- photo

    private fun takePhoto() {
        val camera = device ?: return
        val s = session ?: return
        val preview = previewSurface ?: return
        if (busy || jpegReader == null) return
        busy = true
        val wantsFlash = activeFlash() == "On" || activeFlash() == "Auto"
        val autoExposure = !((isLocked("iso") || isLocked("shutter")) && manualSensor())
        if (!wantsFlash || !autoExposure) return shoot()
        try {
            val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(preview)
            applySettings(b)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            s.capture(b.build(), null, handler)
            root.postDelayed({ shoot() }, 900)
        } catch (e: Exception) {
            busy = false
            say("Flash failed: ${e.message}")
        }
    }

    private fun shoot() {
        val camera = device
        val s = session
        val jpeg = jpegReader
        if (camera == null || s == null || jpeg == null) {
            busy = false
            return
        }
        try {
            val b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(jpeg.surface)
            val wantRaw = saveRaw && rawReader != null
            if (wantRaw) b.addTarget(rawReader!!.surface)
            applySettings(b)
            // With manual exposure the flash is fired directly
            if (activeFlash() == "On" && (isLocked("iso") || isLocked("shutter")))
                b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_SINGLE)
            b.set(CaptureRequest.JPEG_ORIENTATION, outputRotation())
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    if (wantRaw) { pendingResult = result; saveDngIfReady() }
                    finishShot()
                }
                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    say("Capture failed")
                    finishShot()
                }
            }, handler)
        } catch (e: Exception) {
            busy = false
            say("Capture failed: ${e.message}")
        }
    }

    private fun finishShot() = runOnUiThread { root.postDelayed({ busy = false }, 700) }

    private fun outputRotation(): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        return if (front) (sensor - rotation + 360) % 360 else (sensor + rotation) % 360
    }

    private fun newEntry(collection: Uri, name: String, mime: String): Uri = contentResolver.insert(collection,
        ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Ikaris")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })!!

    private fun publish(uri: Uri) {
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    private fun save(name: String, mime: String, after: (Uri) -> Unit = {}, write: (OutputStream) -> Unit) {
        var uri: Uri? = null
        try {
            val target = newEntry(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, name, mime)
            uri = target
            contentResolver.openOutputStream(target)!!.use(write)
            after(target)
            publish(target)
            if (mime == "image/jpeg") remember(target, mime)
            say("Saved $name")
        } catch (e: Exception) {
            uri?.let { contentResolver.delete(it, null, null) }
            say("Save failed: ${e.message}")
        }
    }

    private fun saveJpeg(image: Image) = image.use {
        val buffer = it.planes[0].buffer
        val bytes = ByteArray(buffer.remaining()).also { b -> buffer.get(b) }
        val name = "IKARIS_${System.currentTimeMillis()}.jpg"
        val wanted = photoRatio
        if (wanted == 0f) save(name, "image/jpeg") { o -> o.write(bytes) }
        else saveCropped(name, bytes, wanted)
    }

    /** Crops the long and short sides to the wanted shape and keeps the rotation tag. */
    private fun saveCropped(name: String, bytes: ByteArray, wanted: Float) {
        val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return say("Could not crop the photo")
        val long = maxOf(full.width, full.height)
        val short = minOf(full.width, full.height)
        val cropLong = if (wanted > long / short.toFloat()) long else (short * wanted).toInt()
        val cropShort = if (wanted > long / short.toFloat()) (long / wanted).toInt() else short
        val w = if (full.width >= full.height) cropLong else cropShort
        val h = if (full.width >= full.height) cropShort else cropLong
        val cut = Bitmap.createBitmap(full, (full.width - w) / 2, (full.height - h) / 2, w, h)
        val turn = ExifInterface(ByteArrayInputStream(bytes)).getAttribute(ExifInterface.TAG_ORIENTATION)
        save(name, "image/jpeg", { uri ->
            if (turn != null) contentResolver.openFileDescriptor(uri, "rw")!!.use { fd ->
                ExifInterface(fd.fileDescriptor).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, turn)
                    saveAttributes()
                }
            }
        }) { o -> cut.compress(Bitmap.CompressFormat.JPEG, 97, o) }
    }

    private fun saveDngIfReady() {
        val image = pendingRaw ?: return
        val result = pendingResult ?: return
        pendingRaw = null
        pendingResult = null
        image.use {
            val exif = when (outputRotation()) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            save("IKARIS_${System.currentTimeMillis()}.dng", "image/x-adobe-dng") { o ->
                DngCreator(chars, result).use { dng -> dng.setOrientation(exif); dng.writeImage(o, image) }
            }
        }
    }

    private fun remember(uri: Uri, mime: String) {
        lastUri = uri
        lastMime = mime
        runOnUiThread { loadThumbnail() }
    }

    private fun loadThumbnail() {
        val uri = lastUri ?: return
        handler.post {
            try {
                val bitmap = contentResolver.loadThumbnail(uri, Size(160, 160), null)
                runOnUiThread { thumb?.setImageBitmap(bitmap) }
            } catch (_: Exception) {
            }
        }
    }

    private fun openLast() {
        val uri = lastUri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, lastMime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            say("No app can open this file")
        }
    }

    // ---------------------------------------------------------------- video

    private fun startRecording() {
        if (device == null || session == null || busy || recording) return
        if (rawVideo) return startRaw()
        try {
            val uri = newEntry(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "IKARIS_${System.currentTimeMillis()}.mp4", "video/mp4")
            videoUri = uri
            val fd = contentResolver.openFileDescriptor(uri, "rw")!!
            videoFd = fd
            val audio = audioOn && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val r = MediaRecorder(this)
            recorder = r
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(fd.fileDescriptor)
            val (width, height) = videoSize()
            val avc = mime(width, height) == "video/avc"
            r.setVideoEncoder(if (avc) MediaRecorder.VideoEncoder.H264 else MediaRecorder.VideoEncoder.HEVC)
            // 8 MP at 30 fps needs H.264 High profile, level 5.1
            if (avc) r.setVideoEncodingProfileLevel(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                if (chosenFps > 30) MediaCodecInfo.CodecProfileLevel.AVCLevel52
                else MediaCodecInfo.CodecProfileLevel.AVCLevel51)
            val (outWidth, outHeight) = cropSize(width, height, videoRatio)
            r.setVideoSize(outWidth, outHeight)
            r.setVideoFrameRate(chosenFps)
            r.setVideoEncodingBitRate(bitrate * 1_000_000)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(48000)
                r.setAudioEncodingBitRate(192_000)
            }
            r.setOrientationHint(outputRotation())
            r.prepare()
            val cropped = outWidth != width || outHeight != height
            val pipe = if (cropped || sharpenAmount() > 0f)
                CropPipe(r.surface, width, height, outWidth, outHeight, sharpenAmount()) else null
            cropPipe = pipe

            session?.close()
            session = null
            recording = true
            panel = null
            message = ""
            buildOverlay()
            createSession(listOf(previewSurface!!, pipe?.input ?: r.surface)) {
                updatePreview()
                try {
                    r.start()
                    pipe?.live = true
                    recordStart = SystemClock.elapsedRealtime()
                    tick()
                } catch (e: Exception) {
                    stopRecording()
                    say("Record failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            stopRecording()
            say("Record failed: ${e.message}")
        }
    }

    private fun tick() {
        val view = timer ?: return
        if (!recording || recordStart == 0L) return
        val seconds = (SystemClock.elapsedRealtime() - recordStart) / 1000
        val clip = rawRecorder
        view.text = "%02d:%02d".format(seconds / 60, seconds % 60)
        dropView?.text = "${clip?.dropped ?: missed}\ndrop"
        if (clip != null && (clip.failed != null || freeSpace() < 500_000_000L)) {
            stopRecording()
            return
        }
        view.removeCallbacks(tickAgain)
        view.postDelayed(tickAgain, 500)
    }

    private val tickAgain = Runnable { tick() }

    /** Frame rate and bitrate read back from the finished file. */
    private fun measured(uri: Uri): String = try {
        val m = MediaMetadataRetriever()
        try {
            m.setDataSource(this, uri)
            val frames = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)!!.toDouble()
            val millis = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toDouble()
            val bits = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)!!.toLong()
            "%.1f fps, %d Mbps".format(frames * 1000 / millis, bits / 1_000_000)
        } finally {
            m.release()
        }
    } catch (e: Exception) {
        ""
    }

    private fun matrixJson(m: ColorSpaceTransform?) = JSONArray().apply {
        for (i in 0 until 9) put((m?.getElement(i % 3, i / 3)?.toFloat() ?: 0f).toDouble())
    }

    private fun cameraJson(): String {
        val blacks = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val arrangement = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            1 -> "grbg"
            2 -> "gbrg"
            3 -> "bggr"
            else -> "rggb"
        }
        // Matrix 1 is the daylight one, matrix 2 the tungsten one
        val first = illuminant(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21)
        val second = illuminant(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 17)
        val swap = first < second
        val c1 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val c2 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2) ?: c1
        val f1 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        val f2 = chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2) ?: f1
        return JSONObject()
            .put("blackLevel", JSONArray().apply { for (i in 0 until 4) put(blacks?.getOffsetForIndex(i % 2, i / 2) ?: 64) })
            .put("whiteLevel", chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023)
            .put("sensorArrangment", arrangement)
            .put("sensorArrangement", arrangement)
            .put("colorIlluminant1", "d65")
            .put("colorIlluminant2", "standarda")
            .put("colorMatrix1", matrixJson(if (swap) c2 else c1))
            .put("colorMatrix2", matrixJson(if (swap) c1 else c2))
            .put("forwardMatrix1", matrixJson(if (swap) f2 else f1))
            .put("forwardMatrix2", matrixJson(if (swap) f1 else f2))
            .put("orientationDegrees", outputRotation())
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("extraData", JSONObject().put("audioSampleRate", 48000).put("audioChannels", 1))
            .toString()
    }

    private fun frameJson(image: Image): String {
        val result = lastResult
        val point = result?.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val neutral = if (isLocked("wb")) floatArrayOf(1 / redGain, 1f, 1 / blueGain)
            else FloatArray(3) { point?.getOrNull(it)?.toFloat() ?: floatArrayOf(0.5f, 1f, 0.6f)[it] }
        val (width, height) = rawSize
        return JSONObject()
            .put("width", width)
            .put("height", height)
            .put("compressionType", 7)
            .put("asShotNeutral", JSONArray().apply { neutral.forEach { put(it.toDouble()) } })
            .put("timestamp", image.timestamp)
            .put("iso", result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0)
            .put("exposureTime", result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
            .toString()
    }

    private fun freeSpace() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    private fun startRaw() {
        val sensor = rawSensor()
        if (sensor == null || rawReader == null) return say("This lens has no RAW")
        if (freeSpace() < 2_000_000_000L) return say("RAW needs at least 2 GB free")
        try {
            rawSize = rawOutput()
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "IKARIS_${System.currentTimeMillis()}.mcraw")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Ikaris")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })!!
            rawUri = uri
            val stream = BufferedOutputStream(contentResolver.openOutputStream(uri)!!, 1 shl 20)
            val clip = McrawRecorder(stream, cameraJson(), rawSize.first, rawSize.second,
                sensor.width, sensor.height, rawHalf)
            rawRecorder = clip
            if (audioOn && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                val boot = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                    CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                rawAudio = McrawAudio(clip, boot).also { it.start() }
            }
            recording = true
            recordStart = SystemClock.elapsedRealtime()
            panel = null
            message = ""
            updatePreview()
            buildOverlay()
        } catch (e: Throwable) {
            rawUri?.let { if (rawRecorder == null) contentResolver.delete(it, null, null) }
            stopRecording()
            say("RAW failed: ${e.message}")
        }
    }

    private fun stopRaw() {
        val clip = rawRecorder ?: return
        recording = false
        recordStart = 0L
        updatePreview()
        rawRecorder = null
        rawAudio?.stop()
        rawAudio = null
        val ok = clip.stop()
        rawUri?.let {
            if (ok) {
                publish(it)
                lastClip = it
            } else contentResolver.delete(it, null, null)
        }
        rawUri = null
        message = if (ok) "MCRAW saved: ${clip.frames} frames, ${clip.dropped} dropped"
            else "RAW clip failed: ${clip.failed ?: "no frames"}"
        buildOverlay()
    }

    private fun stopRecording() {
        if (rawRecorder != null) return stopRaw()
        recording = false
        recordStart = 0L
        var ok = false
        try {
            session?.stopRepeating()
            cropPipe?.release()
            cropPipe = null
            recorder?.stop()
            ok = true
        } catch (_: Exception) {
        }
        cropPipe?.release()
        cropPipe = null
        recorder?.release()
        recorder = null
        videoFd?.close()
        videoFd = null
        var result = "Record failed: no video saved"
        videoUri?.let {
            if (ok) {
                publish(it)
                result = "Saved: " + measured(it)
                remember(it, "video/mp4")
            } else contentResolver.delete(it, null, null)
        }
        videoUri = null
        message = result
        buildOverlay()
        session?.close()
        session = null
        if (resumed) startPreview()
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
        if (recording || recorder != null) stopRecording()
        session?.close()
        session = null
        device?.close()
        device = null
        closeReaders()
        lastResult = null
        busy = false
        holding = false
        settled = 0
    }

    private fun restart() {
        veil.animate().cancel()
        veil.alpha = 1f
        // Never leave the screen black if the camera fails to start
        veil.postDelayed({ reveal() }, 1500)
        close()
        openCamera()
    }
}
