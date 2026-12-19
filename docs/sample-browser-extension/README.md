# Contoh Ekstensi Browser / Sample Browser Extension

Ekstensi contoh untuk menguji runtime **Ekstensi Browser** Multi Muse:
background service worker tersembunyi, popup, content script, storage
bersama + `storage.onChanged`, messaging, port, alarm, badge, dan fetch
native tanpa CORS.

## Cara tes di HP (Android)

1. Zip isi folder ini (`manifest.json` harus di root zip), salin ke HP.
2. Di Multi Muse: **Saya → Ekstensi Browser → Pasang dari file .zip / .crx**.
3. Buka halaman akun. Badge kanan bawah harus menyebut background aktif.
4. Ketuk ikon puzzle di toolbar atas, buka popup contoh, ketuk
   **Tes background + content**: hasil background, content, dan port
   harus `ok: true`. Ketuk **Tes fetch tanpa CORS**: status harus 200.
5. Matikan ekstensi: background berhenti dan badge tidak muncul setelah
   halaman dimuat ulang. Nyalakan lagi untuk menghidupkan background.

Batas WebView: proxy/VPN sistem, declarativeNetRequest penuh,
webRequest blocking, devtools, dan API Chrome di luar subset runtime
tidak didukung; API yang mustahil gagal dengan `lastError`.

---

Sample extension for Multi Muse's browser-extension runtime: hidden
background service worker, popup, content script, shared storage with
`storage.onChanged`, messaging, ports, alarms, badge, and native
CORS-free fetch. Zip the folder contents (manifest at zip root), install
from **Me → Browser Extensions**, open an account page, then use the
puzzle toolbar popup test buttons.
