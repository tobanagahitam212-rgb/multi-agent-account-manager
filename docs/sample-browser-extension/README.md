# Contoh Ekstensi Browser / Sample Browser Extension

Ekstensi contoh untuk menguji fitur **Ekstensi Browser** di Muse Multi App.
Content script-nya menampilkan badge kecil di pojok kanan bawah halaman akun
dan menghitung kunjungan dengan `chrome.storage.local`.

## Cara tes di HP (Android)

1. Zip isi folder ini (file `manifest.json`, `content.js`, `content.css`
   harus di root zip, bukan di dalam folder lagi), misalnya jadi
   `contoh-ekstensi.zip`. Salin file itu ke HP (folder Download).
2. Di Muse Multi App: **Saya → Ekstensi Browser → Pasang dari file
   .zip / .crx**, lalu pilih `contoh-ekstensi.zip`.
3. Harus muncul pemberitahuan "Berhasil dipasang: Contoh Ekstensi Muse
   Multi App" dan ekstensinya tampil di daftar dengan keterangan
   "Berjalan di: *://*/*".
4. Buka halaman akun apa pun (mis. Muse). Badge
   "Ekstensi contoh jalan ✓ (kunjungan ke-1, …)" harus muncul di pojok
   kanan bawah. Muat ulang halaman: angka kunjungan naik.
5. Matikan sakelar ekstensi di daftar, muat ulang halaman akun: badge
   tidak muncul lagi. Nyalakan lagi untuk mengaktifkannya kembali.

## Cara tes dari Chrome Web Store

Di kolom URL pada halaman Ekstensi Browser, tempel URL halaman ekstensi
dari Chrome Web Store (mis.
`https://chromewebstore.google.com/detail/<nama>/<id>`) atau ID-nya saja
(32 huruf a–p), lalu ketuk **Pasang dari URL**. App mengunduh paket `.crx`
resmi dari endpoint update Google dan memasangnya. Ingat: hanya content
script yang berjalan di WebView — background service worker dan popup
ekstensi tidak didukung, dan ekstensi hanya berpengaruh di situs yang
cocok dengan pola `matches` di manifest-nya.

---

Sample extension for testing Muse Multi App's **Browser Extensions**
feature. Zip the contents of this folder (manifest at the zip root),
install it from **Me → Browser Extensions → Install from .zip / .crx
file**, then open any account page: a small badge should appear in the
bottom-right corner and its visit counter should increase on reload.
