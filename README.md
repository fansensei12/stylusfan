# Stylus Annotate (debug)

Aplikasi Android untuk tablet: menulis / mencoret di atas aplikasi apa pun
(PowerPoint, Word, PDF, browser) dengan stylus / S Pen, lalu menyimpan hasilnya.

## Fitur
- Lapisan coret layar penuh di atas aplikasi lain (overlay)
- Pena sensitif tekanan, stabilo, penghapus coretan
- Ujung eraser stylus / tombol S Pen otomatis menghapus
- Palm rejection (hanya stylus yang menggambar, bisa dimatikan)
- Undo / redo / hapus semua
- Toolbar kompak (panel 4 kolom, ±170dp), bisa digeser; otomatis mengecil jadi bulatan (ikon alat + cincin warna) setelah memilih alat/warna atau saat layar disentuh
- Tombol **💾 Simpan** dan **⏹ Stop** berlabel, selalu terlihat di panel (Stop juga ada di notifikasi)
- Mode tembus: matikan mode tulis untuk ganti slide / scroll, coretan tetap tampil
- Tombol Simpan memunculkan popup dua pilihan, hasil ke Galeri (`Pictures/StylusAnnotate`):
  - **Gambar layar + coretan** (butuh izin rekam layar; pilih "Seluruh layar" di dialognya), atau
  - **Hanya coretan** (PNG transparan)

## Build debug APK lewat GitHub
1. Buat repo baru di GitHub, push seluruh isi folder ini ke branch `main`.
2. Buka tab **Actions** → workflow **Build Debug APK** jalan otomatis
   (atau klik *Run workflow*).
3. Setelah hijau, buka run tersebut → **Artifacts** → unduh `StylusAnnotate-debug-apk`.
4. Ekstrak zip, pindahkan `app-debug.apk` ke tablet, lalu install
   (izinkan "Install dari sumber tidak dikenal").

## Build lokal
Butuh JDK 17 + Android SDK + Gradle 8.9:
```
gradle assembleDebug
```
APK ada di `app/build/outputs/apk/debug/app-debug.apk`.

## Pemakaian
1. Buka aplikasi → langkah 1: izinkan "tampil di atas aplikasi lain".
2. Langkah 2: mulai (setujui dialog rekam layar kalau ingin simpan screenshot).
3. Buka PowerPoint / Word / PDF. Toolbar melayang muncul di atas.
4. ✍ mode tulis, 👆 mode tembus, – kecilkan panel, 🖊 pena, 🖍 stabilo, 🧽 hapus,
   ● 8 warna, T1–T4 ketebalan, ↶ ↷ undo/redo, 🗑 bersihkan, 💾 Simpan, ⏹ Stop.

## Batasan yang perlu diketahui
- Android tidak bisa meneruskan sentuhan jari saja sementara stylus menggambar di
  jendela yang sama. Saat mode tulis aktif, jari tidak menggerakkan aplikasi di
  bawah; ganti ke 👆 untuk itu.
- Aplikasi yang memakai `FLAG_SECURE` (mis. beberapa app bank / DRM) tampil hitam di screenshot.
- Android 14+ meminta persetujuan rekam layar setiap kali layanan dimulai.
- Coretan menempel pada layar, bukan pada halaman dokumen: ganti slide lalu bersihkan (🗑)
  atau simpan dulu.
- Aplikasi ini hanya build debug, belum ditandatangani untuk rilis.
