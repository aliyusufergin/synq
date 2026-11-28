package dev.synq.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executor
import kotlin.math.abs

/** Scans the pairing QR code with the back camera. Returns the text as [EXTRA_TEXT]. */
class ScanActivity : Activity() {
    private lateinit var texture: TextureView
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    @Volatile private var done = false
    private val zxing = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        texture = TextureView(this)
        val hint = TextView(this).apply {
            text = "Point the camera at the code in synq's \"Pair a Phone\" window on your Mac"
            setPadding(48, 48, 48, 48)
            setBackgroundColor(0x99000000.toInt())
            setTextColor(0xFFFFFFFF.toInt())
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(texture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        })
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            setResult(RESULT_CANCELED)
            finish()
        }  // on success onResume runs again and starts the camera
    }

    override fun onPause() {
        stop()
        super.onPause()
    }

    private fun start() {
        if (thread != null) return
        thread = HandlerThread("scan").also { it.start() }
        handler = Handler(thread!!.looper)
        if (texture.isAvailable) openCamera()
        else texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = openCamera()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    private fun stop() {
        device?.close(); device = null
        reader?.close(); reader = null
        thread?.quitSafely(); thread = null; handler = null
    }

    @Suppress("MissingPermission")  // checked in onResume
    private fun openCamera() {
        val handler = handler ?: return
        val cm = getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull() ?: return finish()
        val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // About 720p is plenty for a QR code on a laptop screen and cheap to decode.
        val size = map.getOutputSizes(ImageFormat.YUV_420_888).minBy { abs(it.width * it.height - 1280 * 720) }
        fitPreview(size)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { this.reader = it }
        reader.setOnImageAvailableListener({ r -> decode(r) }, handler)

        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (thread == null) return camera.close()  // paused while the camera was opening
                device = camera
                val st = texture.surfaceTexture ?: return
                st.setDefaultBufferSize(size.width, size.height)
                val preview = Surface(st)
                val executor = Executor { handler.post(it) }
                camera.createCaptureSession(SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(preview), OutputConfiguration(reader.surface)),
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(preview)
                                addTarget(reader.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }.build()
                            try { session.setRepeatingRequest(req, null, handler) } catch (_: Exception) {}
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) = finish()
                    },
                ))
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close() }
            override fun onError(camera: CameraDevice, error: Int) { camera.close(); finish() }
        }, handler)
    }

    /** Portrait: the sensor's long side runs vertically. Keep the preview's aspect ratio. */
    private fun fitPreview(size: Size) {
        texture.post {
            val w = (texture.parent as FrameLayout).width
            texture.layoutParams = texture.layoutParams.apply { height = w * size.width / size.height }
        }
    }

    private fun decode(r: ImageReader) {
        val image = r.acquireLatestImage() ?: return
        try {
            if (done) return
            val plane = image.planes[0]
            val w = image.width
            val h = image.height
            val buf = plane.buffer
            val y = ByteArray(w * h)
            if (plane.rowStride == w) buf.get(y, 0, w * h)
            else for (row in 0 until h) { buf.position(row * plane.rowStride); buf.get(y, row * w, w) }
            val bitmap = BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false)))
            val text = try { zxing.decodeWithState(bitmap).text } catch (_: NotFoundException) { null } finally { zxing.reset() }
            if (text != null && text.startsWith("synq://")) {
                done = true
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
                    finish()
                }
            }
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    companion object {
        const val EXTRA_TEXT = "text"
    }
}
