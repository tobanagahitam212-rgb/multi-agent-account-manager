// Sample MV3 background service worker for Multi Muse's hidden
// background runtime. It proves lifecycle, shared storage, runtime
// messaging, long-lived ports, alarms, badge, and native fetch.
chrome.runtime.onInstalled.addListener(async (details) => {
  await chrome.storage.local.set({
    backgroundReady: true,
    installedReason: details && details.reason ? details.reason : "install",
  });
  chrome.action.setBadgeText({ text: "ON" });
  chrome.alarms.create("sample-heartbeat", { periodInMinutes: 1 });
});

chrome.runtime.onStartup.addListener(() => {
  chrome.storage.local.set({ backgroundReady: true });
  chrome.action.setBadgeText({ text: "ON" });
});

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  if (!message || message.type !== "sample:ping-background") return false;
  chrome.storage.local.get({ backgroundPings: 0 }).then(async (items) => {
    const backgroundPings = (items.backgroundPings || 0) + 1;
    await chrome.storage.local.set({ backgroundPings });
    sendResponse({ ok: true, from: "background", backgroundPings });
  });
  return true;
});

chrome.runtime.onConnect.addListener((port) => {
  if (port.name !== "sample-port") return;
  port.onMessage.addListener((message) => {
    port.postMessage({ ok: true, from: "background-port", echo: message });
  });
});

chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === "sample-heartbeat") {
    chrome.storage.local.set({ lastAlarmAt: Date.now() });
  }
});
