package com.hendra.musemultiapp

/**
 * Builds the `chrome.*` shim injected as the first script of every
 * extension page this app hosts: popup, options, and the hidden
 * background page/service-worker host. All three contexts talk to the
 * native broker ([ExtensionRuntimeManager]) through the
 * `__maamExtNative.post(envelopeJson)` bridge; content scripts use the
 * same envelope protocol from the account page (implemented in Rust).
 *
 * APIs that genuinely cannot work in this WebView subset (proxy/VPN
 * control, declarativeNetRequest rule enforcement, blocking webRequest,
 * devtools, native messaging, identity) fail Chrome-style — callback
 * with `runtime.lastError` set, or a rejected promise — instead of
 * throwing synchronously or never calling back, which is what left
 * popups spinning forever.
 */
object ExtensionShim {

    fun build(ext: PanelExtension, context: String): String {
        // Keep the embedded JSON from closing the script tag early.
        val data = ext.rawJson.replace("</", "<\\/")
        return EXTENSION_SHIM_JS
            .replace("__MAAM_EXT_PANEL_DATA__", data)
            .replace("__MAAM_EXT_CONTEXT__", context)
            .replace("__MAAM_IS_POPUP__", if (context == "popup") "true" else "false")
    }

    /**
     * Inject the background shim into a real MV2 background page.
     * The extension page CSP meta is stripped: it would block the shim
     * itself, and only the extension's own installed files are served.
     */
    fun injectBackgroundHtml(html: String, ext: PanelExtension): String {
        val page = CSP_META_REGEX.replace(html, "")
        val prefix = "<script>" + build(ext, "background") + "</script>"
        val headEnd = HEAD_OPEN_REGEX.find(page)
        if (headEnd != null) {
            val insertAt = headEnd.range.last + 1
            return page.substring(0, insertAt) + prefix + page.substring(insertAt)
        }
        val htmlEnd = HTML_OPEN_REGEX.find(page)
        if (htmlEnd != null) {
            val insertAt = htmlEnd.range.last + 1
            return page.substring(0, insertAt) + prefix + page.substring(insertAt)
        }
        val firstScript = page.indexOf("<script", ignoreCase = true)
        if (firstScript >= 0) {
            return page.substring(0, firstScript) + prefix + page.substring(firstScript)
        }
        return prefix + page
    }

    private val CSP_META_REGEX = Regex(
        "<meta[^>]+http-equiv\\s*=\\s*[\"']?Content-Security-Policy[\"']?[^>]*>",
        RegexOption.IGNORE_CASE,
    )
    private val HEAD_OPEN_REGEX = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_REGEX = Regex("<html[^>]*>", RegexOption.IGNORE_CASE)
}

private const val EXTENSION_SHIM_JS = """
(() => {
  const EXT = __MAAM_EXT_PANEL_DATA__;
  const CONTEXT = "__MAAM_EXT_CONTEXT__";
  const IS_POPUP = __MAAM_IS_POPUP__;
  const IS_BACKGROUND = CONTEXT === 'background';
  const bridge = window.__maamExtNative || null;
  const runtimeId = EXT.chromeId || EXT.id;
  const instanceId = CONTEXT + '-' + Date.now() + '-' +
    Math.random().toString(36).slice(2, 10);
  const pending = Object.create(null);
  let requestSeq = 0;
  const NativeXHR = window.XMLHttpRequest || null;
  const nativeFetch = typeof window.fetch === 'function'
    ? window.fetch.bind(window) : null;

  // ---- Native broker envelope -------------------------------------------
  // {v:1, extId, context, instanceId, type, requestId, payload}.
  // post() answers synchronously with {ok, result?, error?, pending?};
  // async operations deliver later through __maamExtDeliver(requestId, json).
  function post(type, payload, requestId) {
    if (!bridge) return { ok: false, error: 'Native extension bridge unavailable' };
    try {
      const raw = bridge.post(JSON.stringify({
        v: 1,
        extId: EXT.id,
        context: CONTEXT,
        instanceId: instanceId,
        type: type,
        requestId: requestId || null,
        payload: payload || {},
      }));
      const parsed = JSON.parse(raw || 'null');
      return parsed && typeof parsed === 'object'
        ? parsed : { ok: false, error: 'Invalid native response' };
    } catch (err) {
      return { ok: false, error: String((err && err.message) || err) };
    }
  }
  function postAsync(type, payload, timeoutMs) {
    return new Promise((resolve) => {
      const requestId = instanceId + '-' + (++requestSeq);
      const timer = setTimeout(() => {
        if (pending[requestId]) {
          delete pending[requestId];
          resolve({ ok: false, error: 'Timed out waiting for the extension runtime' });
        }
      }, timeoutMs || 20000);
      pending[requestId] = (value) => { clearTimeout(timer); resolve(value); };
      const res = post(type, payload, requestId);
      if (res && res.ok === false) {
        clearTimeout(timer);
        delete pending[requestId];
        resolve(res);
      }
    });
  }
  window.__maamExtDeliver = (requestId, payloadJson) => {
    const entry = pending[requestId];
    if (!entry) return;
    delete pending[requestId];
    let payload = null;
    try { payload = JSON.parse(payloadJson); } catch (_) {}
    entry(payload || { ok: false, error: 'Invalid response from extension runtime' });
  };

  const runtimeObj = { lastError: null };
  function finish(value, callback) {
    if (typeof callback === 'function') {
      queueMicrotask(() => { try { callback(value); } catch (_) {} });
    }
    return Promise.resolve(value);
  }
  function failApi(message, callback) {
    if (typeof callback === 'function') {
      runtimeObj.lastError = { message: message };
      queueMicrotask(() => {
        try { callback(undefined); } catch (_) {}
        runtimeObj.lastError = null;
      });
      return Promise.resolve(undefined);
    }
    return Promise.reject(new Error(message));
  }
  function settle(payload, callback, mapResult) {
    if (!payload || payload.ok === false) {
      return failApi(
        (payload && payload.error) || 'Extension runtime error', callback);
    }
    const value = mapResult ? mapResult(payload.result) : payload.result;
    return finish(value === null ? undefined : value, callback);
  }
  function makeEvent(onChange) {
    const fns = [];
    return {
      addListener(fn) {
        if (typeof fn === 'function' && !fns.includes(fn)) {
          fns.push(fn);
          if (onChange) onChange();
        }
      },
      removeListener(fn) {
        const i = fns.indexOf(fn);
        if (i >= 0) { fns.splice(i, 1); if (onChange) onChange(); }
      },
      hasListener(fn) { return fns.includes(fn); },
      hasListeners() { return fns.length > 0; },
      _fire() {
        for (const fn of fns.slice()) {
          try { fn.apply(null, arguments); } catch (_) {}
        }
      },
      _listeners() { return fns.slice(); },
    };
  }

  // ---- Context registration + lifecycle ---------------------------------
  const messageEvent = makeEvent(() => registerContext());
  const connectEvent = makeEvent(() => registerContext());
  const installedEvent = makeEvent(() => registerContext());
  const startupEvent = makeEvent(() => registerContext());
  const alarmEvent = makeEvent();
  const storageChangedEvent = makeEvent();
  const actionClickedEvent = makeEvent();
  function listenerFlags() {
    return {
      instanceId: instanceId,
      onMessage: messageEvent.hasListeners(),
      onConnect: connectEvent.hasListeners(),
      onInstalled: installedEvent.hasListeners(),
      onStartup: startupEvent.hasListeners(),
      url: location.href,
    };
  }
  function registerContext() { post('register', listenerFlags()); }
  registerContext();
  window.addEventListener('pagehide', () => {
    post('unregister', { instanceId: instanceId });
  });
  function lifecycleReady() {
    post('lifecycleReady', listenerFlags());
    if (IS_BACKGROUND) {
      // Service-worker style lifecycle events for code that initialises
      // in install/activate handlers. There is no real SW registration;
      // the background page itself is the worker host.
      try { window.dispatchEvent(new Event('install')); } catch (_) {}
      try { window.dispatchEvent(new Event('activate')); } catch (_) {}
    }
  }
  if (document.readyState === 'complete') {
    setTimeout(lifecycleReady, 0);
  } else {
    window.addEventListener('load', () => setTimeout(lifecycleReady, 0));
  }

  // ---- Storage (one native store shared by every context) ---------------
  // Seed the native store from the legacy per-origin localStorage
  // namespace, but only when the native area is still empty (native
  // decides), so values saved by older builds survive the migration.
  for (const area of ['local', 'sync', 'session']) {
    try {
      const raw = localStorage.getItem(
        '__maam_ext_storage__' + area + '__' + EXT.id);
      if (raw) {
        const items = JSON.parse(raw);
        if (items && typeof items === 'object' &&
            Object.keys(items).length > 0) {
          post('storageSeed', { area: area, items: items });
        }
      }
    } catch (_) {}
  }
  function makeStorageArea(area) {
    return {
      get(keys, callback) {
        if (typeof keys === 'function') { callback = keys; keys = null; }
        const res = post('storageGet', {
          area: area, keys: keys === undefined ? null : keys,
        });
        return settle(res, callback, (result) => result || {});
      },
      set(items, callback) {
        const res = post('storageSet', { area: area, items: items || {} });
        return settle(res, callback, () => undefined);
      },
      remove(keys, callback) {
        const res = post('storageRemove', {
          area: area, keys: Array.isArray(keys) ? keys : [keys],
        });
        return settle(res, callback, () => undefined);
      },
      clear(callback) {
        const res = post('storageClear', { area: area });
        return settle(res, callback, () => undefined);
      },
      getBytesInUse(keys, callback) {
        if (typeof keys === 'function') { callback = keys; keys = null; }
        const res = post('storageGet', { area: area, keys: keys });
        if (!res || res.ok === false) {
          return failApi((res && res.error) || 'storage error', callback);
        }
        let size = 0;
        try { size = JSON.stringify(res.result || {}).length; } catch (_) {}
        return finish(size, callback);
      },
      getKeys(callback) {
        const res = post('storageGet', { area: area, keys: null });
        if (!res || res.ok === false) {
          return failApi((res && res.error) || 'storage error', callback);
        }
        return finish(Object.keys(res.result || {}), callback);
      },
      setAccessLevel(options, callback) { return finish(undefined, callback); },
      onChanged: storageChangedEvent,
      QUOTA_BYTES: 10485760,
      QUOTA_BYTES_PER_ITEM: 8192,
      MAX_ITEMS: 512,
      MAX_WRITE_OPERATIONS_PER_HOUR: 1800,
      MAX_WRITE_OPERATIONS_PER_MINUTE: 120,
    };
  }

  // ---- Messages ----------------------------------------------------------
  function sendMessageImpl(target, message, callback) {
    const promise = postAsync('sendMessage', {
      target: target,
      message: message === undefined ? null : message,
      sender: { id: runtimeId, url: location.href },
    }, 25000).then((payload) => {
      if (!payload || payload.ok === false) {
        const messageText = (payload && payload.error) ||
          'Could not establish connection. Receiving end does not exist.';
        if (typeof callback === 'function') {
          runtimeObj.lastError = { message: messageText };
          try { callback(undefined); } catch (_) {}
          runtimeObj.lastError = null;
          return undefined;
        }
        throw new Error(messageText);
      }
      runtimeObj.lastError = null;
      const response = payload.response === null ? undefined : payload.response;
      if (typeof callback === 'function') {
        try { callback(response); } catch (_) {}
      }
      return response;
    });
    if (typeof callback === 'function') promise.catch(() => {});
    return promise;
  }
  window.__maamExtMessage = (channelId, envelopeJson) => {
    let envelope = {};
    try { envelope = JSON.parse(envelopeJson) || {}; } catch (_) {}
    const listeners = messageEvent._listeners();
    if (listeners.length === 0) {
      post('messageResponse', {
        channelId: channelId, hasListener: false,
        responded: false, keepOpen: false,
      });
      return;
    }
    let responded = false;
    let keepOpen = false;
    const sendResponse = (response) => {
      if (responded) return;
      responded = true;
      post('messageResponse', {
        channelId: channelId, hasListener: true, responded: true,
        keepOpen: false, response: response === undefined ? null : response,
      });
    };
    const closeWithoutResponse = () => {
      if (responded) return;
      post('messageResponse', {
        channelId: channelId, hasListener: true,
        responded: false, keepOpen: false,
      });
    };
    for (const fn of listeners) {
      try {
        const ret = fn(
          envelope.message,
          envelope.sender || { id: runtimeId, url: location.href },
          sendResponse);
        if (ret === true) {
          keepOpen = true;
        } else if (ret && typeof ret.then === 'function') {
          keepOpen = true;
          ret.then((value) => {
            if (value !== undefined) sendResponse(value);
            else closeWithoutResponse();
          }, () => closeWithoutResponse());
        }
      } catch (_) {}
    }
    if (!responded) {
      post('messageResponse', {
        channelId: channelId, hasListener: true,
        responded: false, keepOpen: keepOpen,
      });
    }
  };

  // ---- Ports -------------------------------------------------------------
  const ports = Object.create(null);
  function makePort(portId, name, sender) {
    const onMessage = makeEvent();
    const onDisconnect = makeEvent();
    let disconnected = false;
    const port = {
      name: name || '',
      sender: sender || { id: runtimeId, url: location.href },
      error: null,
      postMessage(message) {
        if (disconnected) {
          throw new Error('Attempting to use a disconnected port object');
        }
        post('portMessage', {
          portId: portId, message: message === undefined ? null : message,
        });
      },
      disconnect() {
        if (disconnected) return;
        disconnected = true;
        delete ports[portId];
        post('portDisconnect', { portId: portId });
      },
      onMessage: onMessage,
      onDisconnect: onDisconnect,
      _message(message) { onMessage._fire(message, port); },
      _disconnect(error) {
        if (disconnected) return;
        disconnected = true;
        delete ports[portId];
        if (error) {
          runtimeObj.lastError = error;
          port.error = error;
        }
        try { onDisconnect._fire(port); } catch (_) {}
        runtimeObj.lastError = null;
      },
    };
    ports[portId] = port;
    return port;
  }
  function connectImpl(target, name) {
    const portId = instanceId + '-port-' + (++requestSeq);
    const port = makePort(portId, name || '', null);
    const res = post('connect', {
      portId: portId, name: name || '', target: target,
    });
    if (res && res.ok === false) {
      queueMicrotask(() => port._disconnect({
        message: res.error ||
          'Could not establish connection. Receiving end does not exist.',
      }));
    }
    return port;
  }
  window.__maamExtPortOpen = (portId, name, senderJson) => {
    if (ports[portId]) return;
    let sender = null;
    try { sender = JSON.parse(senderJson); } catch (_) {}
    const port = makePort(portId, name, sender);
    if (!connectEvent.hasListeners()) {
      port.disconnect();
      return;
    }
    connectEvent._fire(port);
  };
  window.__maamExtPortMessage = (portId, messageJson) => {
    const port = ports[portId];
    if (!port) return;
    let message = null;
    try { message = JSON.parse(messageJson); } catch (_) {}
    port._message(message);
  };
  window.__maamExtPortDisconnect = (portId, errorJson) => {
    const port = ports[portId];
    if (!port) return;
    let error = null;
    try { error = JSON.parse(errorJson); } catch (_) {}
    port._disconnect(error && error.message ? error : null);
  };
  window.__maamExtEvent = (type, payloadJson) => {
    let payload = {};
    try { payload = JSON.parse(payloadJson) || {}; } catch (_) {}
    if (type === 'storageChanged') {
      storageChangedEvent._fire(payload.changes || {}, payload.areaName);
    } else if (type === 'installed') {
      installedEvent._fire(payload);
    } else if (type === 'startup') {
      startupEvent._fire();
    } else if (type === 'alarm') {
      alarmEvent._fire(payload);
    } else if (type === 'actionClicked') {
      actionClickedEvent._fire(payload.tab || payload);
    }
  };

  // ---- Fetch / XHR CORS bypass (popup + background only) -----------------
  // Extension pages on the fake host would be CORS-blocked from calling
  // real APIs (location search etc.). Route public http/https requests
  // through the native broker, which strips credentials and refuses
  // private/loopback targets. Extension-local, data: and blob: URLs
  // keep using the WebView's own fetch/XHR.
  function bytesToBase64(bytes) {
    let binary = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      binary += String.fromCharCode.apply(
        null, bytes.subarray(i, i + chunk));
    }
    return btoa(binary);
  }
  function base64ToBytes(base64) {
    const binary = atob(base64 || '');
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    return bytes;
  }
  function isProxiedUrl(url) {
    return /^https?:\/\//i.test(url) &&
      url.indexOf('https://maam-extension.local/') !== 0;
  }
  function nativeFetchRequest(request) {
    return postAsync('fetch', { request: request }, 60000);
  }
  async function maamFetch(input, init) {
    const signal = (init && init.signal) ||
      (input && typeof input === 'object' ? input.signal : null);
    if (signal && signal.aborted) {
      throw new DOMException('The operation was aborted.', 'AbortError');
    }
    const req = new Request(input, init);
    if (!isProxiedUrl(req.url)) {
      return nativeFetch ? nativeFetch(input, init)
        : Promise.reject(new TypeError('fetch is not available'));
    }
    const headers = {};
    req.headers.forEach((value, key) => { headers[key] = value; });
    let bodyBase64 = null;
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      const buffer = await req.arrayBuffer();
      if (buffer.byteLength > 0) {
        bodyBase64 = bytesToBase64(new Uint8Array(buffer));
      }
    }
    const work = nativeFetchRequest({
      url: req.url,
      method: req.method,
      headers: headers,
      bodyBase64: bodyBase64,
      redirect: req.redirect || 'follow',
    }).then((payload) => {
      if (!payload || payload.ok === false) {
        throw new TypeError((payload && payload.error) || 'Failed to fetch');
      }
      const result = payload.result || {};
      const respHeaders = new Headers();
      const rawHeaders = result.headers || {};
      for (const name of Object.keys(rawHeaders)) {
        const values = rawHeaders[name];
        if (Array.isArray(values)) {
          for (const value of values) {
            try { respHeaders.append(name, value); } catch (_) {}
          }
        } else if (values != null) {
          try { respHeaders.append(name, String(values)); } catch (_) {}
        }
      }
      const nullBody = [204, 205, 304].includes(result.status);
      const bytes = base64ToBytes(result.bodyBase64 || '');
      let statusText = String(result.statusText || '')
        .replace(/[^\x20-\x7E]/g, '');
      const response = new Response(nullBody ? null : bytes, {
        status: result.status || 200,
        statusText: statusText,
        headers: respHeaders,
      });
      try {
        Object.defineProperty(response, 'url', { value: result.url || req.url });
        Object.defineProperty(response, 'redirected', {
          value: !!result.redirected,
        });
      } catch (_) {}
      return response;
    });
    if (!signal) return work;
    return Promise.race([
      work,
      new Promise((resolve, reject) => {
        signal.addEventListener('abort', () => {
          reject(new DOMException('The operation was aborted.', 'AbortError'));
        }, { once: true });
      }),
    ]);
  }
  function MaamXHR() {
    this._headers = {};
    this._listeners = {};
    this._responseHeaders = {};
    this.readyState = 0;
    this.status = 0;
    this.statusText = '';
    this.responseText = '';
    this.response = null;
    this.responseType = '';
    this.responseURL = '';
    this.timeout = 0;
    this.withCredentials = false;
    this.upload = {
      addEventListener() {}, removeEventListener() {},
    };
  }
  MaamXHR.UNSENT = 0; MaamXHR.OPENED = 1; MaamXHR.HEADERS_RECEIVED = 2;
  MaamXHR.LOADING = 3; MaamXHR.DONE = 4;
  MaamXHR.prototype.addEventListener = function (type, fn) {
    (this._listeners[type] = this._listeners[type] || []).push(fn);
  };
  MaamXHR.prototype.removeEventListener = function (type, fn) {
    const list = this._listeners[type] || [];
    const i = list.indexOf(fn);
    if (i >= 0) list.splice(i, 1);
  };
  MaamXHR.prototype._fire = function (type) {
    const event = { type: type, target: this, currentTarget: this };
    const handler = this['on' + type];
    if (typeof handler === 'function') {
      try { handler.call(this, event); } catch (_) {}
    }
    for (const fn of (this._listeners[type] || []).slice()) {
      try { fn.call(this, event); } catch (_) {}
    }
  };
  MaamXHR.prototype.open = function (method, url, async) {
    this._method = String(method || 'GET').toUpperCase();
    this._url = new URL(String(url), location.href).href;
    this._async = async !== false;
    this.readyState = 1;
    this._fire('readystatechange');
  };
  MaamXHR.prototype.setRequestHeader = function (name, value) {
    this._headers[String(name)] = String(value);
  };
  MaamXHR.prototype.getResponseHeader = function (name) {
    const values = this._responseHeaders[String(name).toLowerCase()];
    return values ? values.join(', ') : null;
  };
  MaamXHR.prototype.getAllResponseHeaders = function () {
    let out = '';
    for (const name of Object.keys(this._responseHeaders)) {
      out += name + ': ' + this._responseHeaders[name].join(', ') + '\r\n';
    }
    return out;
  };
  MaamXHR.prototype.overrideMimeType = function () {};
  MaamXHR.prototype.abort = function () {
    this._aborted = true;
    this.readyState = 4;
    this._fire('readystatechange');
    this._fire('abort');
    this._fire('loadend');
  };
  MaamXHR.prototype.send = function (body) {
    const self = this;
    // Same-host / non-http / synchronous requests keep the native XHR.
    if (!isProxiedUrl(this._url) || !this._async) {
      if (!NativeXHR) { this._fire('error'); return; }
      const xhr = new NativeXHR();
      xhr.open(this._method, this._url, this._async);
      for (const name of Object.keys(this._headers)) {
        try { xhr.setRequestHeader(name, this._headers[name]); } catch (_) {}
      }
      xhr.responseType = this.responseType;
      xhr.timeout = this.timeout;
      const copy = () => {
        self.readyState = xhr.readyState;
        self.status = xhr.status;
        self.statusText = xhr.statusText;
        self.responseURL = xhr.responseURL;
        try { self.responseText = xhr.responseText; } catch (_) {}
        try { self.response = xhr.response; } catch (_) {}
      };
      xhr.onreadystatechange = () => { copy(); self._fire('readystatechange'); };
      xhr.onload = () => { copy(); self._fire('load'); self._fire('loadend'); };
      xhr.onerror = () => { copy(); self._fire('error'); self._fire('loadend'); };
      xhr.ontimeout = () => { copy(); self._fire('timeout'); self._fire('loadend'); };
      xhr.send(body);
      if (!this._async) copy();
      return;
    }
    const finishWithError = (type) => {
      if (self._aborted) return;
      self.status = 0;
      self.readyState = 4;
      self._fire('readystatechange');
      self._fire(type || 'error');
      self._fire('loadend');
    };
    const run = async () => {
      let bodyBase64 = null;
      if (self._method !== 'GET' && self._method !== 'HEAD' &&
          body != null) {
        const req = new Request(self._url, {
          method: self._method, headers: self._headers, body: body,
        });
        const buffer = await req.arrayBuffer();
        if (buffer.byteLength > 0) {
          bodyBase64 = bytesToBase64(new Uint8Array(buffer));
        }
      }
      const payload = await postAsync('fetch', {
        request: {
          url: self._url, method: self._method, headers: self._headers,
          bodyBase64: bodyBase64, redirect: 'follow',
        },
      }, self.timeout > 0 ? self.timeout : 60000);
      if (self._aborted) return;
      if (!payload || payload.ok === false) {
        finishWithError(
          payload && /timed out/i.test(payload.error || '')
            ? 'timeout' : 'error');
        return;
      }
      const result = payload.result || {};
      self.status = result.status || 0;
      self.statusText = result.statusText || '';
      self.responseURL = result.url || self._url;
      const rawHeaders = result.headers || {};
      for (const name of Object.keys(rawHeaders)) {
        const values = rawHeaders[name];
        self._responseHeaders[name.toLowerCase()] =
          Array.isArray(values) ? values.map(String) : [String(values)];
      }
      const bytes = base64ToBytes(result.bodyBase64 || '');
      self.responseText = new TextDecoder().decode(bytes);
      if (self.responseType === 'arraybuffer') {
        self.response = bytes.buffer.slice(
          bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
      } else if (self.responseType === 'blob') {
        self.response = new Blob([bytes], {
          type: self.getResponseHeader('content-type') || '',
        });
      } else if (self.responseType === 'json') {
        try { self.response = JSON.parse(self.responseText); }
        catch (_) { self.response = null; }
      } else if (self.responseType === 'document') {
        try {
          self.response = new DOMParser().parseFromString(
            self.responseText, 'text/html');
        } catch (_) { self.response = null; }
      } else {
        self.response = self.responseText;
      }
      self.readyState = 4;
      self._fire('readystatechange');
      self._fire('load');
      self._fire('loadend');
    };
    run().catch(() => finishWithError('error'));
  };
  if (CONTEXT === 'popup' || IS_BACKGROUND) {
    window.fetch = maamFetch;
    window.XMLHttpRequest = MaamXHR;
  }

  // ---- Tabs / scripting / action / alarms --------------------------------
  function tabCall(type, payload, callback, mapResult) {
    const res = post(type, payload);
    return settle(res, callback, mapResult || ((result) => result));
  }
  function cssIdFor(css) {
    let hash = 0;
    const text = String(css || '');
    for (let i = 0; i < text.length; i++) {
      hash = ((hash << 5) - hash + text.charCodeAt(i)) | 0;
    }
    return 'maam-css-' + (hash >>> 0).toString(16);
  }
  function scriptingCall(payload, callback, wrapResult) {
    const promise = postAsync('scripting', payload, 20000)
      .then((resultPayload) => {
        if (!resultPayload || resultPayload.ok === false) {
          const message = (resultPayload && resultPayload.error) ||
            'Script execution failed';
          if (typeof callback === 'function') {
            runtimeObj.lastError = { message: message };
            try { callback(undefined); } catch (_) {}
            runtimeObj.lastError = null;
            return undefined;
          }
          throw new Error(message);
        }
        const result = resultPayload.result === null
          ? undefined : resultPayload.result;
        const value = wrapResult === 'scripting'
          ? [{ frameId: 0, result: result }]
          : wrapResult === 'tabs' ? [result] : undefined;
        if (typeof callback === 'function') {
          try { callback(value); } catch (_) {}
        }
        return value;
      });
    if (typeof callback === 'function') promise.catch(() => {});
    return promise;
  }
  function actionCall(kind, details, callback) {
    const res = post('actionSet', { kind: kind, value: details || {} });
    return settle(res, callback, () => undefined);
  }
  function actionGet(kind, details, callback) {
    if (typeof details === 'function') { callback = details; details = {}; }
    const res = post('actionGet', { kind: kind });
    return settle(res, callback, (result) => result);
  }
  const action = {
    setBadgeText(details, callback) {
      return actionCall('badgeText', details, callback);
    },
    getBadgeText(details, callback) {
      return actionGet('badgeText', details, callback)
        .then((value) => value == null ? '' : value);
    },
    setBadgeBackgroundColor(details, callback) {
      return actionCall('badgeBackgroundColor', details, callback);
    },
    getBadgeBackgroundColor(details, callback) {
      return actionGet('badgeBackgroundColor', details, callback)
        .then((value) => value == null ? [0, 0, 0, 0] : value);
    },
    setBadgeTextColor(details, callback) {
      return actionCall('badgeTextColor', details, callback);
    },
    getBadgeTextColor(details, callback) {
      return actionGet('badgeTextColor', details, callback)
        .then((value) => value == null ? [255, 255, 255, 255] : value);
    },
    setTitle(details, callback) {
      return actionCall('title', details, callback);
    },
    getTitle(details, callback) {
      return actionGet('title', details, callback)
        .then((value) => value == null
          ? (EXT.defaultTitle || EXT.name || '') : value);
    },
    setIcon(details, callback) {
      const value = {};
      if (details && typeof details.path === 'string') {
        value.path = details.path;
      } else if (details && details.path &&
                 typeof details.path === 'object') {
        value.path = details.path;
      }
      // ImageData icons cannot cross the native bridge; a path icon is
      // stored, ImageData is accepted and ignored (panel keeps the
      // manifest icon).
      return actionCall('icon', value, callback);
    },
    setPopup(details, callback) {
      return actionCall('popup', details, callback);
    },
    getPopup(details, callback) {
      return actionGet('popup', details, callback)
        .then((value) => value == null ? (EXT.popupPath || '') : value);
    },
    enable(tabId, callback) {
      if (typeof tabId === 'function') callback = tabId;
      return actionCall('enabled', { enabled: true }, callback);
    },
    disable(tabId, callback) {
      if (typeof tabId === 'function') callback = tabId;
      return actionCall('enabled', { enabled: false }, callback);
    },
    isEnabled(tabId, callback) {
      if (typeof tabId === 'function') callback = tabId;
      return actionGet('enabled', {}, callback)
        .then((value) => value !== false);
    },
    openPopup(options, callback) {
      if (typeof options === 'function') callback = options;
      return failApi(
        'chrome.action.openPopup is not supported in Multi Muse', callback);
    },
    getUserSettings(callback) {
      return finish({ isOnToolbar: true }, callback);
    },
    onUserSettingsChanged: makeEvent(),
    onClicked: actionClickedEvent,
  };
  const alarms = {
    create(name, alarmInfo, callback) {
      if (typeof name === 'object') {
        callback = alarmInfo; alarmInfo = name; name = '';
      }
      if (typeof alarmInfo === 'function') {
        callback = alarmInfo; alarmInfo = {};
      }
      const res = post('alarmsCreate', {
        name: name || '', alarmInfo: alarmInfo || {},
      });
      return settle(res, callback, () => undefined);
    },
    get(name, callback) {
      if (typeof name === 'function') { callback = name; name = ''; }
      const res = post('alarmsGet', { name: name || '' });
      return settle(res, callback, (result) => result);
    },
    getAll(callback) {
      const res = post('alarmsGetAll', {});
      return settle(res, callback, (result) => result || []);
    },
    clear(name, callback) {
      if (typeof name === 'function') { callback = name; name = ''; }
      const res = post('alarmsClear', { name: name || '' });
      return settle(res, callback, (result) => !!result);
    },
    clearAll(callback) {
      const res = post('alarmsClearAll', {});
      return settle(res, callback, (result) => !!result);
    },
    onAlarm: alarmEvent,
  };

  // ---- runtime -------------------------------------------------------------
  const runtime = {
    id: runtimeId,
    get lastError() { return runtimeObj.lastError; },
    set lastError(value) { runtimeObj.lastError = value; },
    getURL(path) {
      const clean = String(path || '').replace(/^\/+/, '');
      return 'https://maam-extension.local/' + EXT.id + '/' +
        clean.split('/').map(encodeURIComponent).join('/');
    },
    getManifest() {
      return EXT.manifest || { name: EXT.name, version: EXT.version };
    },
    sendMessage() {
      const args = Array.prototype.slice.call(arguments);
      let callback = null;
      if (typeof args[args.length - 1] === 'function') callback = args.pop();
      // (extensionId, message) form: only our own id is reachable.
      const message = args.length > 1 ? args[1] : args[0];
      return sendMessageImpl('extension', message, callback);
    },
    onMessage: messageEvent,
    onMessageExternal: makeEvent(),
    onConnect: connectEvent,
    onConnectExternal: makeEvent(),
    onInstalled: installedEvent,
    onStartup: startupEvent,
    onSuspend: makeEvent(),
    onSuspendCanceled: makeEvent(),
    onUpdateAvailable: makeEvent(),
    onBrowserUpdateAvailable: makeEvent(),
    onRestartRequired: makeEvent(),
    onUserScriptMessage: makeEvent(),
    OnInstalledReason: {
      INSTALL: 'install', UPDATE: 'update',
      CHROME_UPDATE: 'chrome_update',
      SHARED_MODULE_UPDATE: 'shared_module_update',
    },
    OnRestartRequiredReason: {
      APP_UPDATE: 'app_update', OS_UPDATE: 'os_update',
      PERIODIC: 'periodic',
    },
    PlatformOs: {
      ANDROID: 'android', CROS: 'cros', LINUX: 'linux', MAC: 'mac',
      OPENBSD: 'openbsd', WIN: 'win',
    },
    PlatformArch: {
      ARM: 'arm', ARM64: 'arm64', X86_32: 'x86-32', X86_64: 'x86-64',
    },
    RequestUpdateCheckStatus: {
      THROTTLED: 'throttled', NO_UPDATE: 'no_update',
      UPDATE_AVAILABLE: 'update_available',
    },
    ContextType: {
      TAB: 'TAB', POPUP: 'POPUP', BACKGROUND: 'BACKGROUND',
      OFFSCREEN_DOCUMENT: 'OFFSCREEN_DOCUMENT', SIDE_PANEL: 'SIDE_PANEL',
    },
    connect(extensionId, connectInfo) {
      const info = connectInfo && typeof connectInfo === 'object'
        ? connectInfo
        : extensionId && typeof extensionId === 'object'
          ? extensionId : null;
      return connectImpl('extension', (info && info.name) || '');
    },
    connectNative(application) {
      const port = makePort(
        instanceId + '-native-' + (++requestSeq),
        String(application || ''), null);
      queueMicrotask(() => port._disconnect({
        message: 'Native messaging host not found ' +
          '(not supported in Multi Muse)',
      }));
      return port;
    },
    sendNativeMessage(application, message, callback) {
      if (typeof message === 'function') callback = message;
      return failApi(
        'Native messaging host not found (not supported in Multi Muse)',
        callback);
    },
    getBackgroundPage(callback) {
      return finish(IS_BACKGROUND ? window : null, callback);
    },
    getContexts(filter, callback) {
      if (typeof filter === 'function') { callback = filter; filter = null; }
      const res = post('getContexts', {});
      return settle(res, callback, (result) => result || []);
    },
    getFrameId(target) { return 0; },
    setUninstallURL(url, callback) { return finish(undefined, callback); },
    requestUpdateCheck(callback) {
      if (typeof callback === 'function') {
        queueMicrotask(() => {
          try { callback('no_update', undefined); } catch (_) {}
        });
      }
      return Promise.resolve(['no_update', undefined]);
    },
    restart() { post('reloadExtension', {}); },
    restartAfterDelay(seconds, callback) {
      return finish(undefined, callback);
    },
    openOptionsPage(callback) {
      const res = post('openOptions', {});
      return settle(res, callback, () => undefined);
    },
    reload() { post('reloadExtension', {}); },
    getPlatformInfo(callback) {
      return finish(
        { os: 'android', arch: 'arm64', nacl_arch: 'arm64' }, callback);
    },
  };
  const messages = EXT.messages || {};
  function makeSetting(defaultValue, label) {
    return {
      get(details, callback) {
        if (typeof details === 'function') callback = details;
        return finish(
          { value: defaultValue, levelOfControl: 'not_controllable' },
          callback);
      },
      set(details, callback) {
        return failApi(
          label + ' is not controllable in Multi Muse ' +
          '(proxy/VPN and browser settings stay with the app)',
          callback);
      },
      clear(details, callback) {
        if (typeof details === 'function') callback = details;
        return failApi(
          label + ' is not controllable in Multi Muse', callback);
      },
      onChange: makeEvent(),
    };
  }
  const shim = {
    runtime: runtime,
    storage: {
      local: makeStorageArea('local'),
      sync: makeStorageArea('sync'),
      session: makeStorageArea('session'),
      managed: makeStorageArea('managed'),
      onChanged: storageChangedEvent,
      AccessLevel: {
        TRUSTED_CONTEXTS: 'TRUSTED_CONTEXTS',
        TRUSTED_AND_UNTRUSTED_CONTEXTS: 'TRUSTED_AND_UNTRUSTED_CONTEXTS',
      },
    },
    i18n: {
      getMessage(key, substitutions) {
        const template = messages[key];
        if (typeof template !== 'string') return '';
        const subs = substitutions == null ? []
          : Array.isArray(substitutions) ? substitutions : [substitutions];
        return template.replace(
          new RegExp('\\u0024\\u0024|\\u0024([1-9])', 'g'),
          (whole, index) => {
            if (whole.length === 2 && whole[1] === whole[0]) return whole[0];
            const value = subs[Number(index) - 1];
            return value == null ? '' : String(value);
          });
      },
      getUILanguage() { return navigator.language || 'id'; },
      detectLanguage(text, callback) {
        return finish({ isReliable: false, languages: [] }, callback);
      },
      getAcceptLanguages(callback) {
        const langs = navigator.languages
          ? Array.from(navigator.languages) : [navigator.language || 'id'];
        return finish(langs, callback);
      },
    },
    tabs: {
      query(queryInfo, callback) {
        if (typeof queryInfo === 'function') {
          callback = queryInfo; queryInfo = {};
        }
        return tabCall('tabsQuery', { queryInfo: queryInfo || {} }, callback,
          (result) => result || []);
      },
      getCurrent(callback) { return finish(undefined, callback); },
      get(tabId, callback) {
        return tabCall('tabsGet', { tabId: tabId }, callback);
      },
      sendMessage(tabId, message, options, callback) {
        if (typeof options === 'function') callback = options;
        return sendMessageImpl('content', message, callback);
      },
      connect(tabId, connectInfo) {
        return connectImpl(
          'content', (connectInfo && connectInfo.name) || '');
      },
      create(createProperties, callback) {
        return tabCall('tabsCreate',
          { properties: createProperties || {} }, callback);
      },
      update(tabId, updateProperties, callback) {
        if (typeof tabId === 'object') {
          callback = updateProperties;
          updateProperties = tabId;
          tabId = 1;
        }
        return tabCall('tabsUpdate', {
          tabId: tabId, properties: updateProperties || {},
        }, callback);
      },
      reload(tabId, reloadProperties, callback) {
        if (typeof tabId === 'function') callback = tabId;
        else if (typeof reloadProperties === 'function') {
          callback = reloadProperties;
        }
        return tabCall('tabsReload', { tabId: tabId }, callback,
          () => undefined);
      },
      executeScript(tabId, details, callback) {
        if (typeof tabId === 'object') {
          callback = details; details = tabId;
        }
        details = details || {};
        if (details.file) {
          return scriptingCall({
            operation: 'executeScript', files: [String(details.file)],
            args: [],
          }, callback, 'tabs');
        }
        return scriptingCall({
          operation: 'executeScript', code: String(details.code || ''),
          args: [],
        }, callback, 'tabs');
      },
      insertCSS(tabId, details, callback) {
        if (typeof tabId === 'object') {
          callback = details; details = tabId;
        }
        details = details || {};
        const css = details.code ? String(details.code) : '';
        return scriptingCall({
          operation: 'insertCSS', css: css,
          files: details.file ? [String(details.file)] : [],
          cssId: cssIdFor(css || details.file || ''),
        }, callback, 'none');
      },
      removeCSS(tabId, details, callback) {
        if (typeof tabId === 'object') {
          callback = details; details = tabId;
        }
        details = details || {};
        const css = details.code ? String(details.code) : '';
        return scriptingCall({
          operation: 'removeCSS', css: css,
          files: details.file ? [String(details.file)] : [],
          cssId: cssIdFor(css || details.file || ''),
        }, callback, 'none');
      },
      captureVisibleTab(windowId, options, callback) {
        if (typeof windowId === 'function') callback = windowId;
        else if (typeof options === 'function') callback = options;
        return failApi(
          'chrome.tabs.captureVisibleTab is not supported in Multi Muse',
          callback);
      },
      detectLanguage(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish('und', callback);
      },
      duplicate(tabId, callback) {
        return tabCall('tabsGet', { tabId: tabId }, callback);
      },
      getZoom(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish(1, callback);
      },
      setZoom(tabId, zoomFactor, callback) {
        if (typeof zoomFactor === 'function') callback = zoomFactor;
        return finish(undefined, callback);
      },
      getZoomSettings(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return finish(
          { mode: 'automatic', scope: 'per-origin', defaultZoomFactor: 1 },
          callback);
      },
      setZoomSettings(tabId, zoomSettings, callback) {
        if (typeof zoomSettings === 'function') callback = zoomSettings;
        return finish(undefined, callback);
      },
      goBack(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return scriptingCall({
          operation: 'executeScript', code: 'history.back()', args: [],
        }, callback, 'none');
      },
      goForward(tabId, callback) {
        if (typeof tabId === 'function') callback = tabId;
        return scriptingCall({
          operation: 'executeScript', code: 'history.forward()', args: [],
        }, callback, 'none');
      },
      group(options, callback) { return finish(1, callback); },
      ungroup(tabIds, callback) { return finish(undefined, callback); },
      highlight(highlightInfo, callback) {
        return tabCall('tabsQuery', {}, callback, (tabs) => ({
          id: 1, focused: true, type: 'normal', tabs: tabs || [],
        }));
      },
      move(tabIds, moveProperties, callback) {
        return tabCall('tabsGet', { tabId: 1 }, callback);
      },
      remove(tabIds, callback) {
        return failApi(
          'chrome.tabs.remove is not supported in Multi Muse ' +
          '(the account tab stays open)', callback);
      },
      discard(tabId, callback) {
        return tabCall('tabsGet', { tabId: tabId }, callback);
      },
      TAB_ID_NONE: -1,
      onCreated: makeEvent(),
      onUpdated: makeEvent(),
      onActivated: makeEvent(),
      onRemoved: makeEvent(),
      onMoved: makeEvent(),
      onAttached: makeEvent(),
      onDetached: makeEvent(),
      onReplaced: makeEvent(),
      onZoomChange: makeEvent(),
      onHighlighted: makeEvent(),
      onSelectionChanged: makeEvent(),
      onActiveChanged: makeEvent(),
    },
    scripting: {
      executeScript(injection, callback) {
        injection = injection || {};
        if (Array.isArray(injection.files) && injection.files.length > 0) {
          return scriptingCall({
            operation: 'executeScript',
            files: injection.files.map(String), args: [],
          }, callback, 'scripting');
        }
        if (typeof injection.func === 'function') {
          return scriptingCall({
            operation: 'executeScript',
            code: '(' + injection.func.toString() + ')',
            args: injection.args || [],
          }, callback, 'scripting');
        }
        return failApi(
          'chrome.scripting.executeScript needs func or files', callback);
      },
      insertCSS(injection, callback) {
        injection = injection || {};
        const css = injection.css ? String(injection.css) : '';
        return scriptingCall({
          operation: 'insertCSS', css: css,
          files: Array.isArray(injection.files)
            ? injection.files.map(String) : [],
          cssId: cssIdFor(css || (injection.files || []).join(',')),
        }, callback, 'none');
      },
      removeCSS(injection, callback) {
        injection = injection || {};
        const css = injection.css ? String(injection.css) : '';
        return scriptingCall({
          operation: 'removeCSS', css: css,
          files: Array.isArray(injection.files)
            ? injection.files.map(String) : [],
          cssId: cssIdFor(css || (injection.files || []).join(',')),
        }, callback, 'none');
      },
      registerContentScripts(scripts, callback) {
        return failApi(
          'chrome.scripting.registerContentScripts is not supported ' +
          'in Multi Muse (manifest content scripts still run)', callback);
      },
      unregisterContentScripts(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return failApi(
          'chrome.scripting.unregisterContentScripts is not supported ' +
          'in Multi Muse', callback);
      },
      getRegisteredContentScripts(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return finish([], callback);
      },
      updateContentScripts(scripts, callback) {
        return failApi(
          'chrome.scripting.updateContentScripts is not supported ' +
          'in Multi Muse', callback);
      },
      ExecutionWorld: { ISOLATED: 'ISOLATED', MAIN: 'MAIN' },
      CSSOrigin: { AUTHOR: 'AUTHOR', USER: 'USER' },
    },
    action: action,
    browserAction: action,
    pageAction: action,
    alarms: alarms,
    windows: {
      WINDOW_ID_NONE: -1,
      WINDOW_ID_CURRENT: -2,
      getCurrent(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return tabCall('tabsQuery', {}, callback, (tabs) => ({
          id: 1, focused: true, type: 'normal', state: 'normal',
          tabs: tabs || [],
        }));
      },
      get(windowId, getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return shim.windows.getCurrent(callback);
      },
      getAll(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return shim.windows.getCurrent((win) => {
          if (typeof callback === 'function') callback([win]);
        }).then((win) => [win]);
      },
      getLastFocused(getInfo, callback) {
        if (typeof getInfo === 'function') callback = getInfo;
        return shim.windows.getCurrent(callback);
      },
      update(windowId, updateInfo, callback) {
        return finish(
          { id: 1, focused: true, type: 'normal', state: 'normal' },
          callback);
      },
      remove(windowId, callback) {
        return failApi(
          'chrome.windows.remove is not supported in Multi Muse', callback);
      },
      create(createData, callback) {
        const url = createData && createData.url
          ? String(createData.url) : '';
        if (url) post('openExternal', { url: url });
        return finish({ id: 1, focused: true, type: 'normal' }, callback);
      },
      onCreated: makeEvent(),
      onFocusChanged: makeEvent(),
      onRemoved: makeEvent(),
    },
    extension: {
      getURL: runtime.getURL,
      getViews() { return [window]; },
      getBackgroundPage(callback) {
        return finish(IS_BACKGROUND ? window : null, callback);
      },
      inIncognitoContext: false,
      isAllowedIncognitoAccess(callback) { return finish(false, callback); },
      isAllowedFileSchemeAccess(callback) { return finish(false, callback); },
      sendRequest() { return runtime.sendMessage.apply(null, arguments); },
      onRequest: messageEvent,
      onRequestExternal: makeEvent(),
    },
    permissions: {
      contains(permissions, callback) { return finish(true, callback); },
      request(permissions, callback) { return finish(true, callback); },
      remove(permissions, callback) { return finish(true, callback); },
      getAll(callback) {
        const manifest = EXT.manifest || {};
        return finish({
          permissions: manifest.permissions || [],
          origins: manifest.host_permissions || [],
        }, callback);
      },
      onAdded: makeEvent(),
      onRemoved: makeEvent(),
    },
    management: {
      getSelf(callback) {
        return finish({
          id: runtimeId, name: EXT.name, version: EXT.version,
          enabled: true, type: 'extension', installType: 'development',
        }, callback);
      },
      get(id, callback) { return shim.management.getSelf(callback); },
      getAll(callback) {
        return shim.management.getSelf((self) => {
          if (typeof callback === 'function') callback([self]);
        }).then((self) => [self]);
      },
      onEnabled: makeEvent(),
      onDisabled: makeEvent(),
      onInstalled: makeEvent(),
      onUninstalled: makeEvent(),
    },
    contextMenus: {
      create(properties, callback) {
        const id = properties && properties.id
          ? properties.id : 'maam-menu-' + (++requestSeq);
        if (typeof callback === 'function') {
          queueMicrotask(() => { try { callback(); } catch (_) {} });
        }
        return id;
      },
      update(id, properties, callback) {
        return finish(undefined, callback);
      },
      remove(id, callback) { return finish(undefined, callback); },
      removeAll(callback) { return finish(undefined, callback); },
      onClicked: makeEvent(),
    },
    notifications: {
      create(id, options, callback) {
        if (typeof id === 'object') {
          callback = options; options = id; id = '';
        }
        const title = options && options.title
          ? String(options.title) : EXT.name;
        const message = options && options.message
          ? String(options.message) : '';
        const res = post('notification', {
          id: id || '', title: title, message: message,
        });
        return settle(res, callback,
          (result) => result || id || 'maam-notification');
      },
      clear(id, callback) { return finish(true, callback); },
      getAll(callback) { return finish({}, callback); },
      onClicked: makeEvent(),
      onClosed: makeEvent(),
      onButtonClicked: makeEvent(),
    },
    declarativeNetRequest: {
      getDynamicRules(callback) { return finish([], callback); },
      getSessionRules(callback) { return finish([], callback); },
      getEnabledRulesets(callback) { return finish([], callback); },
      updateDynamicRules(options, callback) {
        return failApi(
          'declarativeNetRequest rules are not enforced in Multi Muse',
          callback);
      },
      updateSessionRules(options, callback) {
        return failApi(
          'declarativeNetRequest rules are not enforced in Multi Muse',
          callback);
      },
      updateEnabledRulesets(options, callback) {
        return failApi(
          'declarativeNetRequest rules are not enforced in Multi Muse',
          callback);
      },
      isRegexSupported(options, callback) {
        return finish(
          { isSupported: false, reason: 'syntaxError' }, callback);
      },
      setExtensionActionOptions(options, callback) {
        return failApi(
          'declarativeNetRequest is not enforced in Multi Muse', callback);
      },
      onRuleMatchedDebug: makeEvent(),
    },
    webRequest: {
      onBeforeRequest: makeEvent(),
      onBeforeSendHeaders: makeEvent(),
      onSendHeaders: makeEvent(),
      onHeadersReceived: makeEvent(),
      onAuthRequired: makeEvent(),
      onResponseStarted: makeEvent(),
      onBeforeRedirect: makeEvent(),
      onCompleted: makeEvent(),
      onErrorOccurred: makeEvent(),
      handlerBehaviorChanged(callback) {
        return finish(undefined, callback);
      },
    },
    cookies: {
      get(details, callback) {
        return failApi(
          'chrome.cookies is not supported in Multi Muse', callback);
      },
      getAll(details, callback) {
        return failApi(
          'chrome.cookies is not supported in Multi Muse', callback);
      },
      set(details, callback) {
        return failApi(
          'chrome.cookies is not supported in Multi Muse', callback);
      },
      remove(details, callback) {
        return failApi(
          'chrome.cookies is not supported in Multi Muse', callback);
      },
      getAllCookieStores(callback) { return finish([], callback); },
      onChanged: makeEvent(),
    },
    identity: {
      getAuthToken(details, callback) {
        if (typeof details === 'function') callback = details;
        return failApi(
          'chrome.identity is not supported in Multi Muse', callback);
      },
      getProfileUserInfo(callback) {
        return finish({ email: '', id: '' }, callback);
      },
      launchWebAuthFlow(details, callback) {
        return failApi(
          'chrome.identity.launchWebAuthFlow is not supported ' +
          'in Multi Muse', callback);
      },
      onSignInChanged: makeEvent(),
    },
    // Proxy/VPN popups read chrome.proxy.settings before rendering.
    // Honest values: nothing here controls the real proxy, and set()
    // fails instead of pretending the VPN connected.
    proxy: {
      settings: makeSetting({ mode: 'direct' }, 'chrome.proxy.settings'),
      onProxyError: makeEvent(),
    },
    privacy: {
      network: {
        networkPredictionEnabled: makeSetting(
          true, 'chrome.privacy.network.networkPredictionEnabled'),
        webRTCIPHandlingPolicy: makeSetting(
          'default', 'chrome.privacy.network.webRTCIPHandlingPolicy'),
        webRTCMultipleRoutesEnabled: makeSetting(
          true, 'chrome.privacy.network.webRTCMultipleRoutesEnabled'),
        webRTCNonProxiedUdpEnabled: makeSetting(
          true, 'chrome.privacy.network.webRTCNonProxiedUdpEnabled'),
      },
      services: {
        alternateErrorPagesEnabled: makeSetting(
          true, 'chrome.privacy.services.alternateErrorPagesEnabled'),
        autofillAddressEnabled: makeSetting(
          true, 'chrome.privacy.services.autofillAddressEnabled'),
        autofillCreditCardEnabled: makeSetting(
          true, 'chrome.privacy.services.autofillCreditCardEnabled'),
        passwordSavingEnabled: makeSetting(
          true, 'chrome.privacy.services.passwordSavingEnabled'),
        safeBrowsingEnabled: makeSetting(
          true, 'chrome.privacy.services.safeBrowsingEnabled'),
        safeBrowsingExtendedReportingEnabled: makeSetting(
          false, 'chrome.privacy.services.safeBrowsingExtendedReportingEnabled'),
        searchSuggestEnabled: makeSetting(
          true, 'chrome.privacy.services.searchSuggestEnabled'),
        spellingServiceEnabled: makeSetting(
          true, 'chrome.privacy.services.spellingServiceEnabled'),
        translationServiceEnabled: makeSetting(
          true, 'chrome.privacy.services.translationServiceEnabled'),
      },
      websites: {
        thirdPartyCookiesAllowed: makeSetting(
          true, 'chrome.privacy.websites.thirdPartyCookiesAllowed'),
        hyperlinkAuditingEnabled: makeSetting(
          true, 'chrome.privacy.websites.hyperlinkAuditingEnabled'),
        referrersEnabled: makeSetting(
          true, 'chrome.privacy.websites.referrersEnabled'),
        protectedContentEnabled: makeSetting(
          true, 'chrome.privacy.websites.protectedContentEnabled'),
        doNotTrackEnabled: makeSetting(
          false, 'chrome.privacy.websites.doNotTrackEnabled'),
        topicsEnabled: makeSetting(
          false, 'chrome.privacy.websites.topicsEnabled'),
        fledgeEnabled: makeSetting(
          false, 'chrome.privacy.websites.fledgeEnabled'),
        adMeasurementEnabled: makeSetting(
          false, 'chrome.privacy.websites.adMeasurementEnabled'),
      },
    },
    webNavigation: {
      getFrame(details, callback) { return finish(null, callback); },
      getAllFrames(details, callback) {
        return tabCall('tabsQuery', {}, callback, (tabs) => [{
          frameId: 0, parentFrameId: -1,
          url: tabs && tabs[0] ? tabs[0].url || '' : '',
        }]);
      },
      onBeforeNavigate: makeEvent(),
      onCommitted: makeEvent(),
      onDOMContentLoaded: makeEvent(),
      onCompleted: makeEvent(),
      onErrorOccurred: makeEvent(),
      onCreatedNavigationTarget: makeEvent(),
      onReferenceFragmentUpdated: makeEvent(),
      onTabReplaced: makeEvent(),
      onHistoryStateUpdated: makeEvent(),
    },
    downloads: {
      download(options, callback) {
        const url = options && options.url ? String(options.url) : '';
        if (url) post('openExternal', { url: url });
        return finish(1, callback);
      },
      search(query, callback) { return finish([], callback); },
      pause(downloadId, callback) { return finish(undefined, callback); },
      resume(downloadId, callback) { return finish(undefined, callback); },
      cancel(downloadId, callback) { return finish(undefined, callback); },
      erase(query, callback) { return finish([], callback); },
      onCreated: makeEvent(),
      onChanged: makeEvent(),
      onDeterminingFilename: makeEvent(),
    },
    history: {
      search(query, callback) { return finish([], callback); },
      getVisits(details, callback) { return finish([], callback); },
      addUrl(details, callback) {
        return failApi(
          'chrome.history is not supported in Multi Muse', callback);
      },
      deleteUrl(details, callback) {
        return failApi(
          'chrome.history is not supported in Multi Muse', callback);
      },
      deleteRange(range, callback) {
        return failApi(
          'chrome.history is not supported in Multi Muse', callback);
      },
      deleteAll(callback) {
        return failApi(
          'chrome.history is not supported in Multi Muse', callback);
      },
      onVisited: makeEvent(),
      onVisitRemoved: makeEvent(),
    },
    bookmarks: {
      getTree(callback) { return finish([], callback); },
      getChildren(id, callback) { return finish([], callback); },
      search(query, callback) { return finish([], callback); },
      getRecent(numberOfItems, callback) { return finish([], callback); },
      onCreated: makeEvent(),
      onRemoved: makeEvent(),
      onChanged: makeEvent(),
      onMoved: makeEvent(),
    },
    topSites: { get(callback) { return finish([], callback); } },
    sessions: {
      getRecentlyClosed(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return finish([], callback);
      },
      getDevices(filter, callback) {
        if (typeof filter === 'function') callback = filter;
        return finish([], callback);
      },
      onChanged: makeEvent(),
    },
    idle: {
      queryState(detectionIntervalInSeconds, callback) {
        return finish('active', callback);
      },
      setDetectionInterval(intervalInSeconds) {},
      onStateChanged: makeEvent(),
    },
    power: {
      requestKeepAwake(level) {},
      releaseKeepAwake() {},
    },
    offscreen: {
      createDocument(options, callback) {
        return failApi(
          'chrome.offscreen is not supported in Multi Muse', callback);
      },
      closeDocument(callback) { return finish(undefined, callback); },
      hasDocument(callback) { return finish(false, callback); },
      Reason: {
        TESTING: 'TESTING', AUDIO_PLAYBACK: 'AUDIO_PLAYBACK',
        DOM_PARSER: 'DOM_PARSER', BLOBS: 'BLOBS',
      },
    },
    sidePanel: {
      setOptions(options, callback) {
        return failApi(
          'chrome.sidePanel is not supported in Multi Muse', callback);
      },
      getOptions(options, callback) { return finish({}, callback); },
      setPanelBehavior(behavior, callback) {
        return finish(undefined, callback);
      },
      getPanelBehavior(callback) {
        return finish({ openPanelOnActionClick: false }, callback);
      },
      open(options, callback) {
        return failApi(
          'chrome.sidePanel is not supported in Multi Muse', callback);
      },
    },
    devtools: null,
  };
  window.chrome = shim;
  window.browser = shim;

  // ---- Background host extras (service-worker shaped globals) ------------
  if (IS_BACKGROUND) {
    try { window.self = window; } catch (_) {}
    window.skipWaiting = () => Promise.resolve();
    window.clients = {
      claim: () => Promise.resolve(),
      matchAll: () => Promise.resolve([]),
      get: () => Promise.resolve(undefined),
      openWindow: (url) => {
        post('openExternal', { url: String(url || '') });
        return Promise.resolve(null);
      },
    };
    window.registration = {
      scope: 'https://maam-extension.local/' + EXT.id + '/',
      showNotification: () => Promise.reject(new Error(
        'Service worker notifications are not supported in Multi Muse')),
      getNotifications: () => Promise.resolve([]),
      update: () => Promise.resolve(),
      unregister: () => Promise.resolve(false),
    };
    // Synchronous importScripts: fetch each file from the extension
    // host with a sync XHR (served by the native intercept), then run
    // it as an inline script so top-level let/const share the global
    // lexical scope exactly like a real worker's importScripts.
    window.importScripts = function () {
      for (const arg of arguments) {
        const abs = new URL(String(arg), location.href).href;
        if (!NativeXHR) throw new Error('importScripts is unavailable');
        const xhr = new NativeXHR();
        xhr.open('GET', abs, false);
        xhr.send();
        if (xhr.status !== 200) {
          throw new Error(
            'Failed to load importScripts file: ' + abs +
            ' (status ' + xhr.status + ')');
        }
        const script = document.createElement('script');
        script.textContent = xhr.responseText +
          '\n//# sourceURL=' + abs;
        (document.head || document.documentElement).appendChild(script);
        script.remove();
      }
    };
    window.addEventListener('error', (event) => {
      post('contextError', {
        message: String(
          (event && event.message) || 'Background script error'),
      });
    });
    window.addEventListener('unhandledrejection', (event) => {
      const reason = event && event.reason;
      post('contextError', {
        message: String((reason && reason.message) || reason ||
          'Unhandled rejection in background'),
      });
    });
  }

  const originalClose = typeof window.close === 'function'
    ? window.close.bind(window) : null;
  window.close = () => {
    if (IS_POPUP) post('closePopup', {});
    else if (originalClose) originalClose();
  };

  // Popup sizing, browser-style: Chrome grows the popup window to the
  // page (max 800x600). Here the native window is anchored top-end at
  // min(360dp, screen-24dp); report content height so it can hug the
  // page, and zoom a fixed-width body (e.g. 400px design on a 336dp
  // window) down to fit instead of clipping its right edge.
  if (IS_POPUP && typeof document !== 'undefined') {
    let appliedZoom = 1;
    let naturalWidth = 0;
    let scheduled = false;
    const reportSize = () => {
      scheduled = false;
      try {
        const body = document.body;
        const rootEl = document.documentElement;
        if (!body || !rootEl) return;
        const measured = Math.max(
          rootEl.scrollWidth || 0, body.scrollWidth || 0);
        naturalWidth = Math.max(naturalWidth, measured / appliedZoom);
        const available = window.innerWidth || naturalWidth;
        let zoom = 1;
        if (naturalWidth > available + 1 && available > 0) {
          zoom = Math.max(0.65, available / naturalWidth);
        }
        if (Math.abs(zoom - appliedZoom) > 0.01) {
          appliedZoom = zoom;
          body.style.zoom = zoom === 1 ? '' : String(zoom);
        }
        const rectHeight = body.getBoundingClientRect
          ? body.getBoundingClientRect().height : 0;
        const height = Math.ceil(Math.max(
          rectHeight,
          Math.max(rootEl.scrollHeight || 0, body.scrollHeight || 0) *
            appliedZoom,
        ));
        if (height > 0) post('reportContentHeight', { cssPx: height });
      } catch (_) {}
    };
    const schedule = () => {
      if (scheduled) return;
      scheduled = true;
      if (typeof requestAnimationFrame === 'function') {
        requestAnimationFrame(reportSize);
      } else {
        setTimeout(reportSize, 50);
      }
    };
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', schedule);
    }
    window.addEventListener('load', schedule);
    window.addEventListener('resize', schedule);
    if (typeof ResizeObserver === 'function') {
      const observer = new ResizeObserver(schedule);
      const observe = () => {
        if (document.body) observer.observe(document.body);
        if (document.documentElement) {
          observer.observe(document.documentElement);
        }
      };
      if (document.body) observe();
      else document.addEventListener('DOMContentLoaded', observe);
    }
    for (const delay of [100, 400, 1000, 2500]) setTimeout(schedule, delay);
    schedule();
  }
})();
"""
