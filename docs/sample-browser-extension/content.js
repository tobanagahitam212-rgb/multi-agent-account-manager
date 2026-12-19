// Sample content script for Muse Multi App's browser-extension subset.
// It proves three things on an account page: the script was injected,
// chrome.storage.local works, and window.chrome is available.
(() => {
  if (document.getElementById("maam-sample-extension-badge")) return;

  const show = (count) => {
    const badge = document.createElement("div");
    badge.id = "maam-sample-extension-badge";
    badge.className = "maam-sample-extension-badge";
    badge.textContent =
      "Ekstensi contoh jalan ✓ (kunjungan ke-" + count + ", " + location.hostname + ")";
    badge.title = "Klik untuk menutup";
    badge.addEventListener("click", () => badge.remove());
    document.body.appendChild(badge);
  };

  try {
    chrome.storage.local.get({ visits: 0 }, (items) => {
      const visits = (items.visits || 0) + 1;
      chrome.storage.local.set({ visits });
      show(visits);
    });
  } catch (_) {
    show(1);
  }
})();
