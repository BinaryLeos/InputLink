@file:Suppress("DEPRECATION")

package io.inputlink.app

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Camera
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun scanQr(source: LuminanceSource): String? = try {
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)),
        mapOf(DecodeHintType.TRY_HARDER to true)).text
} catch (_: ReaderException) {
    null
}

/** Camera frames and the user-picked image are decoded in memory on a single worker. */
class ScanActivity : Activity(), TextureView.SurfaceTextureListener {
    private val cameraThread = HandlerThread("InputLink-QR")
    private lateinit var worker: Handler
    private lateinit var preview: TextureView
    private lateinit var hint: TextView
    private lateinit var retry: TextView
    private lateinit var album: TextView
    private var resumed = false
    private var readingImage = false
    private var scanning = false
    @Volatile private var generation = 0
    // Only the camera thread accesses this object, including stop/release.
    private var camera: Camera? = null
    private val blue = 0xff1763d9.toInt()
    private fun px(dp: Int) = (resources.displayMetrics.density * dp).roundToInt()

    private fun label(caption: String, size: Float, color: Int) = TextView(this).apply {
        text = caption
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(color)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyInputOrientation()
        setResult(RESULT_CANCELED)
        cameraThread.start()
        worker = Handler(cameraThread.looper)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            fitsSystemWindows = true
            setBackgroundColor(0xfff5f7fa.toInt())
        }
        val header = FrameLayout(this)
        header.addView(label("扫码配对", 18f, 0xff15283f.toInt()).apply {
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT, Gravity.CENTER))
        header.addView(label("取消", 16f, blue).apply { setOnClickListener { finish() } },
            FrameLayout.LayoutParams(px(76), MATCH_PARENT, Gravity.START))
        body.addView(header, MATCH_PARENT, px(58))
        val viewer = FrameLayout(this).apply { setBackgroundColor(0xff101c2c.toInt()) }
        preview = TextureView(this).apply { surfaceTextureListener = this@ScanActivity }
        viewer.addView(preview, MATCH_PARENT, MATCH_PARENT)
        viewer.addView(object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val half = minOf(width, height) * .39f
                canvas.translate(width / 2f, height / 2f)
                paint.color = 0xff88c3ff.toInt()
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeWidth = px(4).toFloat()
                repeat(4) {
                    canvas.drawLine(-half, -half, -half * .77f, -half, paint)
                    canvas.drawLine(-half, -half, -half, -half * .77f, paint)
                    canvas.rotate(90f)
                }
            }
        }, MATCH_PARENT, MATCH_PARENT)
        retry = label("启用相机", 16f, Color.WHITE).apply {
            background = GradientDrawable().apply {
                setColor(blue)
                cornerRadius = px(14).toFloat()
            }
            visibility = View.GONE
            setOnClickListener {
                when {
                    hasPermission() -> begin()
                    shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) -> askForCamera()
                    else -> try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)))
                    } catch (_: ActivityNotFoundException) {
                        askForCamera()
                    }
                }
            }
        }
        viewer.addView(retry, FrameLayout.LayoutParams(px(132), px(48), Gravity.CENTER))
        body.addView(viewer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        hint = label("将接收端的配对二维码放入框内", 15f, 0xff475e77.toInt())
        hint.setPadding(px(14), px(14), px(14), px(8))
        body.addView(hint, MATCH_PARENT, WRAP_CONTENT)
        album = label("从相册选择二维码", 16f, blue).apply {
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = px(14).toFloat()
                setStroke(px(1), 0xffd6e0ed.toInt())
            }
            setOnClickListener { pick() }
        }
        body.addView(album, LinearLayout.LayoutParams(px(220), px(50)).apply { bottomMargin = px(18) })
        setContentView(body)
        if (savedInstanceState == null && !hasPermission()) askForCamera()
    }

    private fun askForCamera() = requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    private fun hasPermission() = checkSelfPermission(Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1) begin()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        begin()
    }

    override fun onPause() {
        resumed = false
        stop()
        super.onPause()
    }

    override fun onDestroy() {
        cameraThread.quitSafely()
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) = begin()
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
        stop()
        begin()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        stop()
        // The camera must relinquish this surface before the texture gets released.
        return !worker.post { surface.release() }
    }

    private fun stop() {
        generation++
        scanning = false
        worker.post { releaseCamera() }
    }

    private fun releaseCamera() {
        val old = camera ?: return
        camera = null
        runCatching { old.setOneShotPreviewCallback(null) }
        runCatching { old.stopPreview() }
        runCatching { old.release() }
    }

    private fun begin() {
        if (!resumed || scanning || readingImage || isFinishing) return
        if (!hasPermission()) {
            hint.text = "未启用相机，也可以从相册选择配对码"
            retry.text = "启用相机"
            retry.visibility = View.VISIBLE
            return
        }
        val surface = preview.surfaceTexture ?: return
        hint.text = "将接收端的配对二维码放入框内"
        retry.visibility = View.GONE
        scanning = true
        val token = ++generation
        val rotation = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val aspect = preview.width.toFloat() / preview.height.coerceAtLeast(1)
        worker.post {
            if (token != generation) return@post
            try {
                val info = Camera.CameraInfo()
                val id = (0 until Camera.getNumberOfCameras()).firstOrNull {
                    Camera.getCameraInfo(it, info)
                    info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
                } ?: 0
                Camera.getCameraInfo(id, info)
                val cam = Camera.open(id)
                camera = cam
                cam.setErrorCallback { _, _ -> unavailable(token) }
                val degrees = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT)
                    (720 - info.orientation - rotation) % 360 else (info.orientation - rotation + 360) % 360
                cam.setDisplayOrientation(degrees)
                val params = cam.parameters
                val size = params.supportedPreviewSizes.minBy { abs(it.width * it.height - 1280 * 720) }
                params.setPreviewSize(size.width, size.height)
                params.previewFormat = ImageFormat.NV21
                if (Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE in params.supportedFocusModes) {
                    params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                }
                cam.parameters = params
                cam.setPreviewTexture(surface)
                cam.startPreview()
                val ratio = if (degrees % 180 == 0) size.width.toFloat() / size.height
                    else size.height.toFloat() / size.width
                runOnUiThread {
                    if (token == generation) preview.setTransform(Matrix().apply {
                        setScale(maxOf(1f, ratio / aspect), maxOf(1f, aspect / ratio),
                            preview.width / 2f, preview.height / 2f)
                    })
                }
                nextFrame(token, size.width, size.height)
            } catch (_: Exception) {
                unavailable(token)
            }
        }
    }

    private fun unavailable(token: Int) = runOnUiThread {
        if (generation == token) {
            stop()
            hint.text = "相机不可用，请重试或从相册选择配对码"
            retry.text = "重试"
            retry.visibility = View.VISIBLE
        }
    }

    private fun nextFrame(token: Int, width: Int, height: Int) {
        if (token != generation) return
        try {
            camera?.setOneShotPreviewCallback { data, _ ->
                if (token != generation) return@setOneShotPreviewCallback
                val code = if (data != null && data.size >= width * height) {
                    scanQr(PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false))
                } else null
                if (code == null) worker.postDelayed({ nextFrame(token, width, height) }, 105L)
                else runOnUiThread { if (token == generation) complete(code) }
            }
        } catch (_: RuntimeException) {
            unavailable(token)
        }
    }

    private fun pick() {
        stop()
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                startActivityForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), 2)
                return
            } catch (_: ActivityNotFoundException) {
                // Some devices do not ship the optional photo picker module.
            }
        }
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), 2)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没有可用的图片选择器", Toast.LENGTH_SHORT).show()
            begin()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        val uri = data?.data
        if (code != 2 || result != RESULT_OK || uri?.scheme != "content") {
            begin()
            return
        }
        readingImage = true
        album.isEnabled = false
        hint.text = "正在识别二维码…"
        worker.post {
            val value = try {
                val source = ImageDecoder.createSource(contentResolver, uri)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = maxOf(info.size.width, info.size.height)
                    decoder.setTargetSampleSize(maxOf(1, (longest + 1599) / 1600))
                }
                val width = bitmap.width
                val height = bitmap.height
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                bitmap.recycle()
                scanQr(RGBLuminanceSource(width, height, pixels))
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                readingImage = false
                album.isEnabled = true
                if (value != null) complete(value)
                else {
                    Toast.makeText(this, "未识别到二维码，请换一张清晰图片", Toast.LENGTH_SHORT).show()
                    begin()
                }
            }
        }
    }

    private fun complete(value: String) {
        if (isFinishing) return
        stop()
        setResult(RESULT_OK, Intent().putExtra("qr", value))
        finish()
    }
}
