// Receives the per-account fake-location/timezone/language profile
// from the native app (port "fake-location") and stores it so content
// scripts can apply it at document_start on every page. The profile
// is global to the Gecko runtime; the native side re-sends it every
// time an account browser opens, before the entry page loads.
let port = null;
function ensurePort() {
  if (port) return port;
  try {
    port = browser.runtime.connectNative("fake-location");
    port.onMessage.addListener(async (msg) => {
      try {
        const req = typeof msg === "string" ? JSON.parse(msg) : msg;
        if (!req || req.type !== "fake-location-config") return;
        await browser.storage.local.set({
          maamFakeLocationProfile: {
            script: typeof req.script === "string" ? req.script : "",
            config: req.config || null,
            updatedAt: Date.now(),
          },
        });
      } catch (e) { /* content script keeps last good profile */ }
    });
    port.onDisconnect.addListener(() => { port = null; });
  } catch (e) { port = null; }
  return port;
}
ensurePort();
