package com.ikaris.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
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
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), TextureView.SurfaceTextureListener {
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val thread = HandlerThread("camera").apply { start() }
    private val handler by lazy { Handler(thread.looper) }

    private lateinit var texture: TextureView
    private lateinit var previewBox: FrameLayout
    private lateinit var status: TextView
    private lateinit var shutterButton: Button
    private lateinit var modeButton: Button
    private lateinit var controlButton: Button
    private lateinit var lensButton: Button
    private lateinit var rawButton: Button
    private lateinit var sizeButton: Button
    private lateinit var manualPanel: LinearLayout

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

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
    }

    private fun buildUi() {
        texture = TextureView(this).also { it.surfaceTextureListener = this }
        previewBox = FrameLayout(this).apply { addView(texture, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER)) }
        status = TextView(this).apply { setTextColor(Color.WHITE); gravity = Gravity.CENTER; textSize = 12f }
        modeButton = button("Photo") {
            if (!recording && !busy) { videoMode = !videoMode; updateLabels(); restart() }
        }
        controlButton = button("Auto") { toggleManual() }
        lensButton = button("Lens") {
            if (!recording && !busy) { lens = (lens + 1) % lenses.size; manual = false; updateLabels(); restart() }
        }
        rawButton = button("RAW on") { saveRaw = !saveRaw; updateLabels() }
        sizeButton = button("4K") {
            if (!recording) { sizeIndex = (sizeIndex + 1) % videoSizes().size; updateLabels(); restart() }
        }
        shutterButton = button("Capture") {
            if (videoMode) { if (recording) stopRecording() else startRecording() } else takePhoto()
        }
        manualPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(row(modeButton, controlButton, lensButton, rawButton, sizeButton))
            addView(previewBox, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(status)
            addView(manualPanel)
            addView(shutterButton, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(root)
        updateLabels()
    }

    private fun updateLabels() {
        modeButton.text = if (videoMode) "Video" else "Photo"
        controlButton.text = if (manual) "Manual" else "Auto"
        lensButton.text = "Cam ${lenses.getOrNull(lens) ?: "-"}"
        rawButton.text = if (saveRaw) "RAW on" else "RAW off"
        rawButton.isEnabled = !videoMode
        sizeButton.text = videoSize().let { (w, h) ->
            "${w}x$h" + (if (w * 3 == h * 4) " OG" else "") + if (mime(w, h) == "video/avc") " AVC" else ""
        }
        sizeButton.isEnabled = videoMode
        shutterButton.text = if (!videoMode) "Capture" else if (recording) "Stop" else "Record"
        manualPanel.visibility = if (manual) View.VISIBLE else View.GONE
    }

    private val encoders by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.isHardwareAccelerated }
    }

    /** The largest open gate size records in H.264 (AVC), everything else in HEVC. */
    private fun mime(w: Int, h: Int) = if (w == 3264 && h == 2448) "video/avc" else "video/hevc"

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
    private fun videoFps(): Int = videoSize().let { (w, h) -> if (encodes(w, h, 30)) 30 else 24 }

    private fun encodes(w: Int, h: Int, fps: Int) =
        encoders.any { codec ->
            mime(w, h) in codec.supportedTypes && codec.getCapabilitiesForType(mime(w, h))
                .videoCapabilities?.areSizeAndRateSupported(w, h, fps.toDouble()) == true
        }

    private fun videoSize() = videoSizes().let { it[sizeIndex % it.size] }

    private fun message(text: String) = runOnUiThread { status.text = text }

    private fun toggleManual() {
        if (!::chars.isInitialized) return
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        if (!manual && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) {
            message("This camera has no manual controls")
            return
        }
        manual = !manual
        if (manual) {
            lastResult?.let { r ->
                r.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso = it }
                r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exposure = it }
                r.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focus = it }
                r.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { redGain = it.red; blueGain = it.blue }
                transform = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            }
            buildSliders()
        }
        updateLabels()
        updatePreview()
    }

    private fun buildSliders() {
        manualPanel.removeAllViews()
        chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { range ->
            slider(range.lower.toDouble(), range.upper.toDouble(), iso.toDouble(), true,
                { "ISO ${it.roundToInt()}" }) { iso = it.roundToInt() }
        }
        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { range ->
            slider(range.lower.toDouble(), range.upper.toDouble(), exposure.toDouble(), true,
                { if (it < 5e8) "Shutter 1/${(1e9 / it).roundToInt()} s" else "Shutter %.1f s".format(it / 1e9) }) {
                exposure = it.toLong()
            }
        }
        val nearest = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (nearest > 0f) slider(0.0, nearest.toDouble(), focus.toDouble(), false,
            { if (it < 0.05) "Focus: infinity" else "Focus %.2f m".format(1 / it) }) { focus = it.toFloat() }
        slider(1.0, 4.0, redGain.toDouble(), false, { "WB red %.2f".format(it) }) { redGain = it.toFloat() }
        slider(1.0, 4.0, blueGain.toDouble(), false, { "WB blue %.2f".format(it) }) { blueGain = it.toFloat() }
    }

    private fun slider(min: Double, max: Double, start: Double, log: Boolean,
                       label: (Double) -> String, set: (Double) -> Unit) {
        val steps = 1000
        fun value(p: Int) = if (log) min * (max / min).pow(p / steps.toDouble()) else min + (max - min) * p / steps
        val current = start.coerceIn(min, max)
        val position = if (log) ln(current / min) / ln(max / min) else (current - min) / (max - min)
        val text = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; this.text = label(current) }
        val bar = SeekBar(this).apply {
            this.max = steps
            progress = (position * steps).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    set(value(p))
                    text.text = label(value(p))
                    updatePreview()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        manualPanel.addView(LinearLayout(this).apply {
            setPadding(16, 0, 16, 0)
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
    private fun open() {
        if (!resumed || opening || device != null || !texture.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val id = lenses[lens]
            chars = manager.getCameraCharacteristics(id)
            sizePreview()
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
        previewBox.post {
            val (w, h) = previewWidthHeight()
            // Portrait screen, so the camera's long side is vertical
            val scale = minOf(previewBox.width / h.toFloat(), previewBox.height / w.toFloat())
            texture.layoutParams = FrameLayout.LayoutParams((h * scale).toInt(), (w * scale).toInt(), Gravity.CENTER)
        }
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
                    if (!manual) lastResult = result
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
            val audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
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
            r.setVideoEncodingBitRate(if (width * height > 6_000_000) 80_000_000 else if (height >= 1440) 45_000_000 else 30_000_000)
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
            updateLabels()
            createSession(listOf(previewSurface!!, r.surface)) {
                updatePreview()
                try {
                    r.start()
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
        videoUri?.let { if (ok) publish(it) else contentResolver.delete(it, null, null) }
        videoUri = null
        updateLabels()
        if (ok) message("Video saved")
        else if (!status.text.startsWith("Record failed")) message("Record failed: no video saved")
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
        open()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientationListener.enable()
        open()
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

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = open()

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = open()
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
}
