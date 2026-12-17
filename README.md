<div align="center">

# 🖤 Kuro (黒)

### *Pure Sound. Zero Noise.*

Pemutar musik streaming Android yang ringan dan bebas iklan, dibangun dengan
**Jetpack Compose**, **AndroidX Media3**, dan core native **Rust**.
Identitas visualnya monokrom pekat — warna datang dari artwork lagu, bukan dari UI.

<br/>

[![Latest Release](https://img.shields.io/github/v/release/ayashiiiyo/kuro?color=white&label=Version&logo=github&style=for-the-badge)](https://github.com/ayashiiiyo/kuro/releases/latest)
[![Build Status](https://img.shields.io/github/actions/workflow/status/ayashiiiyo/kuro/build-apk.yml?branch=main&label=Build&style=for-the-badge&logo=githubactions)](https://github.com/ayashiiiyo/kuro/actions)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(SDK%2026%2B)-black?style=for-the-badge&logo=android)](https://developer.android.com)
[![License](https://img.shields.io/badge/License-GPL%20v3-black?style=for-the-badge)](LICENSE)

<br/>

[📥 **Download APK Terbaru**](https://github.com/ayashiiiyo/kuro/releases/latest) •
[✨ **Fitur**](#-fitur-utama) •
[🧩 **Widget**](#-widget) •
[🏗️ **Arsitektur**](#-arsitektur) •
[🚀 **Build**](#-build-dari-source)

</div>

---

## 🎯 Mengapa Kuro?

Sebagian besar aplikasi pemutar musik modern dipenuhi iklan, rekomendasi yang
berisik, animasi berat, dan ukuran aplikasi puluhan hingga ratusan megabyte.

Kuro mengambil arah sebaliknya:

- **🪶 Ringan** — APK universal sekitar **4,3 MB** (arm64 sekitar 3,9 MB),
  dipangkas dengan R8 full mode dan ABI split.
- **🚫 Bebas iklan** — tidak ada banner, tidak ada interupsi audio komersial,
  dan tidak ada SDK analitik/pelacak pihak ketiga.
- **🔋 Monokrom OLED** — tema gelap hitam pekat (`#000000`) yang hemat baterai
  di layar AMOLED, plus mode terang dan mengikuti sistem.
- **📱 Ramah HP low-end** — cache gambar kecil, tanpa blur/shadow berat,
  request dan kerja latar belakang dibatasi agar tetap ringan di RAM 2–3 GB.

---

## ✨ Fitur Utama

### 🧭 Navigasi Tiga Tab

- **Home** — filter suasana, rekomendasi lagu dengan sampul piringan hitam,
  serta Akses cepat dan Pilihan Cepat yang bisa digeser per halaman.
  Ketuk ikon hati untuk menyimpan rekomendasi ke favorit.
- **Search** — pencarian lagu, album, artis, dan playlist, dengan saran
  pencarian saat mengetik.
- **Library** — playlist lokal dan tersinkron, lagu yang disukai, unduhan
  offline, dan **Vibe**: layar mood, statistik dengar, dan shuffle personal
  yang dibuka dari Library.

Beranda dan pemutar mini memakai tema monokrom dengan sampul lagu berwarna.
Geser ke kiri untuk lagu berikutnya atau ke kanan untuk lagu sebelumnya.
Pada layar sempit atau ukuran huruf besar, Akses cepat tampil dalam satu
kolom dan tombol lagu berikutnya disembunyikan agar judul mudah dibaca.

### 🎤 Lirik Tersinkron & Terjemahan

- Lirik karaoke yang auto-scroll mengikuti vokal, dengan penanda baris aktif.
- Terjemahan per baris langsung di bawah lirik asli, termasuk **Bahasa
  Indonesia** — menyalakan toggle Translate langsung memicu terjemahan.
- Pengambilan lirik bisa dimatikan (opt-out) dari pengaturan.

### 📁 Playlist & Perpustakaan

- Buat dan kelola playlist lokal tanpa batas, dengan kolase artwork otomatis.
- Playlist akun YouTube Music tersinkron setelah login, dan dibersihkan saat
  logout agar tidak bocor ke akun berikutnya.
- Unduh lagu untuk didengar offline ke folder pilihanmu sendiri.
- Radio/automix mengisi antrean dengan lagu seirama, dan antrean tersimpan
  aman melewati restart.

### 🧠 Rekomendasi Personal On-Device

Selera musikmu dihitung lokal di perangkat — lagu yang diselesaikan, disukai,
diulang, atau di-skip cepat memengaruhi rak personal di Home dan statistik di
Vibe. Datanya tidak dikirim ke server mana pun.

### 🎧 Playback Lengkap

- Media3/ExoPlayer dengan foreground service, MediaSession untuk lockscreen
  dan Bluetooth, serta notifikasi playback dengan artwork bersih.
- Deteksi output audio (kabel, Bluetooth, speaker) langsung dari pemutar.
- Sleep timer, equalizer, repeat, shuffle, dan antrean yang bisa diatur.
- Artwork resolusi tinggi dari YouTube Music, dengan warna dominan artwork
  yang menyatu ke permukaan UI.

---

## 🧩 Widget

Kedua widget menampilkan sampul, judul, artis, waktu berjalan, dan sisa
waktu. Indikator di samping judul muncul ketika musik diputar. Ketuk
sampul atau judul untuk membuka pemutar penuh.

Warna latar, tombol putar, dan bilah progres mengikuti warna dominan sampul.
Sampul monokrom memakai aksen perak. Saat sampul belum tersedia, widget
memakai aksen persik.

- **Compact (4×2)** memuat tombol favorit, lagu sebelumnya, putar atau
  jeda, lagu berikutnya, dan mode ulang dalam satu baris.
- **Large (4×3)** memperbesar sampul dan menambahkan kontrol volume
  di bawah baris pemutaran.

> Widget yang sudah terpasang di ukuran lama mungkin perlu di-resize atau
> dipasang ulang agar proporsinya pas; widget large lama yang masih 2×2
> sementara tampil dalam layout compact sampai di-resize.

---

## 🛡️ Privasi & Keamanan

- **Tanpa server analitik** — Kuro tidak punya backend sendiri dan tidak
  menyematkan tracker pihak ketiga. Riwayat dan selera musik tinggal di
  perangkat.
- **Login Google aman** — sesi diproses lewat WebView lokal di perangkat;
  cookie sesi tersimpan **terenkripsi** (AES-GCM Android Keystore) dan hanya
  dikirim ke host YouTube/Google lewat HTTPS.
- **Logout benar-benar bersih** — playlist tersinkron, antrean, lagu disukai,
  riwayat, cache personal, dan widget dibersihkan saat logout atau ganti
  akun. Playlist lokal dan unduhan offline tetap aman.
- **Update terverifikasi** — APK pembaruan diperiksa package, signer, dan
  versinya sebelum ditawarkan untuk dipasang, dan setiap rilis disertai
  checksum SHA-256.
- **Aplikasi lain tidak bisa mengontrol playback** — controller media pihak
  ketiga yang tidak tepercaya ditolak.
- **Open source** — seluruh kode terbuka untuk diaudit publik.

Catatan jujur: memutar musik tetap menghubungi server YouTube/YouTube Music,
dan lirik/terjemahan diambil dari penyedia lirik pihak ketiga (bisa dimatikan
dari pengaturan).

---

## 📥 Download & Instalasi

Unduh dari halaman [GitHub Releases](https://github.com/ayashiiiyo/kuro/releases/latest):

| Berkas | Ukuran* | Keterangan |
|---|---|---|
| `kuro-vX.Y.Z-release.apk` | ~4,3 MB | Universal, untuk semua perangkat |
| `kuro-vX.Y.Z-arm64-v8a.apk` | ~3,9 MB | Kebanyakan HP modern |
| `kuro-vX.Y.Z-armeabi-v7a.apk` | ~3,7 MB | HP 32-bit / low-end lama |
| `SHA256SUMS.txt` | — | Checksum untuk verifikasi unduhan |

\* Ukuran rilis v4.2.0; rilis berikutnya bisa sedikit berbeda.

Syarat: **Android 8.0 (SDK 26)** atau lebih baru. Saat memasang APK manual
pertama kali, aktifkan izin *"Install from unknown sources"* untuk browser
atau file manager yang kamu pakai.

---

## 🚀 Build dari Source

Build resmi ditangani GitHub Actions: core Rust dibangun dengan `cargo-ndk`,
lalu APK dirakit Gradle dan ditandatangani di job terpisah yang memegang
signing secret.

Untuk build lokal kamu butuh **JDK 17**, **Rust** dengan target
`aarch64-linux-android` dan `armv7-linux-androideabi`, serta **cargo-ndk**:

```bash
# 1. Clone repositori
git clone https://github.com/ayashiiiyo/kuro.git
cd kuro

# 2. Build core native Rust ke jniLibs
cargo install cargo-ndk --version 4.1.2 --locked
cargo ndk -t arm64-v8a -t armeabi-v7a \
  -o app/src/main/jniLibs build --release --locked \
  --manifest-path kuro-core/Cargo.toml

# 3. Build APK debug (tanpa signing key)
./gradlew assembleDebug
```

APK debug tersedia di `app/build/outputs/apk/debug/`.

Untuk `assembleRelease`, signing config membaca keystore dari environment
variable `KURO_KEYSTORE_FILE`, `KURO_STORE_PASSWORD`, `KURO_KEY_ALIAS`, dan
`KURO_KEY_PASSWORD`. Tanpa itu, gunakan build debug atau APK rilis resmi.

---

## 🏗️ Arsitektur

```
┌────────────────────────────────────────────────────────┐
│                   Jetpack Compose UI                   │
│  (Home • Search • Library • Vibe • FullPlayer • Widget)│
└───────────────────────────┬────────────────────────────┘
                            │ StateFlow
┌───────────────────────────▼────────────────────────────┐
│                     MusicViewModel                     │
│              (Playback, Queue & UI State)              │
└──────┬────────────────────┬────────────────────┬───────┘
       │                    │                    │
┌──────▼──────┐      ┌──────▼──────┐      ┌──────▼──────┐
│ Repository  │      │  Playlist & │      │ Media3 /    │
│ & Cache     │      │  Taste Data │      │ ExoPlayer   │
└──────┬──────┘      └─────────────┘      └──────┬──────┘
       │                                         │
┌──────▼─────────────────────────────────────────▼──────┐
│   OkHttp • NewPipeExtractor • InnerTube • LRCLIB       │
│   kuro-core (Rust): parsing lirik, terjemahan, sanitasi│
└───────────────────────────────────────────────────────┘
```

| Komponen | Implementasi |
|---|---|
| UI | Jetpack Compose (Material 3), tema monokrom + warna artwork |
| Media | AndroidX Media3 1.3.1 (ExoPlayer + MediaSession) |
| Ekstraksi stream | NewPipeExtractor v0.26.5 + InnerTube |
| Core native | Rust (`kuro-core`), dibangun dengan cargo-ndk |
| Gambar | Coil, cache kecil ramah low-end |
| Optimasi | R8 full mode, shrink resources, ABI split |

Struktur proyek:

```
app/          Aplikasi Android (Kotlin + Compose)
kuro-core/    Core native Rust
.github/      Workflow CI build & rilis
```

---

## 🙏 Kredit

Kuro berdiri di atas dedikasi dan karya luar biasa dari komunitas open source:

- **[NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor)** oleh
  **Team NewPipe** ([Christian Schabesberger / @theScrabi](https://github.com/theScrabi)
  & tim kontributor) — mesin ekstraksi stream audio dan metadata tanpa API
  resmi.
- **InnerTube** — arsitektur data internal YouTube & YouTube Music yang
  dirintis dan didokumentasikan oleh pengembang ekosistem open-source NewPipe
  dan komunitas sekitarnya.
- **[LRCLIB](https://lrclib.net)** dan penyedia lirik komunitas untuk lirik
  tersinkron.

*Aplikasi ini dibangun dengan rasa hormat setinggi-tingginya kepada para
pengembang yang terus memperjuangkan kebebasan dan privasi media di platform
Android.*

Kuro adalah proyek independen dan tidak berafiliasi dengan YouTube atau Google.

---

## 📄 Lisensi

Proyek ini dilisensikan di bawah **GNU General Public License v3.0
(GPL-3.0)** — lihat file [LICENSE](LICENSE) untuk informasi selengkapnya.

<br/>

<div align="center">

Dibuat dengan rasa cinta terhadap kesederhanaan & musik yang jernih.  
**Kuro (黒) — Made for pure music lovers.**

</div>
