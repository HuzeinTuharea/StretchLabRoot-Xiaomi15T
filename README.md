# StretchLab Root (Virtual Display iPad View — Android 16 / KernelSU)

Aplikasi Virtual Display + Stretch Projection + Multi-Touch Injector berbasis **Root (`libsu` RootService)**, dioptimalkan untuk layar **Xiaomi 15T (2772x1280 AMOLED, Android 16 / HyperOS, KernelSU)**.

## Cara Build APK Tanpa Install Software Apapun (GitHub Actions)
1. Ekstrak file ZIP ini.
2. Buat repository baru di GitHub (boleh **Private**).
3. Push/upload seluruh isi folder ini (pastikan folder `.github/workflows/build.yml` ikut masuk!).
4. Buka tab **Actions** di repository GitHub -> klik workflow **Build StretchLabRoot APK** -> tunggu ~2 menit sampai centang hijau.
5. Download artifact **`StretchLabRoot-APK`**, ekstrak `.apk`, lalu install di Xiaomi 15T.

## Cara Pakai di Xiaomi 15T (KernelSU)
1. Buka **KernelSU Manager** -> tab **Superuser** -> aktifkan toggle untuk **StretchLab Root**.
2. Buka **StretchLab Root** -> pastikan status bertuliskan **ROOT AKTIF (UID 0)**.
3. Pilih preset:
   - `4:3 Sharp (1704x1280 @ 400dpi)` -> paling tajam (1:1 tinggi layar Xiaomi 15T).
   - `4:3 Ringan (1440x1080 @ 320dpi)` -> paling enteng untuk 120 FPS stabil.
4. Klik **LAUNCH IPAD VIEW**.
5. Untuk keluar / relaunch game, tap tombol kecil `• MENU •` di bagian atas tengah layar.
