// Relay between content scripts (Meta pages) and the native app.
// Native side registers a MessageDelegate under the name "browser".
let port = null;
function ensurePort() {
  if (port) return port;
  try {
    port = browser.runtime.connectNative("browser");
    port.onMessage.addListener(async (msg) => {
      try {
        const req = typeof msg === "string" ? JSON.parse(msg) : msg;
        if (!req || req.type !== "probe") return;
        const tabs = await browser.tabs.query({});
        let answered = false;
        for (const tab of tabs) {
          if (answered || tab.id == null) continue;
          try {
            const res = await browser.tabs.sendMessage(tab.id, req);
            if (res && res.type === "probe-result") {
              answered = true;
              port.postMessage(JSON.stringify(res));
            }
          } catch (e) { /* tab has no bridge content script */ }
        }
        if (!answered) {
          port.postMessage(JSON.stringify({
            type: "probe-result", requestId: req.requestId,
            state: "unknown", source: "none", evidence: "no-tab-answered"
          }));
        }
      } catch (e) { /* native probe timeout handles it */ }
    });
    port.onDisconnect.addListener(() => { port = null; });
  } catch (e) { port = null; }
  return port;
}
ensurePort();
browser.runtime.onMessage.addListener((msg) => {
  const p = ensurePort();
  if (p && msg) {
    try { p.postMessage(JSON.stringify(msg)); } catch (e) { port = null; }
  }
});
