//! Fake location profile: overrides `navigator.geolocation` and the
//! browser timezone (`Intl.DateTimeFormat` + `Date` offset) inside
//! account webviews so websites in the in-app browser read one
//! consistent city/country. This does not change the Android system
//! GPS or system timezone, and IP-based location still follows the
//! proxy/VPN route the user picks.

use crate::storage::FakeLocationSettings;

/// JS that installs (enabled) or removes (disabled) the geolocation +
/// timezone override. Safe to evaluate repeatedly and on every
/// navigation: originals are captured once and restored on toggle OFF.
/// When an account timezone override ran first, "original" is that
/// wrapper, so disabling fake location falls back to the account
/// timezone instead of the system one.
pub fn build_fake_location_js(settings: &FakeLocationSettings) -> String {
  let lat = settings.latitude_e6 as f64 / 1_000_000.0;
  let lng = settings.longitude_e6 as f64 / 1_000_000.0;
  let tz_json = serde_json::to_string(&settings.timezone)
    .unwrap_or_else(|_| "\"America/Toronto\"".to_string());
  let locale = if settings.locale.trim().is_empty() {
    crate::storage::locale_for_fake_location(&settings.label, &settings.timezone).to_string()
  } else {
    settings.locale.trim().to_string()
  };
  let locale_json = serde_json::to_string(&locale).unwrap_or_else(|_| "\"en-US\"".to_string());
  format!(
    r#"(() => {{
  try {{
    const cfg = {{ enabled: {enabled}, latitude: {lat}, longitude: {lng}, accuracy: {accuracy}, timezone: {tz_json}, locale: {locale_json} }};
    window.__maamFakeLocation = cfg;

    // ---- timezone override (reversible) ----
    const NativeDTF = window.Intl && window.Intl.DateTimeFormat;
    if (NativeDTF && !window.__maamFakeLocationTzOriginal) {{
      window.__maamFakeLocationTzOriginal = {{
        DateTimeFormat: NativeDTF,
        getTimezoneOffset: Date.prototype.getTimezoneOffset,
        toLocaleString: Date.prototype.toLocaleString,
        toLocaleDateString: Date.prototype.toLocaleDateString,
        toLocaleTimeString: Date.prototype.toLocaleTimeString,
      }};
    }}
    const tzOrig = window.__maamFakeLocationTzOriginal;
    if (tzOrig) {{
      if (!cfg.enabled || !cfg.timezone) {{
        window.__maamFakeLocationTzInstalled = false;
        try {{ Object.defineProperty(window.Intl, 'DateTimeFormat', {{ configurable: true, writable: true, value: tzOrig.DateTimeFormat }}); }} catch (_) {{}}
        Date.prototype.getTimezoneOffset = tzOrig.getTimezoneOffset;
        Date.prototype.toLocaleString = tzOrig.toLocaleString;
        Date.prototype.toLocaleDateString = tzOrig.toLocaleDateString;
        Date.prototype.toLocaleTimeString = tzOrig.toLocaleTimeString;
      }} else if (!window.__maamFakeLocationTzInstalled) {{
        window.__maamFakeLocationTzInstalled = true;
        const OrigDTF = tzOrig.DateTimeFormat;
        const withTz = (options) => {{
          const tz = window.__maamFakeLocation && window.__maamFakeLocation.timezone;
          if (!tz) return options;
          if (!options || typeof options !== 'object') return {{ timeZone: tz }};
          if (options.timeZone === undefined) return Object.assign({{}}, options, {{ timeZone: tz }});
          return options;
        }};
        const WrappedDTF = function DateTimeFormat(locales, options) {{
          const nextOpts = withTz(options);
          const loc = window.__maamFakeLocation && window.__maamFakeLocation.locale;
          const useLocales = (locales === undefined || locales === null || (Array.isArray(locales) && locales.length === 0)) && loc ? loc : locales;
          if (new.target) return new OrigDTF(useLocales, nextOpts);
          return OrigDTF(useLocales, nextOpts);
        }};
        WrappedDTF.prototype = OrigDTF.prototype;
        if (OrigDTF.supportedLocalesOf) WrappedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
        try {{ Object.defineProperty(window.Intl, 'DateTimeFormat', {{ configurable: true, writable: true, value: WrappedDTF }}); }} catch (_) {{}}
        const offsetMinutesWest = (ms) => {{
          const tz = window.__maamFakeLocation && window.__maamFakeLocation.timezone;
          if (!tz || !Number.isFinite(ms)) return tzOrig.getTimezoneOffset.call(new Date(ms));
          try {{
            const parts = new OrigDTF('en-US', {{
              timeZone: tz, year: 'numeric', month: '2-digit', day: '2-digit',
              hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
            }}).formatToParts(new Date(ms));
            let y = 1970, mo = 1, d = 1, h = 0, mi = 0, s = 0;
            for (const p of parts) {{
              if (p.type === 'year') y = Number(p.value);
              else if (p.type === 'month') mo = Number(p.value);
              else if (p.type === 'day') d = Number(p.value);
              else if (p.type === 'hour') h = Number(p.value) % 24;
              else if (p.type === 'minute') mi = Number(p.value);
              else if (p.type === 'second') s = Number(p.value);
            }}
            const wallUtc = Date.UTC(y, mo - 1, d, h, mi, s);
            const realSec = Math.floor(ms / 1000) * 1000;
            return Math.round((realSec - wallUtc) / 60000);
          }} catch (_) {{
            return tzOrig.getTimezoneOffset.call(new Date(ms));
          }}
        }};
        Date.prototype.getTimezoneOffset = function () {{ return offsetMinutesWest(this.getTime()); }};
        const wrapLocale = (origFn) => function (locales, options) {{
          const loc = window.__maamFakeLocation && window.__maamFakeLocation.locale;
          const useLocales = (locales === undefined || locales === null || (Array.isArray(locales) && locales.length === 0)) && loc ? loc : locales;
          return origFn.call(this, useLocales, withTz(options));
        }};
        Date.prototype.toLocaleString = wrapLocale(tzOrig.toLocaleString);
        Date.prototype.toLocaleDateString = wrapLocale(tzOrig.toLocaleDateString);
        Date.prototype.toLocaleTimeString = wrapLocale(tzOrig.toLocaleTimeString);
      }}
    }}

    // ---- language / Intl locale override (reversible) ----
    if (!window.__maamFakeLocationLangOriginal) {{
      const langDesc = Object.getOwnPropertyDescriptor(Navigator.prototype, 'language');
      const langsDesc = Object.getOwnPropertyDescriptor(Navigator.prototype, 'languages');
      window.__maamFakeLocationLangOriginal = {{
        language: navigator.language,
        languages: navigator.languages ? Array.from(navigator.languages) : [navigator.language],
        langDesc, langsDesc,
        intl: {{}},
      }};
      for (const name of ['NumberFormat', 'Collator', 'PluralRules', 'RelativeTimeFormat', 'ListFormat', 'DisplayNames', 'Segmenter']) {{
        if (window.Intl && window.Intl[name]) window.__maamFakeLocationLangOriginal.intl[name] = window.Intl[name];
      }}
    }}
    const langOrig = window.__maamFakeLocationLangOriginal;
    const restoreLanguage = () => {{
      try {{
        if (langOrig.langDesc) Object.defineProperty(Navigator.prototype, 'language', langOrig.langDesc);
        if (langOrig.langsDesc) Object.defineProperty(Navigator.prototype, 'languages', langOrig.langsDesc);
      }} catch (_) {{}}
      for (const name of Object.keys(langOrig.intl)) {{
        try {{ Object.defineProperty(window.Intl, name, {{ configurable: true, writable: true, value: langOrig.intl[name] }}); }} catch (_) {{}}
      }}
      window.__maamFakeLocationLangInstalled = false;
    }};
    if (!cfg.enabled || !cfg.locale) {{
      restoreLanguage();
    }} else {{
      const languages = [cfg.locale];
      const base = cfg.locale.split('-')[0];
      if (base && base !== cfg.locale) languages.push(base);
      try {{
        Object.defineProperty(Navigator.prototype, 'language', {{ configurable: true, get() {{ return (window.__maamFakeLocation && window.__maamFakeLocation.locale) || langOrig.language; }} }});
        Object.defineProperty(Navigator.prototype, 'languages', {{ configurable: true, get() {{ const loc = window.__maamFakeLocation && window.__maamFakeLocation.locale; return loc ? [loc, loc.split('-')[0]].filter((v, i, a) => a.indexOf(v) === i) : langOrig.languages; }} }});
      }} catch (_) {{}}
      if (!window.__maamFakeLocationLangInstalled) {{
        window.__maamFakeLocationLangInstalled = true;
        for (const name of Object.keys(langOrig.intl)) {{
          const Orig = langOrig.intl[name];
          const Wrapped = function (locales, options) {{
            const loc = (window.__maamFakeLocation && window.__maamFakeLocation.locale) || locales;
            const useLocales = locales === undefined || locales === null || (Array.isArray(locales) && locales.length === 0) ? loc : locales;
            if (new.target) return new Orig(useLocales, options);
            return Orig(useLocales, options);
          }};
          Wrapped.prototype = Orig.prototype;
          if (Orig.supportedLocalesOf) Wrapped.supportedLocalesOf = Orig.supportedLocalesOf.bind(Orig);
          try {{ Object.defineProperty(window.Intl, name, {{ configurable: true, writable: true, value: Wrapped }}); }} catch (_) {{}}
        }}
      }}
    }}

    // ---- geolocation override ----
    const geo = navigator.geolocation;
    if (!geo) return;
    if (!window.__maamFakeLocationOriginal) {{
      window.__maamFakeLocationOriginal = {{
        getCurrentPosition: geo.getCurrentPosition.bind(geo),
        watchPosition: geo.watchPosition.bind(geo),
        clearWatch: geo.clearWatch.bind(geo),
      }};
      if (navigator.permissions && navigator.permissions.query) {{
        window.__maamFakeLocationOriginal.query = navigator.permissions.query.bind(navigator.permissions);
      }}
    }}
    const orig = window.__maamFakeLocationOriginal;
    if (!cfg.enabled) {{
      const stale = window.__maamFakeLocationWatchers;
      if (stale) {{ stale.forEach((timer) => clearInterval(timer)); stale.clear(); }}
      geo.getCurrentPosition = orig.getCurrentPosition;
      geo.watchPosition = orig.watchPosition;
      geo.clearWatch = orig.clearWatch;
      if (orig.query) navigator.permissions.query = orig.query;
      return;
    }}
    // Always read the LATEST config: watchers registered under an old
    // point must follow re-applies (joystick/Terapkan) instead of
    // reporting the stale closure coordinates forever.
    const makePosition = () => {{
      const cur = window.__maamFakeLocation || cfg;
      return {{
      coords: {{
        latitude: cur.latitude,
        longitude: cur.longitude,
        accuracy: cur.accuracy,
        altitude: null,
        altitudeAccuracy: null,
        heading: null,
        speed: null,
      }},
      timestamp: Date.now(),
      }};
    }};
    geo.getCurrentPosition = (success, _error, _options) => {{
      if (typeof success === 'function') setTimeout(() => success(makePosition()), 0);
    }};
    const watchers = window.__maamFakeLocationWatchers || (window.__maamFakeLocationWatchers = new Map());
    geo.watchPosition = (success, _error, _options) => {{
      const id = (window.__maamFakeLocationNextWatchId = (window.__maamFakeLocationNextWatchId || 0) + 1);
      if (typeof success === 'function') {{
        setTimeout(() => success(makePosition()), 0);
        watchers.set(id, setInterval(() => success(makePosition()), 5000));
      }}
      return id;
    }};
    geo.clearWatch = (id) => {{
      if (watchers.has(id)) {{ clearInterval(watchers.get(id)); watchers.delete(id); }}
      else orig.clearWatch(id);
    }};
    if (orig.query) {{
      navigator.permissions.query = (descriptor) => {{
        if (descriptor && descriptor.name === 'geolocation') {{
          return Promise.resolve({{ state: 'granted', onchange: null, addEventListener() {{}}, removeEventListener() {{}}, dispatchEvent() {{ return false; }} }});
        }}
        return orig.query(descriptor);
      }};
    }}
  }} catch (_) {{}}
}})();"#,
    enabled = if settings.enabled { "true" } else { "false" },
    lat = lat,
    lng = lng,
    accuracy = settings.accuracy_m,
    tz_json = tz_json,
    locale_json = locale_json,
  )
}

/// Mean Earth radius, metres. Kept identical to MockLocationManager.kt
/// so the webview position and the Android mock position can advance
/// with the same movement math once speed/bearing settings exist.
#[allow(dead_code)]
pub const EARTH_RADIUS_M: f64 = 6_371_008.8;

/// Normalize a bearing to [0, 360) degrees clockwise from north.
#[allow(dead_code)]
pub fn normalize_bearing_deg(bearing_deg: f64) -> f64 {
  ((bearing_deg % 360.0) + 360.0) % 360.0
}

/// Normalize a longitude to [-180, 180), crossing the antimeridian.
#[allow(dead_code)]
pub fn normalize_longitude_deg(longitude_deg: f64) -> f64 {
  ((longitude_deg + 540.0) % 360.0) - 180.0
}

/// Great-circle destination from (`latitude_deg`, `longitude_deg`)
/// travelling `distance_m` metres (may be negative) along
/// `bearing_deg`. Spherical Earth; same formula as
/// `MockLocationManager.destinationPoint` in Kotlin. Handles the
/// antimeridian and pole crossings. Not wired to settings yet:
/// `FakeLocationSettings` (storage.rs) has no speed/bearing fields, so
/// the webview override above still reports a static position with
/// null heading/speed until the coordinator adds those fields.
#[allow(dead_code)]
pub fn destination_point(
  latitude_deg: f64,
  longitude_deg: f64,
  distance_m: f64,
  bearing_deg: f64,
) -> (f64, f64) {
  let angular = distance_m / EARTH_RADIUS_M;
  let bearing = normalize_bearing_deg(bearing_deg).to_radians();
  let phi1 = latitude_deg.clamp(-90.0, 90.0).to_radians();
  let lambda1 = normalize_longitude_deg(longitude_deg).to_radians();
  let sin_phi2 = phi1.sin() * angular.cos() + phi1.cos() * angular.sin() * bearing.cos();
  let phi2 = sin_phi2.clamp(-1.0, 1.0).asin();
  let lambda2 = lambda1
    + (bearing.sin() * angular.sin() * phi1.cos())
      .atan2(angular.cos() - phi1.sin() * phi2.sin());
  (
    phi2.to_degrees().clamp(-90.0, 90.0),
    normalize_longitude_deg(lambda2.to_degrees()),
  )
}

#[cfg(test)]
mod tests {
  use super::*;

  fn haversine_m(lat1: f64, lng1: f64, lat2: f64, lng2: f64) -> f64 {
    let d_phi = (lat2 - lat1).to_radians();
    let d_lambda = (lng2 - lng1).to_radians();
    let a = (d_phi / 2.0).sin().powi(2)
      + lat1.to_radians().cos() * lat2.to_radians().cos() * (d_lambda / 2.0).sin().powi(2);
    2.0 * EARTH_RADIUS_M * a.sqrt().asin()
  }

  #[test]
  fn east_one_degree_at_equator() {
    let one_degree_m = EARTH_RADIUS_M * std::f64::consts::PI / 180.0;
    let (lat, lng) = destination_point(0.0, 0.0, one_degree_m, 90.0);
    assert!(lat.abs() < 1e-9, "lat={lat}");
    assert!((lng - 1.0).abs() < 1e-9, "lng={lng}");
  }

  #[test]
  fn walking_north_from_toronto() {
    // 1.4 m/s for 60 s = 84 m due north: latitude grows, longitude fixed.
    let (lat, lng) = destination_point(43.65, -79.38, 84.0, 0.0);
    assert!(lat > 43.65 && lat < 43.651, "lat={lat}");
    assert!((lng + 79.38).abs() < 1e-9, "lng={lng}");
    assert!((haversine_m(43.65, -79.38, lat, lng) - 84.0).abs() < 0.01);
  }

  #[test]
  fn crosses_antimeridian() {
    let (lat, lng) = destination_point(0.0, 179.9999, 100.0, 90.0);
    assert!(lat.abs() < 1e-9, "lat={lat}");
    assert!(lng < -179.999, "lng={lng}");
  }

  #[test]
  fn crosses_pole() {
    // 100 m north from ~11 m south of the pole lands on the far side:
    // latitude decreases again and longitude flips by ~180 degrees.
    let (lat, lng) = destination_point(89.9999, 0.0, 100.0, 0.0);
    assert!(lat < 89.9999 && lat > 89.999, "lat={lat}");
    assert!((lng.abs() - 180.0).abs() < 0.01, "lng={lng}");
  }

  #[test]
  fn bearing_and_longitude_normalize() {
    assert_eq!(normalize_bearing_deg(370.0), 10.0);
    assert_eq!(normalize_bearing_deg(-90.0), 270.0);
    assert_eq!(normalize_longitude_deg(180.0), -180.0);
    assert_eq!(normalize_longitude_deg(-181.0), 179.0);
    // Wrapped bearings travel identically.
    assert_eq!(
      destination_point(43.65, -79.38, 50.0, 450.0),
      destination_point(43.65, -79.38, 50.0, 90.0)
    );
  }

  #[test]
  fn zero_distance_stays_put() {
    let (lat, lng) = destination_point(43.65, -79.38, 0.0, 123.0);
    assert!((lat - 43.65).abs() < 1e-12, "lat={lat}");
    assert!((lng + 79.38).abs() < 1e-12, "lng={lng}");
  }
}
