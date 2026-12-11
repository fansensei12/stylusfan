package com.example.stylusannotate

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var status: TextView

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            if (r.resultCode == Activity.RESULT_OK && data != null) {
                startOverlay(r.resultCode, data)
            } else {
                Toast.makeText(this, "Izin rekam layar ditolak. Pakai tombol \"tanpa screenshot\".", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        root.addView(TextView(this).apply {
            text = "Stylus Annotate (debug)"
            textSize = 24f
        })
        status = TextView(this).apply { setPadding(0, pad, 0, pad) }
        root.addView(status)

        fun button(label: String, action: () -> Unit) {
            root.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { action() }
            })
        }

        button("1. Izinkan tampil di atas aplikasi lain") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        button("2. Mulai (simpan sebagai screenshot + coretan)") {
            if (!Settings.canDrawOverlays(this)) {
                toast("Lakukan langkah 1 dulu")
            } else {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }
        button("Mulai tanpa screenshot (simpan PNG transparan)") {
            if (!Settings.canDrawOverlays(this)) toast("Lakukan langkah 1 dulu")
            else startOverlay(Activity.RESULT_CANCELED, null)
        }
        button("Hentikan") { stopService(Intent(this, OverlayService::class.java)) }

        root.addView(TextView(this).apply {
            setPadding(0, pad, 0, 0)
            text = "Cara pakai:\n" +
                "• Saat dialog rekam layar muncul, pilih \"Seluruh layar\" (Entire screen), bukan satu aplikasi.\n" +
                "• Buka PowerPoint / Word / PDF, lalu tulis pakai stylus.\n" +
                "• ✍ = mode tulis. 👆 = mode tembus (jari & stylus kembali mengontrol aplikasi di bawah, coretan tetap tampil).\n" +
                "• Setelah memilih alat / warna / mode, atau saat menyentuh layar, panel otomatis mengecil jadi bulatan (ikon alat + cincin warna). Ketuk bulatan untuk membuka lagi, tarik untuk memindahkan.\n" +
                "• 💾 Simpan memunculkan pilihan: Gambar layar + coretan, atau Hanya coretan (PNG transparan). Hasil di Galeri: Pictures/StylusAnnotate.\n" +
                "• ⏹ Stop = tutup toolbar dan hentikan aplikasi."
        })

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        status.text = if (Settings.canDrawOverlays(this))
            "Izin overlay: SUDAH ✔" else "Izin overlay: BELUM ✖ (lakukan langkah 1)"
    }

    private fun startOverlay(code: Int, data: Intent?) {
        val i = Intent(this, OverlayService::class.java).putExtra(OverlayService.EXTRA_CODE, code)
        if (data != null) i.putExtra(OverlayService.EXTRA_DATA, data)
        ContextCompat.startForegroundService(this, i)
        moveTaskToBack(true)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
