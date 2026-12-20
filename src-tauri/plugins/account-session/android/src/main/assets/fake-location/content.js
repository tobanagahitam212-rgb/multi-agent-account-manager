// Applies the account profile (geolocation + timezone + language) in
// the page world. Primary path: inject the exact init script the
// WebView browser uses, so both engines behave identically. If the
// page CSP blocks inline script injection, fall back to Firefox
// exportFunction overrides for geolocation/language/Date so the
// profile still applies (best-effort, each piece guarded).
(() => {
  let lastAppliedAt = 0;

  function injectScript(script) {
    if (!script) return false;
    try {
      const el = document.createElement("script");
      el.textContent = script;
      (document.documentElement || document.head || document.body)
        .appendChild(el);
      el.remove();
      // The init script stamps window.__maamFakeLocation in the page
      // world; absence means CSP (or similar) blocked execution.
      return Boolean(window.wrappedJSObject.__maamFakeLocation);
    } catch (e) {
      return false;
    }
  }

  function applyFallback(cfg) {
    if (!cfg) return;
    const page = window.wrappedJSObject;
    try {
      if (cfg.enabled && page.navigator && page.navigator.geolocation) {
        const makePosition = () => cloneInto({
          coords: {
            latitude: cfg.latitude,
            longitude: cfg.longitude,
            accuracy: cfg.accuracy || 25,
            altitude: null,
            altitudeAccuracy: null,
            heading: null,
            speed: null,
          },
          timestamp: Date.now(),
        }, page);
        const geo = page.navigator.geolocation;
        exportFunction(function (success) {
          if (typeof success === "function") {
            setTimeout(() => { try { success(makePosition()); } catch (e) {} }, 0);
          }
        }, geo, { defineAs: "getCurrentPosition" });
        exportFunction(function (success) {
          if (typeof success === "function") {
            setTimeout(() => { try { success(makePosition()); } catch (e) {} }, 0);
            const timer = setInterval(() => {
              try { success(makePosition()); } catch (e) { clearInterval(timer); }
            }, 5000);
            return timer;
          }
          return 0;
        }, geo, { defineAs: "watchPosition" });
        exportFunction(function (id) { clearInterval(id); }, geo,
          { defineAs: "clearWatch" });
      }
    } catch (e) { /* geolocation fallback is best-effort */ }
    try {
      if (cfg.locale && page.navigator) {
        const locale = cfg.locale;
        Object.defineProperty(page.navigator, "language", {
          configurable: true,
          get: exportFunction(() => locale, page),
        });
        const languages = cloneInto(
          [locale, locale.split("-")[0]].filter((v, i, a) => a.indexOf(v) === i),
          page
        );
        Object.defineProperty(page.navigator, "languages", {
          configurable: true,
          get: exportFunction(() => languages, page),
        });
      }
    } catch (e) { /* language fallback is best-effort */ }
    try {
      if (cfg.timezone && page.Date && page.Date.prototype) {
        const tz = cfg.timezone;
        const locale = cfg.locale || undefined;
        const origToLocaleString = page.Date.prototype.toLocaleString;
        exportFunction(function (locales, options) {
          const opts = Object.assign({}, options || {});
          if (opts.timeZone === undefined) opts.timeZone = tz;
          return origToLocaleString.call(
            this, locales === undefined || locales === null ? locale : locales,
            cloneInto(opts, page));
        }, page.Date.prototype, { defineAs: "toLocaleString" });
        const origOffset = page.Date.prototype.getTimezoneOffset;
        exportFunction(function () {
          try {
            const parts = new page.Intl.DateTimeFormat("en-US", {
              timeZone: tz, year: "numeric", month: "2-digit",
              day: "2-digit", hour: "2-digit", minute: "2-digit",
              second: "2-digit", hourCycle: "h23",
            }).formatToParts(this);
            let y = 1970, mo = 1, d = 1, h = 0, mi = 0, s = 0;
            for (const p of parts) {
              if (p.type === "year") y = Number(p.value);
              else if (p.type === "month") mo = Number(p.value);
              else if (p.type === "day") d = Number(p.value);
              else if (p.type === "hour") h = Number(p.value) % 24;
              else if (p.type === "minute") mi = Number(p.value);
              else if (p.type === "second") s = Number(p.value);
            }
            const wallUtc = Date.UTC(y, mo - 1, d, h, mi, s);
            const realSec = Math.floor(this.getTime() / 1000) * 1000;
            return Math.round((realSec - wallUtc) / 60000);
          } catch (e) {
            return origOffset.call(this);
          }
        }, page.Date.prototype, { defineAs: "getTimezoneOffset" });
      }
    } catch (e) { /* timezone fallback is best-effort */ }
  }

  function apply(profile) {
    if (!profile) return;
    lastAppliedAt = profile.updatedAt || Date.now();
    const injected = injectScript(profile.script);
    if (!injected) applyFallback(profile.config);
  }

  try {
    browser.storage.local.get("maamFakeLocationProfile").then((data) => {
      apply(data && data.maamFakeLocationProfile);
    }).catch(() => {});
    browser.storage.onChanged.addListener((changes, area) => {
      if (area !== "local" || !changes.maamFakeLocationProfile) return;
      const next = changes.maamFakeLocationProfile.newValue;
      if (next && (next.updatedAt || 0) !== lastAppliedAt) apply(next);
    });
  } catch (e) { /* storage unavailable: profile simply not applied */ }
})();
