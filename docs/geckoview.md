# GeckoView di APK utama (arm64)

GeckoView adalah mesin browser akun di APK utama Multi Muse, bukan
spike terpisah. Semua akun dibuka di `GeckoAccountActivity` dengan
`contextId = account-<uuid>`; bila GeckoView gagal start atau crash,
dialog error jelas menawarkan browser cadangan WebView untuk akun yang
sama, bukan layar kosong.

## Cara build

- GitHub Actions: workflow utama **Build installers**
  (`.github/workflows/release.yml`), job Android memasang
  `MULTI_MUSE_GECKO=1`, target `aarch64`, `abiFilters` arm64-v8a saja.
- Build gagal cepat bila `lib/arm64-v8a/libxul.so` tidak ada di APK
  atau ada native library ABI lain (step "Assert GeckoView engine is
  bundled").
- Sumber Gecko ada di `src/main/java` dan selalu ter-compile;
  dependensi `org.mozilla.geckoview:geckoview-arm64-v8a` selalu masuk.

Versi terverifikasi dari Maven Mozilla
(`https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview-arm64-v8a/maven-metadata.xml`,
dicek 2026-12-19): **162.0.20261214154921** (kanal release, arm64-v8a).

## Yang sudah diimplementasikan

- `GeckoAccountActivity`: browser akun GeckoView, toolbar atas ramping
  sama (panah, puzzle, Refresh), `contextId = account-<uuid>` per akun
  sehingga cookie/storage terisolasi per akun di level engine.
  Membuka akun dari manager otomatis masuk jalur ini pada build spike
  (bisa dimatikan lewat SharedPreferences `gecko_spike/enabled`).
- Panel extension kecil menempel kanan atas di bawah toolbar; daftar
  extension terpasang dari `WebExtensionController.list()`; ketuk
  extension memanggil `action.click()` sehingga popup dibuka lewat
  `WebExtension.ActionDelegate.onTogglePopup/onOpenPopup` dalam panel
  kecil yang sama.
- Install AMO signed XPI dari URL https atau file `.xpi`, dengan prompt
  izin eksplisit (`PromptDelegate`); tanpa UI prompt, install ditolak.
- Konverter Chrome `.zip/.crx` → XPI unsigned
  (`ChromeToXpiConverter`): strip header CRX2/CRX3, tambah
  `browser_specific_settings.gecko.id`, ubah
  `background.service_worker` menjadi `background.scripts`, buang kunci
  Chrome-only. Install hanya setelah dialog persetujuan eksplisit;
  pref `xpinstall.signatures.required` dimatikan sementara lewat
  `GeckoPreferenceController` lalu dipulihkan.
- Popup OAuth/connect: `NavigationDelegate.onNewSession` membuka sesi
  anak dengan contextId akun yang sama dalam panel.
- Download: `ContentDelegate.onExternalResponse` → DownloadManager.
- File upload: `PromptDelegate.onFilePrompt` → pemilih dokumen Android.
- Deep link: `musemultiapp://gecko?url=<https-url>`.
- Cookie persistence mengikuti profil GeckoRuntime; login Gecko
  terpisah dari cookie WebView (tidak dipindah).

## Ukuran APK

Perkiraan dari riset: APK arm64 naik dari ±19 MB menjadi **90–110 MB**.
Angka pastinya diukur workflow spike dari artifact CI (step
"Report spike APK size" menulis byte dan MiB ke log + step summary).
Isi angka terukur di sini setelah run pertama:

- Terukur: _belum ada run CI untuk spike ini._

## Gerbang keputusan

1. **Unsigned XPI hasil konversi bisa dipasang?** Kanal release
   GeckoView dapat mengabaikan `xpinstall.signatures.required`
   (MOZ_REQUIRE_SIGNING). Bila install gagal, kegagalan ditampilkan
   apa adanya di toast, dan GeckoView hanya menyelesaikan extension
   AMO signed — keputusan produk harus dibuat sebelum migrasi penuh.
2. Login akun Muse, persistensi cookie, isolasi dua akun
   (contextId), popup OAuth, download, file upload, deep link lulus
   di perangkat.
3. Kasus wajib: extension AMO signed (mis. uBlock Origin/Dark
   Reader), Geolocation Spoofing, Urban VPN, popup+background+content
   script, perubahan storage langsung berlaku.
4. Ukuran APK, RAM, waktu start, dan baterai diterima.

## Batas API yang tetap ada

- `chrome.proxy.settings` Chrome tidak identik dengan API proxy
  Firefox; Urban VPN tidak otomatis menjadi VPN sungguhan.
- `offscreen`, `sidePanel`, sebagian `declarativeNetRequest`,
  `identity.getAuthToken` tidak tersedia sama persis.
- Extension dan `storage.local` extension global per GeckoRuntime,
  bukan per akun; cookie/storage situs yang terisolasi per contextId.
- Proxy per akun tidak otomatis terisolasi oleh contextId.
- Lisensi GeckoView MPL-2.0 (file-level copyleft); file Gecko yang
  diubah tetap MPL, aplikasi selebihnya dapat tetap Apache-2.0
  dengan notice yang benar. Bukan nasihat hukum.

## Verifikasi lokal

- `npm run build` lolos.
- Kotlin tidak ter-compile di VM ini (tidak ada JDK/Android SDK);
  bukti compile dan ukuran APK berasal dari workflow spike di CI.
