package com.teama.laserguide

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.UVCCamera
import com.teama.laserguide.databinding.ActivityMainBinding
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsManager: SettingsManager
    private lateinit var currentSettings: LaserSettings

    private var cameraHelper: ICameraHelper? = null
    private var settingsVisible = false
    private val processingExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var isProcessing = false

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            initUsbCamera()
        } else {
            updateStatus(
                if (currentSettings.lang == "ar")
                    "مطلوب إذن الكاميرا لتشغيل كاميرا OTG"
                else
                    "Camera permission is required for USB OTG"
            )
        }
    }

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            runOnUiThread {
                updateStatus(
                    if (currentSettings.lang == "ar")
                        "تم توصيل USB: ${device.productName ?: device.deviceName}"
                    else
                        "USB Attached: ${device.productName ?: device.deviceName}"
                )
            }
            cameraHelper?.selectDevice(device)
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            runOnUiThread {
                updateStatus(
                    if (currentSettings.lang == "ar")
                        "جاري فتح الكاميرا..."
                    else
                        "Opening USB OTG Camera..."
                )
            }
            cameraHelper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            val helper = cameraHelper ?: return
            val previewSize = helper.previewSize
            val w = previewSize?.width ?: 640
            val h = previewSize?.height ?: 480

            runOnUiThread {
                binding.tvCameraStatus.visibility = View.GONE
            }

            if (binding.cameraSurfaceView.holder.surface.isValid) {
                helper.addSurface(binding.cameraSurfaceView.holder.surface, false)
            }
            helper.startPreview()

            helper.setFrameCallback(IFrameCallback { frame ->
                if (isProcessing) return@IFrameCallback
                isProcessing = true
                val copyBuf = ByteArray(frame.remaining())
                frame.get(copyBuf)

                processingExecutor.execute {
                    try {
                        val bmp = nv21ToBitmap(copyBuf, w, h)
                        if (bmp != null) {
                            val result = LaserProcessor.process(bmp, currentSettings)
                            runOnUiThread {
                                binding.ivProcessed.setImageBitmap(result.overlayBitmap)
                                binding.ivMaskPreview.setImageBitmap(result.maskBitmap)
                                binding.tvLiveInfo.text = result.liveText
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        isProcessing = false
                    }
                }
            }, UVCCamera.PIXEL_FORMAT_NV21)
        }

        override fun onCameraClose(device: UsbDevice) {
            runOnUiThread {
                binding.tvCameraStatus.visibility = View.VISIBLE
                updateStatus(
                    if (currentSettings.lang == "ar")
                        "تم فصل الكاميرا (OTG)"
                    else
                        "USB OTG Camera Disconnected"
                )
            }
        }

        override fun onDeviceClose(device: UsbDevice) {}

        override fun onDetach(device: UsbDevice) {
            runOnUiThread {
                binding.tvCameraStatus.visibility = View.VISIBLE
                updateStatus(
                    if (currentSettings.lang == "ar")
                        "في انتظار كاميرا USB OTG..."
                    else
                        "Waiting for USB OTG Camera..."
                )
            }
        }

        override fun onCancel(device: UsbDevice) {
            runOnUiThread {
                updateStatus(
                    if (currentSettings.lang == "ar")
                        "تم رفض إذن USB"
                    else
                        "USB Permission Denied"
                )
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep screen on & prevent phone lock while app is running
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsManager = SettingsManager(this)
        currentSettings = settingsManager.load()

        setupUiListeners()
        applySettingsToUi()
        retranslate()

        binding.cameraSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                cameraHelper?.addSurface(holder.surface, false)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                cameraHelper?.removeSurface(holder.surface)
            }
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            initUsbCamera()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun initUsbCamera() {
        if (cameraHelper == null) {
            cameraHelper = CameraHelper().apply {
                setStateCallback(stateCallback)
            }
        }
        connectFirstAvailableUsbDevice()
    }

    private fun connectFirstAvailableUsbDevice() {
        val helper = cameraHelper ?: return
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val devices = usbManager.deviceList.values.toList()
        if (devices.isNotEmpty()) {
            // Prefer UVC video class devices (class 239 or 14)
            val uvc = devices.firstOrNull {
                it.deviceClass == 239 || it.deviceClass == 14 ||
                    (0 until it.interfaceCount).any { idx -> it.getInterface(idx).interfaceClass == 14 }
            } ?: devices.first()
            helper.selectDevice(uvc)
        } else {
            updateStatus(
                if (currentSettings.lang == "ar")
                    "في انتظار كاميرا USB OTG..."
                else
                    "Waiting for USB OTG Camera..."
            )
        }
    }

    private fun updateStatus(msg: String) {
        binding.tvCameraStatus.text = msg
    }

    private fun nv21ToBitmap(nv21: ByteArray, width: Int, height: Int): Bitmap? {
        val frameSize = width * height
        if (nv21.size < frameSize + frameSize / 2) return null
        val argb = IntArray(frameSize)
        var yp = 0
        for (j in 0 until height) {
            var uvp = frameSize + (j shr 1) * width
            var u = 0
            var v = 0
            for (i in 0 until width) {
                val y = (0xff and nv21[yp].toInt()) - 16
                val yVal = if (y < 0) 0 else y
                if ((i and 1) == 0) {
                    v = (0xff and nv21[uvp++].toInt()) - 128
                    u = (0xff and nv21[uvp++].toInt()) - 128
                }
                val y1192 = 1192 * yVal
                var r = y1192 + 1634 * v
                var g = y1192 - 833 * v - 400 * u
                var b = y1192 + 2066 * u
                r = if (r < 0) 0 else if (r > 262143) 262143 else r
                g = if (g < 0) 0 else if (g > 262143) 262143 else g
                b = if (b < 0) 0 else if (b > 262143) 262143 else b
                argb[yp++] = -0x1000000 or ((r shl 6) and 0xff0000) or ((g shr 2) and 0xff00) or ((b shr 10) and 0xff)
            }
        }
        return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun setupUiListeners() {
        binding.btnReconnectOtg.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                connectFirstAvailableUsbDevice()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        binding.btnToggleSettings.setOnClickListener {
            settingsVisible = !settingsVisible
            binding.settingsScroll.visibility = if (settingsVisible) View.VISIBLE else View.GONE
            binding.liveDataPanel.visibility = if (settingsVisible) View.GONE else View.VISIBLE
            retranslate()
        }

        binding.rgLang.setOnCheckedChangeListener { _, checkedId ->
            val newLang = if (checkedId == R.id.rbAr) "ar" else "en"
            if (currentSettings.lang != newLang) {
                currentSettings = currentSettings.copy(lang = newLang)
                retranslate()
            }
        }

        fun bindSeek(sb: SeekBar, onUpdate: (Int) -> Unit) {
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        onUpdate(progress)
                        updateSliderLabels()
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        bindSeek(binding.sbSaturation) { currentSettings = currentSettings.copy(sMin = it) }
        bindSeek(binding.sbMinArea) { currentSettings = currentSettings.copy(minArea = maxOf(1, it)) }
        bindSeek(binding.sbRoundness) { currentSettings = currentSettings.copy(aspectMin = it / 100f) }
        bindSeek(binding.sbCenterX) { currentSettings = currentSettings.copy(centerX = it) }
        bindSeek(binding.sbCenterY) { currentSettings = currentSettings.copy(centerY = it) }
        bindSeek(binding.sbRoiRadius) { currentSettings = currentSettings.copy(roiRadius = maxOf(30, it)) }
        bindSeek(binding.sbDeadband) { currentSettings = currentSettings.copy(centerTol = it) }

        binding.cbFilterShape.setOnCheckedChangeListener { _, isChecked ->
            currentSettings = currentSettings.copy(filterShape = isChecked)
        }

        binding.btnResetCenter.setOnClickListener {
            currentSettings = currentSettings.copy(centerX = 480, centerY = 360)
            binding.sbCenterX.progress = 480
            binding.sbCenterY.progress = 360
            updateSliderLabels()
        }

        binding.btnSaveSettings.setOnClickListener {
            settingsManager.save(currentSettings)
            val msg = if (currentSettings.lang == "ar")
                "✓ تم حفظ الإعدادات بنجاح" else "✓ Settings saved"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applySettingsToUi() {
        if (currentSettings.lang == "ar") binding.rbAr.isChecked = true else binding.rbEn.isChecked = true
        binding.sbSaturation.progress = currentSettings.sMin
        binding.sbMinArea.progress = currentSettings.minArea
        binding.sbRoundness.progress = (currentSettings.aspectMin * 100).toInt()
        binding.cbFilterShape.isChecked = currentSettings.filterShape
        binding.sbCenterX.progress = currentSettings.centerX
        binding.sbCenterY.progress = currentSettings.centerY
        binding.sbRoiRadius.progress = currentSettings.roiRadius
        binding.sbDeadband.progress = currentSettings.centerTol
        updateSliderLabels()
    }

    private fun updateSliderLabels() {
        val ar = currentSettings.lang == "ar"
        binding.lblSaturation.text = (if (ar) "⚡  التشبع: " else "⚡  Saturation: ") + currentSettings.sMin
        binding.lblMinArea.text = (if (ar) "🧹  أقل مساحة: " else "🧹  Min Area: ") + currentSettings.minArea
        binding.lblRoundness.text = (if (ar) "الاستدارة: " else "Roundness: ") + "%.2f".format(currentSettings.aspectMin)
        binding.lblCenterX.text = (if (ar) "🎯  المركز X: " else "🎯  Center X: ") + currentSettings.centerX
        binding.lblCenterY.text = (if (ar) "🎯  المركز Y: " else "🎯  Center Y: ") + currentSettings.centerY
        binding.lblRoiRadius.text = (if (ar) "نصف قطر ROI: " else "ROI Radius: ") + currentSettings.roiRadius
        binding.lblDeadband.text = (if (ar) "التسامح: " else "Deadband: ") + currentSettings.centerTol
    }

    private fun retranslate() {
        val ar = currentSettings.lang == "ar"
        binding.lblHeader.text = if (ar) "🎯  دليل الليزر" else "🎯  LASER GUIDE"
        binding.btnToggleSettings.text = if (settingsVisible) {
            if (ar) "✕  إغلاق" else "✕  Close"
        } else {
            if (ar) "⚙  الإعدادات" else "⚙  Settings"
        }
        binding.btnReconnectOtg.text = if (ar) "🔄  توصيل OTG" else "🔄  Connect OTG"
        binding.lblLang.text = if (ar) "🌐  اللغة" else "🌐  Language"
        binding.lblMaskPreview.text = if (ar) "🔍  معاينة الليزر" else "🔍  Laser Preview"
        binding.cbFilterShape.text = if (ar) "تفعيل فلتر الاستدارة" else "Enable roundness filter"
        binding.btnResetCenter.text = if (ar) "⟲  إعادة ضبط المركز" else "⟲  Reset Center"
        binding.btnSaveSettings.text = if (ar) "💾  حفظ الإعدادات" else "💾  Save Settings"
        binding.lblLive.text = if (ar) "📊  البيانات المباشرة" else "📊  LIVE DATA"
        binding.lblCredit.text = if (ar) "تصميم المهندس محمد طعيمه" else "Designed by Eng. Mohamed Teama"
        updateSliderLabels()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraHelper?.release()
        cameraHelper = null
        processingExecutor.shutdown()
    }
}
