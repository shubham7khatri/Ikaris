package com.ikaris.cameracheck

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var output: TextView
    private var report = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        output = TextView(this).apply { textSize = 12f; setTextIsSelectable(true) }
        val share = Button(this).apply { text = "Share report"; setOnClickListener { share() } }
        val copy = Button(this).apply { text = "Copy report"; setOnClickListener { copy() } }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setPadding(24, 24, 24, 24)
            addView(share)
            addView(copy)
            addView(ScrollView(this@MainActivity).apply { addView(output) })
        }
        setContentView(root)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) refresh()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        refresh()
    }

    private fun refresh() {
        report = buildReport()
        output.text = report
    }

    private fun share() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
        startActivity(Intent.createChooser(intent, "Share report"))
    }

    private fun copy() {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Ikaris report", report))
    }

    private fun buildReport(): String = buildString {
        appendLine("Ikaris camera check 0.1")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        appendLine("Camera permission: $granted")
        val manager = getSystemService(CameraManager::class.java)
        try {
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                describe(id, c)
                for (physical in c.physicalCameraIds) {
                    try {
                        describe("$physical (inside $id)", manager.getCameraCharacteristics(physical))
                    } catch (e: Exception) {
                        appendLine("Physical camera $physical failed: $e")
                    }
                }
            }
        } catch (e: Exception) {
            appendLine("Camera query failed: $e")
        }
        appendLine("\n=== Video encoders ===")
        for (codec in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!codec.isEncoder) continue
            for (type in codec.supportedTypes.filter { it.startsWith("video/") }) {
                val caps = codec.getCapabilitiesForType(type)
                val video = caps.videoCapabilities ?: continue
                appendLine("${codec.name} $type hardware=${codec.isHardwareAccelerated}")
                appendLine("  profiles=${caps.profileLevels.map { it.profile }.distinct()}")
                appendLine("  maxBitrate=${video.bitrateRange.upper} 4K30=${video.areSizeAndRateSupported(3840, 2160, 30.0)}")
            }
        }
    }

    private fun StringBuilder.describe(id: String, c: C) {
        appendLine("\n=== Camera $id ===")
        appendLine("facing=${c.get(C.LENS_FACING)} (0 front, 1 back)")
        appendLine("hardwareLevel=${c.get(C.INFO_SUPPORTED_HARDWARE_LEVEL)} (2 legacy, 0 limited, 1 full, 3 level3)")
        appendLine("capabilities=${c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.toList()}")
        appendLine("focalLengths=${c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()}")
        appendLine("sensorSize=${c.get(C.SENSOR_INFO_PHYSICAL_SIZE)}")
        appendLine("iso=${c.get(C.SENSOR_INFO_SENSITIVITY_RANGE)}")
        appendLine("exposureNs=${c.get(C.SENSOR_INFO_EXPOSURE_TIME_RANGE)}")
        appendLine("minFocusDiopters=${c.get(C.LENS_INFO_MINIMUM_FOCUS_DISTANCE)}")
        appendLine("whiteBalanceModes=${c.get(C.CONTROL_AWB_AVAILABLE_MODES)?.toList()}")
        appendLine("fpsRanges=${c.get(C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()}")
        appendLine("tonemapModes=${c.get(C.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toList()}")
        appendLine("tonemapCurvePoints=${c.get(C.TONEMAP_MAX_CURVE_POINTS)}")
        appendLine("dynamicRangeProfiles=${c.get(C.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.supportedProfiles}")
        val map = c.get(C.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val formats = listOf("RAW_SENSOR" to ImageFormat.RAW_SENSOR, "RAW10" to ImageFormat.RAW10,
            "RAW12" to ImageFormat.RAW12)
        for ((name, format) in formats) {
            for (size in map.getOutputSizes(format) ?: continue) {
                val ns = map.getOutputMinFrameDuration(format, size)
                val fps = if (ns > 0) "%.1f".format(1e9 / ns) else "unknown"
                appendLine("$name $size maxFps=$fps stallNs=${map.getOutputStallDuration(format, size)}")
            }
        }
        appendLine("videoSizes=${map.getOutputSizes(MediaRecorder::class.java)?.toList()}")
        appendLine("previewSizes=${map.getOutputSizes(SurfaceTexture::class.java)?.toList()}")
    }
}
