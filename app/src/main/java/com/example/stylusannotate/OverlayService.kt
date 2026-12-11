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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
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
 * Overlay:
 *  1. lapisan gambar layar penuh (DrawView)
 *  2. toolbar melayang (panel lengkap <-> bulatan kecil)
 *  3. popup pilihan simpan (sementara)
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
    private var dialogView: View? = null
    private lateinit var drawLp: WindowManager.LayoutParams
    private lateinit var tbLp: WindowManager.LayoutParams

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vDisplay: VirtualDisplay? = null

    // frame layar terbaru (dipegang agar selalu ada yang bisa diambil)
    private var heldImage: Image? = null
    private var lastFrameAt = 0L
    private var hideAt = 0L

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
    private var bubbleView: TextView? = null
    private var bubbleBg: GradientDrawable? = null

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

    private fun attachReader(r: ImageReader) {
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (e: Exception) { null }
            if (img != null) {
                heldImage?.close()
                heldImage = img
                lastFrameAt = SystemClock.uptimeMillis()
            }
        }, handler)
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
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = r
        attachReader(r)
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
        heldImage?.close(); heldImage = null
        reader?.close()
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = r
        attachReader(r)
        vd.resize(w, h, dpi)
        vd.surface = r.surface
    }

    private fun teardown() {
        handler.removeCallbacksAndMessages(null)
        dismissDialog()
        toolbar?.let { runCatching { wm.removeView(it) } }
        drawView?.let { runCatching { wm.removeView(it) } }
        toolbar = null
        drawView = null
        panelView = null
        bubbleView = null
        toolButtons.clear()
        colorButtons.clear()
        heldImage?.close(); heldImage = null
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
        // sentuh layar (jari / stylus) -> panel otomatis mengecil
        dv.onTouchDown = { setExpanded(false) }
        wm.addView(dv, drawLp)

        val bar = buildToolbar()
        toolbar = bar
        tbLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(24)
            y = dp(24)
        }
        wm.addView(bar, tbLp)

        dv.baseWidth = sizes[sizeIdx] * density
        applyDrawMode()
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
        refreshUi()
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

        // ketuk di luar toolbar (mis. aplikasi di bawah saat mode tembus) -> mengecil
        root.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) setExpanded(false)
            false
        }

        // ---- bubble (mode kecil): ikon alat + cincin warna terpilih
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xEE37474F.toInt())
            setStroke(dp(3), dv.color)
        }
        bubbleBg = bg
        val bubble = cell("🖊", 17f).apply {
            background = bg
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
        modeBtn = cell("✍") { drawMode = !drawMode; applyDrawMode(); setExpanded(false) }
        grid.addCell(modeBtn!!)
        grid.addCell(cell("–", 22f) { setExpanded(false) })

        // baris 2: alat (setelah memilih -> otomatis mengecil)
        fun toolBtn(t: DrawView.Tool, text: String) {
            val b = cell(text) { dv.tool = t; refreshUi(); setExpanded(false) }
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

        // baris 3-4: 8 warna (setelah memilih -> otomatis mengecil)
        val colors = intArrayOf(
            Color.BLACK, 0xFFE53935.toInt(), 0xFFFB8C00.toInt(), 0xFFFFC107.toInt(),
            0xFF43A047.toInt(), 0xFF1E88E5.toInt(), 0xFF8E24AA.toInt(), Color.WHITE
        )
        for (c in colors) {
            val b = cell("●", 22f) {
                dv.color = c
                if (dv.tool == DrawView.Tool.ERASER) dv.tool = DrawView.Tool.PEN
                refreshUi()
                setExpanded(false)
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
        val saveBtn = cell("💾 Simpan", 12f) { showSaveDialog() }
        saveBtn.background = pill(0xFF2E7D32.toInt())
        grid.addCell(saveBtn, 2)
        val stopBtn = cell("⏹ Stop", 12f) { stopSelf() }
        stopBtn.background = pill(0xFFC62828.toInt())
        grid.addCell(stopBtn, 2)

        panel.addView(grid)
        root.addView(panel)
        root.addView(bubble, FrameLayout.LayoutParams(dp(40), dp(40)))
        return root
    }

    private fun refreshUi() {
        val dv = drawView ?: return
        val sel = 0x55FFFFFF
        toolButtons.forEach { (t, b) -> b.setBackgroundColor(if (t == dv.tool) sel else 0) }
        colorButtons.forEach { (c, b) -> b.setBackgroundColor(if (c == dv.color) sel else 0) }
        sizeBtn?.text = "T${sizeIdx + 1}"
        stylusBtn?.text = if (dv.stylusOnly) "Stylus\nsaja" else "Jari\nboleh"
        // tampilan kecil: ikon alat (atau 👆 di mode tembus) + cincin warna
        bubbleView?.text = if (!drawMode) "👆" else when (dv.tool) {
            DrawView.Tool.PEN -> "🖊"
            DrawView.Tool.HIGHLIGHTER -> "🖍"
            DrawView.Tool.ERASER -> "🧽"
        }
        bubbleBg?.setStroke(dp(3), if (dv.tool == DrawView.Tool.ERASER) Color.LTGRAY else dv.color)
    }

    // ---------------------------------------------------------------- popup simpan

    private fun dialogBtn(text: String, bg: Int, fg: Int = Color.WHITE, onClick: () -> Unit) =
        TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(fg)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

    private fun dismissDialog() {
        dialogView?.let { runCatching { wm.removeView(it) } }
        dialogView = null
    }

    private fun showSaveDialog() {
        if (dialogView != null || drawView == null) return
        val canShot = reader != null

        val scrim = FrameLayout(this).apply {
            setBackgroundColor(0x88000000.toInt())
            setOnClickListener { dismissDialog() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { /* jangan tutup saat kartu diketuk */ }
        }
        card.addView(TextView(this).apply {
            text = "Simpan sebagai"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF202124.toInt())
        })

        if (canShot) {
            card.addView(dialogBtn("🖼  Gambar layar + coretan", 0xFF2E7D32.toInt()) {
                dismissDialog(); saveWithScreen()
            })
        } else {
            card.addView(dialogBtn(
                "🖼  Gambar layar + coretan\n(butuh izin rekam layar: mulai ulang lewat opsi 2)",
                0xFF9E9E9E.toInt()
            ) { toast("Tutup lalu mulai lagi dengan tombol 2 (dengan screenshot)") })
        }
        card.addView(dialogBtn("✏️  Hanya coretan (PNG transparan)", 0xFF1E88E5.toInt()) {
            dismissDialog(); saveStrokesOnly()
        })
        card.addView(dialogBtn("Batal", 0xFFEEEEEE.toInt(), 0xFF202124.toInt()) { dismissDialog() })

        scrim.addView(card, FrameLayout.LayoutParams(dp(300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(scrim, lp)
        dialogView = scrim
    }

    // ---------------------------------------------------------------- save

    private fun saveStrokesOnly() {
        val bmp = drawView?.exportStrokes()
        if (bmp == null) toast("Belum ada coretan") else saveBitmap(bmp, "coretan")
    }

    /**
     * Ambil gambar layar TANPA overlay (toolbar & lapisan coretan disembunyikan),
     * lalu tempelkan coretan sendiri di atasnya. Hasil tidak bergantung pada apakah
     * sistem ikut menangkap overlay atau tidak.
     */
    private fun saveWithScreen() {
        val strokes = drawView?.exportStrokes()
        toolbar?.visibility = View.INVISIBLE
        drawView?.visibility = View.INVISIBLE
        hideAt = SystemClock.uptimeMillis()
        handler.postDelayed({ pollCapture(strokes) }, 150)
    }

    private fun pollCapture(strokes: Bitmap?) {
        if (drawView == null) return
        val now = SystemClock.uptimeMillis()
        val fresh = lastFrameAt >= hideAt + 120   // ada frame baru setelah overlay disembunyikan
        val timeout = now - hideAt > 1500
        val img = heldImage
        when {
            img != null && (fresh || timeout) -> {
                heldImage = null
                val shot = try { imageToBitmap(img) } finally { img.close() }
                restoreAfterCapture()
                val out = if (strokes != null) composite(shot, strokes) else shot
                saveBitmap(out, "layar")
            }
            timeout -> {
                restoreAfterCapture()
                toast("Gagal mengambil gambar layar. Mulai ulang aplikasi dan pilih \"Seluruh layar\" saat izin rekam layar.")
            }
            else -> handler.postDelayed({ pollCapture(strokes) }, 60)
        }
    }

    private fun restoreAfterCapture() {
        toolbar?.visibility = View.VISIBLE
        drawView?.visibility = View.VISIBLE
        applyDrawMode()
    }

    private fun composite(shot: Bitmap, strokes: Bitmap): Bitmap {
        val out = shot.copy(Bitmap.Config.ARGB_8888, true)
        Canvas(out).drawBitmap(strokes, null, Rect(0, 0, out.width, out.height), null)
        return out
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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
