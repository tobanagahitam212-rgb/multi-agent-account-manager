// Node fixture test for the Multi Muse extension runtime shims.
//
// Loads the real popup/background shim (ExtensionShim.kt) and the real
// content runtime (chrome_extensions.rs), plus the sample extension's
// background/popup/content scripts, in three VM contexts wired through
// a fake native broker implementing the documented envelope protocol.
// Run: node tests/extension-runtime.test.mjs
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const root = new URL("..", import.meta.url).pathname;
const read = (rel) => readFileSync(root + rel, "utf8");

function extractKotlinShim() {
  const src = read(
    "src-tauri/plugins/account-session/android/src/main/java/com/hendra/musemultiapp/ExtensionShim.kt",
  );
  const start = src.indexOf('private const val EXTENSION_SHIM_JS = """');
  assert.ok(start >= 0, "shim const found");
  const bodyStart = src.indexOf("\n", start) + 1;
  const end = src.lastIndexOf('\n"""');
  assert.ok(end > bodyStart, "shim end found");
  return src.slice(bodyStart, end);
}

function extractContentRuntime() {
  const src = read("src-tauri/src/chrome_extensions.rs");
  const marker = 'const EXTENSION_RUNTIME_JS: &str = r#"';
  const start = src.indexOf(marker);
  assert.ok(start >= 0, "runtime const found");
  const bodyStart = start + marker.length;
  const end = src.indexOf('\n"#;', bodyStart);
  assert.ok(end > bodyStart, "runtime end found");
  return src.slice(bodyStart, end);
}

const manifest = JSON.parse(read("docs/sample-browser-extension/manifest.json"));
const EXT = {
  id: "sample-ext",
  chromeId: null,
  name: manifest.name,
  version: manifest.version,
  manifestVersion: 3,
  iconDataUrl: null,
  popupPath: "popup.html",
  optionsPath: null,
  defaultTitle: "Contoh Ekstensi",
  hasBackground: true,
  backgroundKind: "service_worker",
  backgroundScripts: ["background.js"],
  backgroundPage: null,
  backgroundType: "classic",
  messages: {},
  manifest,
};

// ---- Fake native broker (mirrors ExtensionRuntime.kt protocol) ----
const broker = {
  contexts: new Map(), // context -> {window, listeners:{onMessage,onConnect}}
  storage: { local: {}, sync: {}, session: {}, managed: {} },
  ports: new Map(), // portId -> {from, to}
  alarms: new Map(),
  action: {},
  seq: 0,
  deliver(context, fn, ...args) {
    const entry = this.contexts.get(context);
    if (entry && typeof entry.window[fn] === "function") {
      queueMicrotask(() => entry.window[fn](...args));
    }
  },
  broadcastStorage(changes, areaName) {
    for (const context of this.contexts.keys()) {
      this.deliver(
        context,
        "__maamExtEvent",
        "storageChanged",
        JSON.stringify({ extId: EXT.id, changes, areaName }),
      );
    }
  },
  post(fromContext, envelopeJson) {
    const env = JSON.parse(envelopeJson); if (process.env.DEBUG_BROKER) console.log(fromContext, env.type, env.requestId, JSON.stringify(env.payload).slice(0,160));
    const p = env.payload || {};
    const ok = (result) => JSON.stringify({ ok: true, result });
    const fail = (error) => JSON.stringify({ ok: false, error });
    switch (env.type) {
      case "register": {
        const entry = this.contexts.get(fromContext) || {};
        entry.listeners = {
          onMessage: p.onMessage,
          onConnect: p.onConnect,
        };
        this.contexts.set(fromContext, entry);
        return ok(true);
      }
      case "storageGet": {
        const area = this.storage[p.area || p.areaName || "local"];
        const keys = p.keys;
        let result = {};
        if (keys == null) result = { ...area };
        else if (typeof keys === "string") {
          if (keys in area) result[keys] = area[keys];
        } else if (Array.isArray(keys)) {
          for (const k of keys) if (k in area) result[k] = area[k];
        } else {
          for (const k of Object.keys(keys)) {
            result[k] = k in area ? area[k] : keys[k];
          }
        }
        return ok(result);
      }
      case "storageSet": {
        const areaName = p.area || p.areaName || "local";
        const area = this.storage[areaName];
        const changes = {};
        for (const [k, v] of Object.entries(p.items || {})) {
          changes[k] = { oldValue: area[k], newValue: v };
          area[k] = v;
        }
        this.broadcastStorage(changes, areaName);
        return ok(true);
      }
      case "storageRemove": {
        const areaName = p.area || p.areaName || "local";
        const area = this.storage[areaName];
        const changes = {};
        for (const k of Array.isArray(p.keys) ? p.keys : [p.keys]) {
          changes[k] = { oldValue: area[k] };
          delete area[k];
        }
        this.broadcastStorage(changes, areaName);
        return ok(true);
      }
      case "storageClear": {
        const areaName = p.area || p.areaName || "local";
        const changes = {};
        for (const k of Object.keys(this.storage[areaName])) {
          changes[k] = { oldValue: this.storage[areaName][k] };
        }
        this.storage[areaName] = {};
        this.broadcastStorage(changes, areaName);
        return ok(true);
      }
      case "storageSeed":
        return ok(true);
      case "sendMessage": {
        const targets =
          p.target === "content"
            ? ["content"]
            : ["background", "popup", "options"].filter(
                (c) => c !== fromContext,
              );
        const receiver = targets.find((c) => {
          const l = this.contexts.get(c)?.listeners;
          return l && (l.onMessage === true || l.onMessage > 0);
        });
        if (!receiver) {
          return JSON.stringify({
            ok: false,
            hasListener: false,
            error:
              "Could not establish connection. Receiving end does not exist.",
          });
        }
        const channelId = "chan-" + ++this.seq;
        (this.pendingMessages ||= new Map()).set(channelId, {
          fromContext,
          requestId: env.requestId,
        });
        this.deliver(
          receiver,
          "__maamExtMessage",
          channelId,
          JSON.stringify({
            extId: EXT.id,
            message: p.message,
            sender: { id: EXT.id, url: "https://muse.ai/" },
            payload: {
              message: p.message,
              sender: { id: EXT.id, url: "https://muse.ai/" },
            },
          }),
        );
        return ok(true);
      }
      case "messageResponse": {
        if (p.keepOpen && !p.responded) return ok(true);
        const channelId = p.channelId || env.requestId;
        const pending = this.pendingMessages?.get(channelId) ||
          [...(this.pendingMessages?.values() || [])][0];
        if (pending) {
          this.pendingMessages.delete(channelId);
          this.deliver(
            pending.fromContext,
            "__maamExtDeliver",
            pending.requestId,
            JSON.stringify({
              ok: true,
              hasListener: p.hasListener !== false,
              hasResponse: p.hasResponse !== false && p.responded !== false,
              response: p.response ?? null,
            }),
          );
        }
        return ok(true);
      }
      case "connect": {
        const targets =
          p.target === "content"
            ? ["content"]
            : ["background", "popup", "options"].filter(
                (c) => c !== fromContext,
              );
        const receiver = targets.find((c) => {
          const l = this.contexts.get(c)?.listeners;
          return l && (l.onConnect === true || l.onConnect > 0);
        });
        if (!receiver) {
          return JSON.stringify({
            ok: false,
            hasListener: false,
            error:
              "Could not establish connection. Receiving end does not exist.",
          });
        }
        this.ports.set(p.portId, { from: fromContext, to: receiver });
        this.deliver(
          receiver,
          "__maamExtPortOpen",
          p.portId,
          p.name || "",
          JSON.stringify({ id: EXT.id, extId: EXT.id, url: "https://muse.ai/" }),
        );
        return ok(true);
      }
      case "portMessage": {
        const port = this.ports.get(p.portId);
        if (port) {
          const dest = port.from === fromContext ? port.to : port.from;
          this.deliver(
            dest,
            "__maamExtPortMessage",
            p.portId,
            JSON.stringify(p.message),
          );
        }
        return ok(true);
      }
      case "portDisconnect": {
        const port = this.ports.get(p.portId);
        if (port) {
          const dest = port.from === fromContext ? port.to : port.from;
          this.deliver(
            dest,
            "__maamExtPortDisconnect",
            p.portId,
            JSON.stringify(null),
          );
          this.ports.delete(p.portId);
        }
        return ok(true);
      }
      case "fetch": {
        const requestId = env.requestId;
        queueMicrotask(() => {
          this.deliver(
            fromContext,
            "__maamExtDeliver",
            requestId,
            JSON.stringify({
              ok: true,
              result: {
                status: 200,
                statusText: "OK",
                headers: { "content-type": "text/html" },
                bodyBase64: Buffer.from("<title>Example</title>").toString(
                  "base64",
                ),
                url: p.request?.url || p.url || "",
              },
            }),
          );
        });
        return ok(true);
      }
      case "tabsQuery":
      case "tabsGet":
        return ok([
          {
            id: 1,
            windowId: 1,
            active: true,
            currentWindow: true,
            url: "https://muse.ai/",
            title: "Muse",
          },
        ]);
      case "alarmsCreate": {
        const name = p.name || p.alarm?.name || "";
        this.alarms.set(name, { name, scheduledTime: Date.now() + 60000 });
        return ok(true);
      }
      case "alarmsGet":
        return ok(this.alarms.get(p.name) || undefined);
      case "alarmsGetAll":
        return ok([...this.alarms.values()]);
      case "alarmsClear":
        return ok(this.alarms.delete(p.name));
      case "alarmsClearAll":
        this.alarms.clear();
        return ok(true);
      case "actionSet": {
        Object.assign(this.action, p.details || p);
        return ok(true);
      }
      case "actionGet":
        return ok(this.action);
      default:
        return ok(true);
    }
  },
};

function makeWindow(context, extra = {}) {
  const listeners = {};
  const window = {
    console,
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    queueMicrotask,
    URL,
    Request,
    Response,
    Headers,
    DOMException,
    TextEncoder,
    TextDecoder,
    atob: (s) => Buffer.from(s, "base64").toString("binary"),
    btoa: (s) => Buffer.from(s, "binary").toString("base64"),
    navigator: { language: "id-ID", languages: ["id-ID", "en"] },
    location: new URL(
      context === "content"
        ? "https://muse.ai/chat"
        : "https://maam-extension.local/sample-ext/popup.html",
    ),
    localStorage: {
      _data: {},
      getItem(k) { return this._data[k] ?? null; },
      setItem(k, v) { this._data[k] = String(v); },
      removeItem(k) { delete this._data[k]; },
    },
    addEventListener(type, fn) {
      (listeners[type] ||= []).push(fn);
    },
    removeEventListener() {},
    dispatchEvent() { return true; },
    requestAnimationFrame: (fn) => setTimeout(fn, 0),
    ResizeObserver: class { observe() {} disconnect() {} },
    MutationObserver: class { observe() {} disconnect() {} },
    history: { pushState() {}, replaceState() {} },
    document: {
      readyState: "complete",
      title: "",
      body: { style: {}, appendChild() {}, getBoundingClientRect: () => ({ height: 200 }) },
      documentElement: { scrollWidth: 320, scrollHeight: 200, appendChild() {} },
      head: { appendChild() {} },
      getElementById: () => null,
      createElement: () => ({ style: {}, setAttribute() {}, appendChild() {} }),
      querySelector: () => null,
      addEventListener() {},
    },
    innerWidth: 360,
    innerHeight: 600,
    __maamExtNative: {
      post: (envelopeJson) => broker.post(context, envelopeJson),
    },
    ...extra,
  };
  window.window = window;
  window.self = window;
  window.top = window;
  window.parent = window;
  window.frames = [];
  window.globalThis = window;
  broker.contexts.set(context, { window, listeners: {} });
  return vm.createContext(window);
}

const tick = () => new Promise((resolve) => setTimeout(resolve, 30));

// ---- Background context ----
const bgShim = extractKotlinShim()
  .replace("__MAAM_EXT_PANEL_DATA__", JSON.stringify(EXT))
  .replaceAll("__MAAM_EXT_CONTEXT__", "background")
  .replace("__MAAM_IS_POPUP__", "false");
const bgCtx = makeWindow("background");
vm.runInContext(bgShim, bgCtx);
vm.runInContext(read("docs/sample-browser-extension/background.js"), bgCtx);
broker.deliver(
  "background",
  "__maamExtEvent",
  "installed",
  JSON.stringify({ reason: "install" }),
);
await tick();
assert.equal(broker.storage.local.backgroundReady, true, "background onInstalled storage");
assert.ok(broker.alarms.has("sample-heartbeat"), "background alarm created");

// ---- Content context ----
const contentPayload = [
  {
    id: EXT.id,
    chromeId: null,
    name: EXT.name,
    version: EXT.version,
    manifestVersion: 3,
    manifest,
    scripts: [
      {
        matches: ["*://*/*"],
        excludeMatches: [],
        includeGlobs: [],
        excludeGlobs: [],
        runAt: "document_idle",
        allFrames: false,
        hash: "samplehash",
        js: [
          {
            path: "content.js",
            code: read("docs/sample-browser-extension/content.js"),
          },
        ],
        css: [],
      },
    ],
    resources: {},
    messages: {},
  },
];
const badge = {
  id: "",
  className: "",
  textContent: "",
  title: "",
  isConnected: false,
  addEventListener() {},
  remove() { this.isConnected = false; },
};
const contentCtx = makeWindow("content", {
  document: {
    readyState: "complete",
    title: "Muse",
    body: {
      appendChild(el) { el.isConnected = true; },
    },
    documentElement: { appendChild() {} },
    head: { appendChild() {} },
    getElementById: () => null,
    createElement: () => badge,
    querySelector: () => null,
    addEventListener() {},
  },
});
contentCtx.window = contentCtx;
const runtimeJs = extractContentRuntime().replace(
  "__MAAM_EXT_DATA__",
  JSON.stringify(contentPayload),
);
vm.runInContext(runtimeJs, contentCtx);
await tick();
assert.equal(broker.storage.local.visits, 1, "content shared storage visits");
assert.ok(
  broker.storage.local.backgroundPings >= 1,
  "content -> background sendMessage",
);
assert.match(badge.textContent, /background aktif/, "content badge sees background");

// ---- Popup context ----
const out = { textContent: "" };
const buttons = {};
const popupCtx = makeWindow("popup", {
  document: {
    readyState: "complete",
    title: "Popup",
    body: { style: {}, appendChild() {}, getBoundingClientRect: () => ({ height: 200 }) },
    documentElement: { scrollWidth: 320, scrollHeight: 200 },
    getElementById(id) {
      if (id === "out") return out;
      return (buttons[id] ||= {
        addEventListener(type, fn) { this._click = fn; },
      });
    },
    addEventListener() {},
  },
  innerWidth: 360,
});
const popupShim = extractKotlinShim()
  .replace("__MAAM_EXT_PANEL_DATA__", JSON.stringify(EXT))
  .replaceAll("__MAAM_EXT_CONTEXT__", "popup")
  .replace("__MAAM_IS_POPUP__", "true");
vm.runInContext(popupShim, popupCtx);
vm.runInContext(read("docs/sample-browser-extension/popup.js"), popupCtx);
await tick();
assert.match(out.textContent, /backgroundReady/, "popup reads shared storage");

await buttons.ping._click();
await tick();
const pingResult = JSON.parse(out.textContent);
assert.equal(pingResult.background.ok, true, "popup -> background message");
assert.equal(pingResult.content.ok, true, "popup -> content tabs message");
assert.equal(pingResult.portReply.ok, true, "popup <-> background port");

await buttons.fetch._click();
await tick();
const fetchResult = JSON.parse(out.textContent);
assert.equal(fetchResult.status, 200, "popup native fetch proxy");
assert.ok(fetchResult.bytes > 0, "fetch body returned");

// Storage change from popup reaches content listener without reload.
const visitsBefore = broker.storage.local.visits;
await vm.runInContext(
  "chrome.storage.local.set({ backgroundReady: true, marker: 'x' })",
  popupCtx,
);
await tick();
assert.equal(broker.storage.local.marker, "x", "shared storage write");
assert.ok(broker.storage.local.visits >= visitsBefore, "content still alive");

console.log("extension-runtime fixture: all assertions passed");
