# FaGra Reader — Android APK Builder

Proyek Android WebView ringan untuk **FaGra Reader** lengkap dengan:
- **Izin file permanen (`takePersistableUriPermission`)**: pilih file sekali, lalu klik cover di **Library** langsung terbuka tanpa pop-up izin ulang dan **0% duplikasi file**.
- **Ikon launcher monogram FR** di semua ukuran layar Android.
- **GitHub Actions otomatis** untuk meng-compile file `.apk` di cloud (tanpa perlu instal Android Studio).

## Cara Membuat File `.apk` (Gratis via GitHub)
1. Buat repository baru di GitHub (misal `fagra-reader-apk`, bisa *Private* atau *Public*).
2. Ekstrak file zip ini, lalu **upload seluruh isinya** (pastikan folder `.github/workflows/build-apk.yml` ikut ter-upload!).
3. Buka tab **Actions** di repository GitHub kamu -> tunggu proses **Build FaGra Reader APK** selesai (sekitar 2–4 menit) -> klik **FaGra-Reader-APK** untuk mengunduh file `.apk`.
4. Pindahkan/unduh file `.apk` ke HP Android lalu instal seperti biasa.

> **Catatan:** Pastikan folder tersembunyi `.github` ikut ter-upload. Jika upload lewat browser GitHub tidak menampilkan folder `.github`, buat file `.github/workflows/build-apk.yml` secara manual lalu tempel isinya.
