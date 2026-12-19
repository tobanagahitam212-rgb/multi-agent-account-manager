// Sample content script: badge, shared storage, storage.onChanged,
// tabs.sendMessage replies, and runtime messaging to the background.
(() => {
  if (document.getElementById("maam-sample-extension-badge")) return;
  const badge = document.createElement("div");
  badge.id = "maam-sample-extension-badge";
  badge.className = "maam-sample-extension-badge";
  badge.title = "Klik untuk menutup";
  badge.addEventListener("click", () => badge.remove());
  const render = (items) => {
    badge.textContent =
      "Ekstensi contoh jalan ✓ (kunjungan ke-" + (items.visits || 0) +
      ", background " + (items.backgroundReady ? "aktif" : "menunggu") +
      ", " + location.hostname + ")";
    if (!badge.isConnected && document.body) document.body.appendChild(badge);
  };
  chrome.storage.local.get({ visits: 0, backgroundReady: false }).then((items) => {
    const next = { ...items, visits: (items.visits || 0) + 1 };
    render(next);
    return chrome.storage.local.set({ visits: next.visits });
  }).catch(() => render({ visits: 1 }));
  chrome.storage.onChanged.addListener((changes, areaName) => {
    if (areaName !== "local") return;
    chrome.storage.local.get({ visits: 0, backgroundReady: false }).then(render);
  });
  chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
    if (!message || message.type !== "sample:ping-content") return false;
    chrome.storage.local.get({ contentPings: 0 }).then(async (items) => {
      const contentPings = (items.contentPings || 0) + 1;
      await chrome.storage.local.set({ contentPings });
      sendResponse({ ok: true, from: "content", contentPings, url: location.href });
    });
    return true;
  });
  chrome.runtime.sendMessage({ type: "sample:ping-background" }).catch(() => {});
})();
