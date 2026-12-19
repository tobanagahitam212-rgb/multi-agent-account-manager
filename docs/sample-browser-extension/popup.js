const out = document.getElementById("out");
const show = (value) => { out.textContent = JSON.stringify(value, null, 2); };
let showingResult = false;
let statusGeneration = 0;

async function status() {
  const generation = ++statusGeneration;
  const items = await chrome.storage.local.get([
    "backgroundReady", "backgroundPings", "contentPings", "visits",
  ]);
  if (!showingResult && generation === statusGeneration) show(items);
}

document.getElementById("ping").addEventListener("click", async () => {
  showingResult = true;
  try {
    const background = await chrome.runtime.sendMessage({ type: "sample:ping-background" });
    const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
    const content = tabs[0]
      ? await chrome.tabs.sendMessage(tabs[0].id, { type: "sample:ping-content" })
      : null;
    const port = chrome.runtime.connect({ name: "sample-port" });
    const portReply = await new Promise((resolve) => {
      port.onMessage.addListener(resolve);
      port.postMessage({ hello: "popup" });
    });
    port.disconnect();
    await chrome.storage.local.set({ popupPingAt: Date.now() });
    showingResult = true;
    show({ background, content, portReply });
  } catch (err) {
    show({ error: String((err && err.message) || err) });
  }
});

document.getElementById("fetch").addEventListener("click", async () => {
  showingResult = true;
  try {
    const response = await fetch("https://example.com/");
    showingResult = true;
    show({ status: response.status, bytes: (await response.text()).length });
  } catch (err) {
    show({ error: String((err && err.message) || err) });
  }
});

chrome.storage.onChanged.addListener(() => { if (!showingResult) status(); });
status();
