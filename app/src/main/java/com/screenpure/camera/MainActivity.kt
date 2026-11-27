package com.screenpure.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.screenpure.camera.databinding.ActivityMainBinding
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraExecutor: ExecutorService

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null

    private var targetLongEdge = 1280
    private var currentStyle = ScreenImageEngine.FilterStyle.PURE_WHITE_ORIGINAL
    private var whiteBoost = 68

    private var rawBitmap: Bitmap? = null
    private var finalBitmap: Bitmap? = null
    private var isReviewMode = false

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                Toast.makeText(this, "未授予相机权限，可使用右上角「相册导入」修图", Toast.LENGTH_LONG).show()
            }
        }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let { loadAndProcessFromUri(it) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()
        setupControls()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        // 像素档位切换：主动降低输出分辨率减少屏幕像素网格
        binding.chipGroupPixel.setOnCheckedStateChangeListener { _, checkedIds ->
            if (checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            targetLongEdge = when (checkedIds[0]) {
                R.id.chipLow -> 960
                R.id.chipMid -> 1280
                else -> 1920
            }
            val label = when (targetLongEdge) {
                960 -> "输出: 960×540 (强抑网格)"
                1280 -> "输出: 1280×720 (推荐)"
                else -> "输出: 1920×1080 (高清)"
            }
            binding.tvResolutionInfo.text = label
            if (!isReviewMode) {
                startCamera()
            } else {
                applyFilterAndDisplay()
            }
        }

        // 滤镜风格切换
        binding.chipGroupStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            if (checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            currentStyle = when (checkedIds[0]) {
                R.id.chipStylePureWhite -> ScreenImageEngine.FilterStyle.PURE_WHITE_ORIGINAL
                R.id.chipStyleCrispDoc -> ScreenImageEngine.FilterStyle.CRISP_DOCUMENT
                else -> ScreenImageEngine.FilterStyle.NATURAL_SOFT
            }
            if (isReviewMode) applyFilterAndDisplay()
        }

        // 白底去灰强度滑杆
        binding.seekWhiteLevel.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                whiteBoost = progress
                binding.tvWhiteLevel.text = "$progress%"
                if (isReviewMode) applyFilterAndDisplay()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 变焦滑杆（建议稍微拿远并用 1.3x~2.0x 变焦拍屏幕，比贴近拍更干净）
        binding.seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ratio = 1.0f + (progress / 100f) * 2.0f // 1.0x ~ 3.0x
                camera?.cameraControl?.setZoomRatio(ratio)
                binding.tvZoomVal.text = String.format("%.1fx", ratio)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // 点击取景器手动对焦
        binding.previewView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val factory = binding.previewView.meteringPointFactory
                val point = factory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(point).build()
                camera?.cameraControl?.startFocusAndMetering(action)
            }
            true
        }

        // 相册导入已有拍屏照片
        binding.btnImport.setOnClickListener {
            pickImageLauncher.launch("image/*")
        }

        // 快门 / 保存按钮
        binding.btnShutter.setOnClickListener {
            if (!isReviewMode) {
                takePhoto()
            } else {
                saveToGallery()
            }
        }

        // 重拍按钮
        binding.btnRetake.setOnClickListener {
            exitReviewMode()
        }

        // 按住对比原图
        binding.btnHoldOriginal.setOnTouchListener { _, event ->
            val raw = rawBitmap ?: return@setOnTouchListener false
            val processed = finalBitmap ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    binding.resultImageView.setImageBitmap(raw)
                    binding.tvBadge.text = "原始拍摄画面"
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    binding.resultImageView.setImageBitmap(processed)
                    binding.tvBadge.text = "已净化 · 白底去灰 + 原色"
                    true
                }
                else -> false
            }
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val targetSize = when (targetLongEdge) {
                960 -> Size(960, 540)
                1280 -> Size(1280, 720)
                else -> Size(1920, 1080)
            }

            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        targetSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()
                .also {
                    it.setSurfaceProvider(binding.previewView.surfaceProvider)
                }

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setResolutionSelector(resolutionSelector)
                .build()

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    cameraSelector,
                    preview,
                    imageCapture
                )
                // 默认设置 1.3x 轻微远距变焦，减少贴近拍屏产生的摩尔纹
                val initZoom = 1.0f + (binding.seekZoom.progress / 100f) * 2.0f
                camera?.cameraControl?.setZoomRatio(initZoom)
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(this, "相机启动失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        binding.btnShutter.isEnabled = false

        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bmp = imageProxyToBitmap(image)
                    image.close()
                    runOnUiThread {
                        binding.btnShutter.isEnabled = true
                        if (bmp != null) {
                            enterReviewMode(bmp)
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    runOnUiThread {
                        binding.btnShutter.isEnabled = true
                        Toast.makeText(this@MainActivity, "拍照失败: ${exception.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val rotation = image.imageInfo.rotationDegrees
        return rotateBitmap(decoded, rotation)
    }

    private fun rotateBitmap(bmp: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bmp
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
    }

    private fun loadAndProcessFromUri(uri: Uri) {
        try {
            val input = contentResolver.openInputStream(uri) ?: return
            val decoded = BitmapFactory.decodeStream(input)
            input.close()

            var angle = 0
            contentResolver.openInputStream(uri)?.use { exifIn ->
                val exif = ExifInterface(exifIn)
                angle = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            }
            val rotated = rotateBitmap(decoded, angle)
            enterReviewMode(rotated)
        } catch (e: Exception) {
            Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show()
        }
    }

    private fun enterReviewMode(source: Bitmap) {
        rawBitmap = source
        isReviewMode = true

        binding.previewView.visibility = View.GONE
        binding.zoomRow.visibility = View.GONE
        binding.resultImageView.visibility = View.VISIBLE
        binding.btnHoldOriginal.visibility = View.VISIBLE
        binding.btnRetake.visibility = View.VISIBLE
        binding.btnShutter.text = "保存到相册"

        applyFilterAndDisplay()
    }

    private fun applyFilterAndDisplay() {
        val raw = rawBitmap ?: return
        finalBitmap = ScreenImageEngine.process(raw, targetLongEdge, currentStyle, whiteBoost)
        binding.resultImageView.setImageBitmap(finalBitmap)
        binding.tvBadge.text = "已净化 · 白底去灰 + 原色"
    }

    private fun exitReviewMode() {
        isReviewMode = false
        binding.resultImageView.visibility = View.GONE
        binding.btnHoldOriginal.visibility = View.GONE
        binding.btnRetake.visibility = View.GONE
        binding.previewView.visibility = View.VISIBLE
        binding.zoomRow.visibility = View.VISIBLE
        binding.btnShutter.text = "拍摄屏幕"
        binding.tvBadge.text = "拍屏专用 · 降像素去网格"
    }

    private fun saveToGallery() {
        val bmp = finalBitmap ?: return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ScreenPure_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ScreenPure")
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                Toast.makeText(this, "已保存至相册 Pictures/ScreenPure", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
