package com.example.stylusannotate

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.Image
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Menampilkan 2 jendela overlay:
 *  1. lapisan gambar layar penuh (DrawView)
 *  2. toolbar melayang yang bisa digeser
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.example.stylusannotate.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "annotate"
        private const val NOTIF_ID = 1
    }

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var drawView: DrawView? = null
    private var toolbar: View? = null
    private lateinit var drawLp: WindowManager.LayoutParams
    private lateinit var tbLp: WindowManager.LayoutParams

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vDisplay: VirtualDisplay? = null

    private var drawMode = true
    private val sizes = floatArrayOf(3f, 6f, 10f, 16f)
    private var sizeIdx = 1
    private val density get() = resources.displayMetrics.density

    private val toolButtons = HashMap<DrawView.Tool, TextView>()
    private val colorButtons = ArrayList<Pair<Int, TextView>>()
    private var modeBtn: TextView? = null
    private var sizeBtn: TextView? = null
    private var stylusBtn: TextView? = null
    private var panelView: View? = null
    private var bubbleView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_DATA, Intent::class.java) }
        val hasProjection = code == Activity.RESULT_OK && data != null

        val type = when {
            hasProjection -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else -> 0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)

        teardown()
        if (hasProjection) setupProjection(code, data!!)
        createOverlay()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notification

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Stylus Annotate", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("Stylus Annotate aktif")
            .setContentText("Ketuk Hentikan untuk menutup toolbar")
            .addAction(0, "Hentikan", stop)
            .setOngoing(true)
            .build()
    }

    // ---------------------------------------------------------------- screen capture

    private fun screenSize(): IntArray {
        val dm = DisplayMetrics()
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        return intArrayOf(dm.widthPixels, dm.heightPixels, dm.densityDpi)
    }

    private fun setupProjection(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        projection = p
        // Wajib didaftarkan sebelum createVirtualDisplay (Android 14+)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { stopSelf() }
            }
        }, handler)
        val (w, h, dpi) = screenSize().let { Triple(it[0], it[1], it[2]) }
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        vDisplay = p.createVirtualDisplay(
            "annotate", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, null
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // layar berputar -> sesuaikan ukuran virtual display
        val vd = vDisplay ?: return
        val (w, h, dpi) = screenSize().let { Triple(it[0], it[1], it[2]) }
        reader?.close()
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        vd.resize(w, h, dpi)
        vd.surface = r.surface
    }

    private fun teardown() {
        toolbar?.let { runCatching { wm.removeView(it) } }
        drawView?.let { runCatching { wm.removeView(it) } }
        toolbar = null
        drawView = null
        toolButtons.clear()
        colorButtons.clear()
        vDisplay?.release(); vDisplay = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
    }

    // ---------------------------------------------------------------- overlay windows

    private fun createOverlay() {
        val dv = DrawView(this)
        drawView = dv
        drawLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        wm.addView(dv, drawLp)

        val bar = buildToolbar()
        toolbar = bar
        tbLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(24)
            y = dp(24)
        }
        wm.addView(bar, tbLp)

        dv.baseWidth = sizes[sizeIdx] * density
        applyDrawMode()
        refreshUi()
    }

    /**
     * Mode tulis: jendela gambar menangkap sentuhan.
     * Mode tembus: jendela gambar NOT_TOUCHABLE, sentuhan lanjut ke aplikasi di bawah.
     * (alpha 0.8 agar lolos aturan "untrusted touch" Android 12+)
     */
    private fun applyDrawMode() {
        val dv = drawView ?: return
        if (drawMode) {
            drawLp.flags = drawLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            drawLp.alpha = 1f
        } else {
            drawLp.flags = drawLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            drawLp.alpha = 0.8f
        }
        wm.updateViewLayout(dv, drawLp)
        modeBtn?.text = if (drawMode) "✍" else "👆"
    }

    // ---------------------------------------------------------------- toolbar

    private fun dp(v: Int) = (v * density).toInt()

    private val cellSize get() = dp(38)

    private fun cell(text: String, size: Float = 17f, onClick: (() -> Unit)? = null) =
        TextView(this).apply {
            this.text = text
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            includeFontPadding = false
            if (onClick != null) setOnClickListener { onClick() }
        }

    private fun GridLayout.addCell(v: View, span: Int = 1) {
        val lp = GridLayout.LayoutParams(
            GridLayout.spec(GridLayout.UNDEFINED),
            GridLayout.spec(GridLayout.UNDEFINED, span)
        )
        lp.width = cellSize * span
        lp.height = cellSize
        addView(v, lp)
    }

    private fun pill(color: Int) =
        InsetDrawable(GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(8).toFloat()
        }, dp(2))

    /** Geser jendela toolbar; jika hanya diketuk (tanpa geser) panggil onTap. */
    private fun makeDraggable(v: View, onTap: (() -> Unit)? = null) {
        v.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
            override fun onTouch(view: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = tbLp.x; oy = tbLp.y; moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - sx
                        val dy = e.rawY - sy
                        if (!moved && (abs(dx) > dp(6) || abs(dy) > dp(6))) moved = true
                        if (moved) {
                            tbLp.x = ox + dx.toInt()
                            tbLp.y = oy + dy.toInt()
                            toolbar?.let { wm.updateViewLayout(it, tbLp) }
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!moved) onTap?.invoke()
                }
                return true
            }
        })
    }

    private fun setExpanded(expanded: Boolean) {
        panelView?.visibility = if (expanded) View.VISIBLE else View.GONE
        bubbleView?.visibility = if (expanded) View.GONE else View.VISIBLE
    }

    private fun buildToolbar(): View {
        val dv = drawView!!
        val root = FrameLayout(this)

        // ---- bubble (mode kecil)
        val bubble = cell("✏️", 20f).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEE202124.toInt())
            }
            visibility = View.GONE
        }
        makeDraggable(bubble) { setExpanded(true) }
        bubbleView = bubble

        // ---- panel (mode lengkap)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply {
                setColor(0xEE202124.toInt())
                cornerRadius = dp(14).toFloat()
            }
        }
        panelView = panel
        val grid = GridLayout(this).apply { columnCount = 4 }

        // baris 1: geser | mode | kecilkan
        val handle = cell("⠿⠿⠿", 14f)
        makeDraggable(handle)
        grid.addCell(handle, 2)
        modeBtn = cell("✍") { drawMode = !drawMode; applyDrawMode() }
        grid.addCell(modeBtn!!)
        grid.addCell(cell("–", 22f) { setExpanded(false) })

        // baris 2: alat
        fun toolBtn(t: DrawView.Tool, text: String) {
            val b = cell(text) { dv.tool = t; refreshUi() }
            toolButtons[t] = b
            grid.addCell(b)
        }
        toolBtn(DrawView.Tool.PEN, "🖊")
        toolBtn(DrawView.Tool.HIGHLIGHTER, "🖍")
        toolBtn(DrawView.Tool.ERASER, "🧽")
        sizeBtn = cell("T2", 13f) {
            sizeIdx = (sizeIdx + 1) % sizes.size
            dv.baseWidth = sizes[sizeIdx] * density
            refreshUi()
        }
        grid.addCell(sizeBtn!!)

        // baris 3-4: 8 warna
        val colors = intArrayOf(
            Color.BLACK, 0xFFE53935.toInt(), 0xFFFB8C00.toInt(), 0xFFFFC107.toInt(),
            0xFF43A047.toInt(), 0xFF1E88E5.toInt(), 0xFF8E24AA.toInt(), Color.WHITE
        )
        for (c in colors) {
            val b = cell("●", 22f) {
                dv.color = c
                if (dv.tool == DrawView.Tool.ERASER) dv.tool = DrawView.Tool.PEN
                refreshUi()
            }
            b.setTextColor(c)
            b.setShadowLayer(3f, 0f, 0f, Color.GRAY)
            colorButtons.add(c to b)
            grid.addCell(b)
        }

        // baris 5: undo | redo | hapus semua | stylus saja
        grid.addCell(cell("↶") { dv.undo() })
        grid.addCell(cell("↷") { dv.redo() })
        grid.addCell(cell("🗑") { dv.clearAll() })
        stylusBtn = cell("", 10f) {
            dv.stylusOnly = !dv.stylusOnly
            refreshUi()
        }
        grid.addCell(stylusBtn!!)

        // baris 6: SIMPAN | STOP (berlabel)
        val saveBtn = cell("💾 Simpan", 12f) { save() }
        saveBtn.background = pill(0xFF2E7D32.toInt())
        grid.addCell(saveBtn, 2)
        val stopBtn = cell("⏹ Stop", 12f) { stopSelf() }
        stopBtn.background = pill(0xFFC62828.toInt())
        grid.addCell(stopBtn, 2)

        panel.addView(grid)
        root.addView(panel)
        root.addView(bubble, FrameLayout.LayoutParams(dp(44), dp(44)))
        return root
    }

    private fun refreshUi() {
        val dv = drawView ?: return
        val sel = 0x55FFFFFF
        toolButtons.forEach { (t, b) -> b.setBackgroundColor(if (t == dv.tool) sel else 0) }
        colorButtons.forEach { (c, b) -> b.setBackgroundColor(if (c == dv.color) sel else 0) }
        sizeBtn?.text = "T${sizeIdx + 1}"
        stylusBtn?.text = if (dv.stylusOnly) "Stylus\nsaja" else "Jari\nboleh"
    }

    // ---------------------------------------------------------------- save

    private fun save() {
        val dv = drawView ?: return
        val r = reader
        if (r == null) {
            // tanpa izin rekam layar: simpan coretan saja (PNG transparan)
            val bmp = dv.exportStrokes()
            if (bmp == null) toast("Belum ada coretan") else saveBitmap(bmp, "coretan")
            return
        }
        // buang frame lama, sembunyikan toolbar, lalu ambil frame baru
        r.acquireLatestImage()?.close()
        toolbar?.visibility = View.INVISIBLE
        drawLp.alpha = 1f
        drawView?.let { wm.updateViewLayout(it, drawLp) }
        handler.postDelayed({ pollImage(r, 0) }, 200)
    }

    private fun pollImage(r: ImageReader, attempt: Int) {
        if (reader !== r) { restoreAfterCapture(); return }
        val img = runCatching { r.acquireLatestImage() }.getOrNull()
        if (img == null) {
            if (attempt < 15) {
                handler.postDelayed({ pollImage(r, attempt + 1) }, 100)
            } else {
                restoreAfterCapture()
                val bmp = drawView?.exportStrokes()
                if (bmp != null) {
                    toast("Screenshot gagal, menyimpan coretan saja")
                    saveBitmap(bmp, "coretan")
                } else toast("Screenshot gagal")
            }
            return
        }
        val bmp = imageToBitmap(img)
        img.close()
        restoreAfterCapture()
        saveBitmap(bmp, "layar")
    }

    private fun restoreAfterCapture() {
        toolbar?.visibility = View.VISIBLE
        applyDrawMode()
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val p = img.planes[0]
        val rowPad = p.rowStride - p.pixelStride * img.width
        val wide = Bitmap.createBitmap(
            img.width + rowPad / p.pixelStride, img.height, Bitmap.Config.ARGB_8888
        )
        wide.copyPixelsFromBuffer(p.buffer)
        return if (rowPad == 0) wide else Bitmap.createBitmap(wide, 0, 0, img.width, img.height)
    }

    private fun saveBitmap(bmp: Bitmap, prefix: String) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${prefix}_$stamp.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/StylusAnnotate")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) { toast("Gagal membuat file"); return }
        contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        toast("Tersimpan: Pictures/StylusAnnotate/${prefix}_$stamp.png")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
