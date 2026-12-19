package cn.liuguang.cinema.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.util.AttributeSet
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.animation.ValueAnimator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import cn.liuguang.cinema.platform.insetDarkControls
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.QrReader
import com.journeyapps.barcodescanner.CaptureActivity
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import kotlin.math.cos

/** Modern dark QR scanner built on ZXing's DecoratedBarcodeView with torch and local gallery decode. */
class QrScannerActivity : CaptureActivity() {
    companion object {
        private const val REQUEST_GALLERY = 4107
        private const val EXTRA_PROMPT = "PROMPT_MESSAGE"
        private const val ACCENT = 0xFF72E4FF.toInt()
    }

    private var scanner: DecoratedBarcodeView? = null
    private var torch: View? = null
    private var torchIcon: ImageView? = null
    private var torchLabel: TextView? = null
    private var promptView: TextView? = null
    private var hintView: TextView? = null
    private var hasTorch = false
    private var torchOn = false
    private var finishedResult = false
    private var defaultPrompt = "将二维码放入取景框内，自动识别"
    private var hintTask: Runnable? = null

    override fun finish() {
        if (!isFinishing) ScannerMotion.returning(this)
        super.finish()
    }

    override fun initializeContent(): DecoratedBarcodeView {
        setContentView(R.layout.activity_qr_scanner)
        return findViewById(R.id.zxing_barcode_scanner)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.insetDarkControls(findViewById(R.id.qrControls))
        val mask = findViewById<QrScannerOverlay>(R.id.qrMask)
        findViewById<View>(R.id.qrSpace).addOnLayoutChangeListener { _,l,t,r,b,_,_,_,_ ->
            mask.fitWithin(l,t,r,b)
        }
        val view = findViewById<DecoratedBarcodeView>(R.id.zxing_barcode_scanner)
        scanner = view
        view.statusView?.visibility = View.GONE
        view.viewFinder?.visibility = View.GONE
        defaultPrompt = intent.getStringExtra(EXTRA_PROMPT)?.trim()?.takeIf { it.isNotEmpty() }
            ?: "将二维码放入取景框内，自动识别"
        promptView = findViewById<TextView>(R.id.qrPrompt).apply { text = defaultPrompt }
        findViewById<TextView>(R.id.qrTitle).text = when {
            defaultPrompt.contains("联动") -> "扫描电脑配对码"
            defaultPrompt.contains("仓库") -> "扫描仓库地址"
            else -> "扫描二维码"
        }
        hintView = findViewById(R.id.qrHint)
        findViewById<View>(R.id.qrBack).setOnClickListener { finish() }
        torch = findViewById(R.id.qrTorch)
        torchIcon = findViewById(R.id.qrTorchIcon)
        torchLabel = findViewById(R.id.qrTorchLabel)
        hasTorch = detectTorch()
        torch?.visibility = if (hasTorch) View.VISIBLE else View.GONE
        if (hasTorch) {
            view.setTorchListener(object : DecoratedBarcodeView.TorchListener {
                override fun onTorchOn() { torchOn = true; updateTorch() }
                override fun onTorchOff() { torchOn = false; updateTorch() }
            })
            torch?.setOnClickListener {
                try {
                    if (torchOn) view.setTorchOff() else view.setTorchOn()
                    torchOn = !torchOn
                    updateTorch()
                } catch (_: Exception) {
                    torchOn = false
                    updateTorch()
                    showHint("此设备暂时无法控制闪光灯")
                }
            }
        }
        updateTorch()
        findViewById<View>(R.id.qrGallery).setOnClickListener { openGallery() }
        findViewById<View>(R.id.qrManual).setOnClickListener { showManualInput() }
    }

    private fun detectTorch(): Boolean {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) return false
        return runCatching {
            val manager = getSystemService(CameraManager::class.java) ?: return@runCatching true
            val ids = manager.cameraIdList
            ids.isEmpty() || ids.any { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrDefault(true)
    }

    private fun updateTorch() {
        if (!hasTorch) return
        torchIcon?.setColorFilter(if (torchOn) ACCENT else Color.WHITE)
        torchLabel?.text = if (torchOn) "关闭手电筒" else "打开手电筒"
        torchLabel?.setTextColor(if (torchOn) ACCENT else Color.WHITE)
        torch?.alpha = if (torchOn) 1f else 0.88f
    }

    private fun showHint(message: String) {
        val hint = hintView ?: return
        hintTask?.let { hint.removeCallbacks(it) }
        hint.text = message
        hint.visibility = View.VISIBLE
        val task = Runnable { if (!isFinishing) hint.visibility = View.GONE }
        hintTask = task
        hint.postDelayed(task, 2800)
    }

    private fun finishWithResult(value: String) {
        val text = value.trim()
        if (text.isEmpty() || finishedResult || isFinishing) return
        finishedResult = true
        val data = Intent().apply {
            putExtra("SCAN_RESULT", text)
            putExtra("SCAN_RESULT_FORMAT", "QR_CODE")
            putExtra("SCAN_RESULT_TYPE", "TEXT")
            putExtra("SCAN_RESULT_BYTES", text.toByteArray(Charsets.UTF_8))
        }
        setResult(RESULT_OK, data)
        finish()
    }

    private fun openGallery() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        runCatching { startActivityForResult(Intent.createChooser(intent, "选择二维码图片"), REQUEST_GALLERY) }
            .onFailure { showHint("无法打开相册，请检查系统文件选择器") }
    }

    private fun decodeGallery(uri: android.net.Uri) {
        showHint("正在识别图片中的二维码…")
        scanner?.pause()
        Thread {
            val text = runCatching { QrReader.readImage(applicationContext, uri) }.getOrNull()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (text.isNullOrBlank()) {
                    scanner?.resume()
                    showHint("未识别到二维码，请换一张清晰图片重试")
                } else finishWithResult(text)
            }
        }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_GALLERY) {
            if (resultCode == RESULT_OK && data?.data != null) decodeGallery(data.data!!)
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun showManualInput() {
        val density = resources.displayMetrics.density
        val input = EditText(this).apply {
            hint = "粘贴仓库地址、配对串或设备码"
            filters = arrayOf(InputFilter.LengthFilter(4096))
            setSingleLine(false)
            maxLines = 3
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8793AA.toInt())
            setBackgroundColor(Color.TRANSPARENT)
        }
        val padding = (20 * density).toInt()
        val container = FrameLayout(this).apply {
            setPadding(padding, (8 * density).toInt(), padding, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("手动输入")
            .setMessage("适用于仓库地址、配对串或设备码，内容只在本机处理")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                val value = input.text?.toString()?.trim().orEmpty()
                if (value.isNotEmpty()) finishWithResult(value)
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    override fun onDestroy() {
        hintTask?.let { hintView?.removeCallbacks(it) }
        hintTask = null
        super.onDestroy()
    }
}

/** Rounded dark viewfinder with soft animated scan line, drawn over the camera preview. */
class QrScannerOverlay @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {
    private val density = resources.displayMetrics.density
    private var phase = 0f
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2400
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xC405070D.toInt()
        style = Paint.Style.FILL
    }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF72E4FF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val hole = RectF()
    private val mask = Path()
    private val clip = Path()
    private var radius = 0f
    private val glow = 56f * density
    private val softLine = Paint().apply {
        shader = LinearGradient(0f,-glow/2,0f,glow/2,
            intArrayOf(0x0072E4FF,0x5572E4FF,0x0072E4FF),floatArrayOf(0f,.5f,1f),Shader.TileMode.CLAMP)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible || !ValueAnimator.areAnimatorsEnabled()) animator.cancel()
        else if (!animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun fitWithin(l: Int,t: Int,r: Int,b: Int) {
        val inset = 6f*density
        val available = minOf(r-l,b-t)-2*inset
        if (available <= 0) {
            hole.setEmpty()
        } else {
            val side = minOf(available,width*.74f,height*.52f)
            val left = (l+r-side)/2
            val top = ((height-side)/2f-16f*density).coerceIn(t+inset,maxOf(t+inset,b-inset-side))
            hole.set(left,top,left+side,top+side)
            radius = minOf(24f*density,side*.14f)
        }
        buildPaths()
    }

    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        buildPaths()
    }

    private fun buildPaths() {
        mask.rewind()
        mask.fillType = Path.FillType.EVEN_ODD
        mask.addRect(0f,0f,width.toFloat(),height.toFloat(),Path.Direction.CW)
        clip.rewind()
        if (!hole.isEmpty) {
            clip.addRoundRect(hole,radius,radius,Path.Direction.CW)
            mask.addPath(clip)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(mask, scrim)
        if (hole.isEmpty || hole.width() < 44f*density) return
        canvas.drawRoundRect(hole, radius, radius, border)
        val inset = 7f * density
        val arm = minOf(28f*density,hole.width()*.22f)
        fun bracket(x: Float, y: Float, dx: Float, dy: Float) {
            canvas.drawLine(x, y, x + arm * dx, y, corner)
            canvas.drawLine(x, y, x, y + arm * dy, corner)
        }
        bracket(hole.left + inset, hole.top + inset, 1f, 1f)
        bracket(hole.right - inset, hole.top + inset, -1f, 1f)
        bracket(hole.left + inset, hole.bottom - inset, 1f, -1f)
        bracket(hole.right - inset, hole.bottom - inset, -1f, -1f)
        canvas.save()
        canvas.clipPath(clip)
        val start = hole.top + 18f * density
        val end = hole.bottom - 18f * density
        val span = (end - start).coerceAtLeast(1f)
        val y = start + span * (0.5f - 0.5f * cos((phase * 2f * Math.PI).toFloat()))
        canvas.translate(0f,y)
        canvas.drawRect(hole.left,-glow/2,hole.right,glow/2,softLine)
        line.color = 0xCCB9F4FF.toInt()
        val half = 1.1f * density
        canvas.drawRoundRect(hole.left+16f*density,-half,hole.right-16f*density,half,half,half,line)
        canvas.restore()
    }
}
