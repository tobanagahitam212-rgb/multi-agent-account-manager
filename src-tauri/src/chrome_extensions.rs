//! Browser extensions: a real subset of Chrome extensions for the in-app WebView.
//!
//! Android WebView (and desktop WKWebView/WebView2) cannot load native Chrome
//! extensions, so this module implements the part that can run honestly inside
//! a WebView: `.zip`/`.crx` (CRX2/CRX3, incl. Chrome Web Store downloads)
//! extensions whose **content scripts** (JS/CSS) are injected into account
//! pages, plus a `chrome.*` shim (`runtime` messaging/ports, shared
//! `storage.local/sync/session` with `onChanged`, `i18n`, and routed
//! `alarms`/`action`/`tabs` subsets). The Android account toolbar (puzzle
//! button) lists installed extensions and opens each extension's popup
//! (`action.default_popup` / `browser_action.default_popup`) or options page
//! in an in-app dialog WebView serving the installed files, with its own
//! `chrome.*` shim (see `ExtensionPanel.kt`).
//!
//! On Android a native broker (Kotlin) additionally runs each extension's
//! background service worker / scripts / page in a hidden WebView and routes
//! messages, ports, storage, alarms and action state between background,
//! popup and content contexts through the `window.__maamExtNative` bridge
//! this module's runtime captures (and immediately deletes from `window`)
//! at document start. That background runtime is still a subset: it is a
//! hidden WebView, not a real service worker, so service-worker-only APIs
//! (`self.registration`, Cache Storage semantics, worker lifecycle) and the
//! full Chrome API surface (devtools panels, `proxy`, `declarativeNetRequest`,
//! `webRequest`, ...) do not exist; the panel JSON therefore reports the
//! background declaration plus a `background_runtime_subset` warning instead
//! of the old `background_unsupported`. On desktop/iOS there is no native
//! broker: content scripts fall back to same-page messaging/ports and
//! per-origin `localStorage` storage, and background code does not run.
//! Content scripts run in the page world, not Chrome's isolated world, and
//! `all_frames` injection from the top frame can only reach same-origin
//! subframes (cross-origin frames are unreachable from page JS).
//!
//! Layout on disk: `<app_data_dir>/browser-extensions/<id>/` containing the
//! unzipped extension files plus a `meta.json` written by this module.

use base64::Engine as _;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::io::{Cursor, Read};
use std::path::{Component, Path, PathBuf};

const MAX_ZIP_BYTES: usize = 20 * 1024 * 1024;
const MAX_UNCOMPRESSED_BYTES: u64 = 50 * 1024 * 1024;
const MAX_FILES: usize = 2000;
/// A single content-script file larger than this is skipped at injection time.
const MAX_SCRIPT_BYTES: u64 = 2 * 1024 * 1024;
/// Resources exposed through `chrome.runtime.getURL` as data URLs.
const MAX_RESOURCE_BYTES: u64 = 256 * 1024;
/// Hard cap for the whole injected runtime payload (scripts + resources).
const MAX_RUNTIME_PAYLOAD_BYTES: usize = 8 * 1024 * 1024;
const MAX_RESOURCE_TOTAL_BYTES: usize = 2 * 1024 * 1024;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowserExtensionContentScript {
  pub matches: Vec<String>,
  #[serde(default)]
  pub exclude_matches: Vec<String>,
  #[serde(default)]
  pub include_globs: Vec<String>,
  #[serde(default)]
  pub exclude_globs: Vec<String>,
  #[serde(default)]
  pub js: Vec<String>,
  #[serde(default)]
  pub css: Vec<String>,
  pub run_at: String,
  #[serde(default)]
  pub all_frames: bool,
  /// `match_about_blank`: also inject into `about:blank`/`about:srcdoc`
  /// frames whose parent URL matches.
  #[serde(default)]
  pub match_about_blank: bool,
  /// `match_origin_as_fallback`: for opaque-origin frames (`data:`,
  /// `blob:`, `about:`) match against the initiator/parent URL instead.
  #[serde(default)]
  pub match_origin_as_fallback: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowserExtensionMeta {
  pub id: String,
  pub name: String,
  pub version: String,
  #[serde(default)]
  pub description: String,
  pub enabled: bool,
  pub manifest_version: u32,
  #[serde(default)]
  pub content_scripts: Vec<BrowserExtensionContentScript>,
  #[serde(default)]
  pub icon_data_url: Option<String>,
  /// Machine-readable warning codes; the frontend localizes them.
  /// e.g. `background_runtime_subset`, `no_content_scripts`,
  /// `script_too_large:<path>`, `missing_file:<path>`. (Metas written by
  /// older builds may still carry `background_unsupported`; the panel JSON
  /// rewrites it to `background_runtime_subset`.)
  #[serde(default)]
  pub warnings: Vec<String>,
  #[serde(default)]
  pub installed_at_ms: u64,
  /// Real Chrome extension id (32 chars a-p) when installed from a `.crx`
  /// package or the Chrome Web Store; `None` for plain `.zip` installs.
  #[serde(default)]
  pub chrome_id: Option<String>,
  /// Where the package came from (Web Store page or direct https URL),
  /// used by the UI's update button. `None` for file installs.
  #[serde(default)]
  pub source_url: Option<String>,
  /// `action.default_popup` / `browser_action.default_popup` /
  /// `page_action.default_popup` from the manifest, when present.
  /// `#[serde(default)]` so metas written before popup support still load;
  /// the account panel re-derives it from `manifest.json` in that case.
  #[serde(default)]
  pub popup_path: Option<String>,
  /// `options_page` / `options_ui.page` from the manifest, when present.
  #[serde(default)]
  pub options_path: Option<String>,
  /// Background declaration parsed from the manifest at install time:
  /// `"service_worker"` (MV3), `"scripts"` or `"page"` (MV2). The Android
  /// native broker runs these in a hidden WebView; the panel JSON
  /// re-derives them from `manifest.json` for metas written before these
  /// fields existed.
  #[serde(default)]
  pub background_kind: Option<String>,
  /// Background entry scripts: `[service_worker]` for MV3, the
  /// `background.scripts` list for MV2, empty for a background page.
  #[serde(default)]
  pub background_scripts: Vec<String>,
  /// `background.page` (MV2), when declared.
  #[serde(default)]
  pub background_page: Option<String>,
  /// `background.type` (`"module"` / `"classic"`), when declared.
  #[serde(default)]
  pub background_type: Option<String>,
  /// `background.persistent` (MV2), when declared.
  #[serde(default)]
  pub background_persistent: Option<bool>,
}

fn extensions_root(app_data_dir: &Path) -> PathBuf {
  app_data_dir.join("browser-extensions")
}

/// Ids are generated by us (`slug-hash`); validate before using one as a path.
fn validate_id(id: &str) -> Result<(), String> {
  let ok = !id.is_empty()
    && id.len() <= 80
    && id
      .chars()
      .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-')
    && !id.starts_with('-')
    && !id.ends_with('-')
    && !id.contains("--");
  if ok {
    Ok(())
  } else {
    Err("ID ekstensi tidak valid".to_string())
  }
}

fn read_meta(dir: &Path) -> Option<BrowserExtensionMeta> {
  let raw = std::fs::read_to_string(dir.join("meta.json")).ok()?;
  serde_json::from_str(&raw).ok()
}

fn write_meta(dir: &Path, meta: &BrowserExtensionMeta) -> Result<(), String> {
  let raw = serde_json::to_string_pretty(meta).map_err(|e| e.to_string())?;
  std::fs::write(dir.join("meta.json"), raw).map_err(|e| format!("Gagal menulis meta.json: {e}"))
}

pub fn list_extensions(app_data_dir: &Path) -> Vec<BrowserExtensionMeta> {
  let root = extensions_root(app_data_dir);
  let mut out = Vec::new();
  if let Ok(entries) = std::fs::read_dir(&root) {
    for entry in entries.flatten() {
      let path = entry.path();
      if path.is_dir() {
        if let Some(meta) = read_meta(&path) {
          if validate_id(&meta.id).is_ok() {
            out.push(meta);
          }
        }
      }
    }
  }
  out.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
  out
}

pub fn set_extension_enabled(
  app_data_dir: &Path,
  id: &str,
  enabled: bool,
) -> Result<BrowserExtensionMeta, String> {
  validate_id(id)?;
  let dir = extensions_root(app_data_dir).join(id);
  let mut meta = read_meta(&dir).ok_or_else(|| "Ekstensi tidak ditemukan".to_string())?;
  meta.enabled = enabled;
  write_meta(&dir, &meta)?;
  Ok(meta)
}

pub fn delete_extension(app_data_dir: &Path, id: &str) -> Result<(), String> {
  validate_id(id)?;
  let dir = extensions_root(app_data_dir).join(id);
  if !dir.is_dir() {
    return Err("Ekstensi tidak ditemukan".to_string());
  }
  std::fs::remove_dir_all(&dir).map_err(|e| format!("Gagal menghapus ekstensi: {e}"))
}

fn slugify(name: &str) -> String {
  let mut slug = String::new();
  for c in name.chars() {
    if c.is_ascii_alphanumeric() {
      slug.push(c.to_ascii_lowercase());
    } else if !slug.is_empty() && !slug.ends_with('-') {
      slug.push('-');
    }
    if slug.len() >= 40 {
      break;
    }
  }
  let slug = slug.trim_matches('-').to_string();
  if slug.is_empty() {
    "extension".to_string()
  } else {
    slug
  }
}

fn now_ms() -> u64 {
  std::time::SystemTime::now()
    .duration_since(std::time::UNIX_EPOCH)
    .map(|d| d.as_millis() as u64)
    .unwrap_or(0)
}

fn mime_for_path(path: &str) -> Option<&'static str> {
  let ext = path.rsplit('.').next()?.to_ascii_lowercase();
  Some(match ext.as_str() {
    "png" => "image/png",
    "jpg" | "jpeg" => "image/jpeg",
    "gif" => "image/gif",
    "svg" => "image/svg+xml",
    "webp" => "image/webp",
    "ico" => "image/x-icon",
    "woff" => "font/woff",
    "woff2" => "font/woff2",
    "ttf" => "font/ttf",
    "otf" => "font/otf",
    "mp3" => "audio/mpeg",
    "wav" => "audio/wav",
    "ogg" => "audio/ogg",
    "mp4" => "video/mp4",
    "webm" => "video/webm",
    _ => return None,
  })
}

/// Resolve `__MSG_key__` placeholders using `_locales/<locale>/messages.json`
/// contents already read from the zip. Falls back to the raw value.
fn resolve_msg(value: &str, locales: &HashMap<String, serde_json::Value>, default_locale: Option<&str>) -> String {
  let Some(key) = value
    .strip_prefix("__MSG_")
    .and_then(|v| v.strip_suffix("__"))
  else {
    return value.to_string();
  };
  // Locale folder names in the wild vary in case (`en_US`, `en_us`, `EN`),
  // so `locales` is keyed by lowercase and candidates are normalized too.
  let mut candidates: Vec<String> = Vec::new();
  let push_candidate = |loc: &str, candidates: &mut Vec<String>| {
    let normalized = loc.replace('-', "_").to_ascii_lowercase();
    if !candidates.contains(&normalized) {
      candidates.push(normalized.clone());
    }
    if let Some((lang, _)) = normalized.split_once('_') {
      let lang = lang.to_string();
      if !candidates.contains(&lang) {
        candidates.push(lang);
      }
    }
  };
  if let Some(loc) = default_locale {
    push_candidate(loc, &mut candidates);
  }
  for loc in ["en", "en_US", "id"] {
    push_candidate(loc, &mut candidates);
  }
  for loc in &candidates {
    if let Some(messages) = locales.get(loc) {
      if let Some(msg) = messages
        .get(key)
        .and_then(|m| m.get("message"))
        .and_then(|m| m.as_str())
      {
        return msg.to_string();
      }
    }
  }
  value.to_string()
}

fn parse_content_scripts(manifest: &serde_json::Value) -> Vec<BrowserExtensionContentScript> {
  let mut out = Vec::new();
  let Some(items) = manifest.get("content_scripts").and_then(|v| v.as_array()) else {
    return out;
  };
  for item in items {
    let strings = |key: &str| -> Vec<String> {
      item
        .get(key)
        .and_then(|v| v.as_array())
        .map(|arr| {
          arr
            .iter()
            .filter_map(|v| {
              v.as_str()
                .map(|s| s.trim_start_matches('/').replace('\\', "/"))
            })
            .collect()
        })
        .unwrap_or_default()
    };
    let matches = strings("matches");
    if matches.is_empty() {
      continue;
    }
    let run_at = item
      .get("run_at")
      .and_then(|v| v.as_str())
      .filter(|v| matches!(*v, "document_start" | "document_end" | "document_idle"))
      .unwrap_or("document_idle")
      .to_string();
    out.push(BrowserExtensionContentScript {
      matches,
      exclude_matches: strings("exclude_matches"),
      include_globs: strings("include_globs"),
      exclude_globs: strings("exclude_globs"),
      js: strings("js"),
      css: strings("css"),
      run_at,
      all_frames: item
        .get("all_frames")
        .and_then(|v| v.as_bool())
        .unwrap_or(false),
      match_about_blank: item
        .get("match_about_blank")
        .and_then(|v| v.as_bool())
        .unwrap_or(false),
      match_origin_as_fallback: item
        .get("match_origin_as_fallback")
        .and_then(|v| v.as_bool())
        .unwrap_or(false),
    });
  }
  out
}

fn pick_icon_path(manifest: &serde_json::Value) -> Option<String> {
  fn from_value(v: &serde_json::Value) -> Option<String> {
    if let Some(s) = v.as_str() {
      return Some(s.trim_start_matches('/').to_string());
    }
    let obj = v.as_object()?;
    // Prefer the largest icon up to 128px, else the smallest available.
    let mut sizes: Vec<(u32, String)> = obj
      .iter()
      .filter_map(|(k, val)| {
        let size: u32 = k.parse().ok()?;
        let path = val.as_str()?.trim_start_matches('/').to_string();
        Some((size, path))
      })
      .collect();
    sizes.sort_by_key(|(size, _)| *size);
    sizes
      .iter()
      .rev()
      .find(|(size, _)| *size <= 128)
      .or_else(|| sizes.first())
      .map(|(_, path)| path.clone())
  }
  manifest
    .get("icons")
    .and_then(from_value)
    .or_else(|| {
      manifest
        .get("action")
        .and_then(|a| a.get("default_icon"))
        .and_then(from_value)
    })
    .or_else(|| {
      manifest
        .get("browser_action")
        .and_then(|a| a.get("default_icon"))
        .and_then(from_value)
    })
}

/// Normalize a manifest page path (`default_popup`, `options_page`, ...):
/// strip the leading slash and any query/fragment, refuse absolute URLs and
/// `..` traversal. The account panel serves exactly this relative path
/// from the extension's installed folder.
fn normalize_page_path(raw: &str) -> Option<String> {
  let trimmed = raw.trim();
  if trimmed.is_empty() || trimmed.contains("://") || trimmed.starts_with("//") {
    return None;
  }
  let path = trimmed
    .split(['?', '#'])
    .next()
    .unwrap_or("")
    .trim_start_matches('/')
    .replace('\\', "/");
  if path.is_empty()
    || path
      .split('/')
      .any(|seg| seg.is_empty() || seg == "." || seg == "..")
  {
    return None;
  }
  Some(path)
}

/// Popup page declared by the manifest, in Chrome's precedence order:
/// MV3 `action`, then MV2 `browser_action`, then `page_action`.
pub fn parse_popup_path(manifest: &serde_json::Value) -> Option<String> {
  ["action", "browser_action", "page_action"]
    .iter()
    .find_map(|key| {
      manifest
        .get(key)
        .and_then(|a| a.get("default_popup"))
        .and_then(|v| v.as_str())
        .and_then(normalize_page_path)
    })
}

/// Options page declared by the manifest: `options_ui.page` (MV2/MV3)
/// takes precedence over the legacy `options_page` string.
pub fn parse_options_path(manifest: &serde_json::Value) -> Option<String> {
  manifest
    .get("options_ui")
    .and_then(|o| o.get("page"))
    .and_then(|v| v.as_str())
    .and_then(normalize_page_path)
    .or_else(|| {
      manifest
        .get("options_page")
        .and_then(|v| v.as_str())
        .and_then(normalize_page_path)
    })
}

/// Parsed `background` declaration from the manifest. The Android native
/// broker loads `scripts` (or `page`) into a hidden WebView and routes
/// messaging/storage between contexts; `kind`/`type`/`persistent` tell it
/// (and the UI) exactly what was declared. Paths go through
/// `normalize_page_path`, so traversal/absolute URLs never reach the
/// native side as loadable entries.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct BackgroundInfo {
  /// `"service_worker"` (MV3), `"scripts"` or `"page"` (MV2).
  pub kind: &'static str,
  /// Entry scripts: `[service_worker]` or `background.scripts`.
  pub scripts: Vec<String>,
  /// `background.page`, when declared (and valid).
  pub page: Option<String>,
  /// `background.type`: `"module"` or `"classic"` when declared as such.
  pub background_type: Option<String>,
  /// `background.persistent`, when declared as a bool.
  pub persistent: Option<bool>,
}

pub fn parse_background(manifest: &serde_json::Value) -> Option<BackgroundInfo> {
  let background = manifest.get("background")?;
  if !background.is_object() {
    return None;
  }
  let background_type = background
    .get("type")
    .and_then(|v| v.as_str())
    .map(|s| s.trim().to_ascii_lowercase())
    .filter(|s| s == "module" || s == "classic");
  let persistent = background.get("persistent").and_then(|v| v.as_bool());
  if let Some(service_worker) = background.get("service_worker") {
    return Some(BackgroundInfo {
      kind: "service_worker",
      scripts: service_worker
        .as_str()
        .and_then(normalize_page_path)
        .into_iter()
        .collect(),
      page: None,
      background_type,
      persistent,
    });
  }
  if let Some(scripts) = background.get("scripts") {
    let scripts = scripts
      .as_array()
      .map(|arr| {
        arr
          .iter()
          .filter_map(|v| v.as_str().and_then(normalize_page_path))
          .collect()
      })
      .unwrap_or_default();
    return Some(BackgroundInfo {
      kind: "scripts",
      scripts,
      page: None,
      background_type,
      persistent,
    });
  }
  if let Some(page) = background.get("page") {
    return Some(BackgroundInfo {
      kind: "page",
      scripts: Vec::new(),
      page: page.as_str().and_then(normalize_page_path),
      background_type,
      persistent,
    });
  }
  None
}

/// Kind of background context the manifest declares, if any:
/// `"service_worker"` (MV3), `"scripts"` or `"page"` (MV2).
pub fn parse_background_kind(manifest: &serde_json::Value) -> Option<&'static str> {
  parse_background(manifest).map(|info| info.kind)
}

/// Warning code for an extension that declares a background context. The
/// Android hidden-WebView background runtime covers the common subset, so
/// this replaces the old `background_unsupported` (which claimed the
/// background never runs at all).
pub const BACKGROUND_WARNING: &str = "background_runtime_subset";
/// Pre-broker warning code still present in old `meta.json` files; panel
/// JSON rewrites it to [`BACKGROUND_WARNING`].
pub const LEGACY_BACKGROUND_WARNING: &str = "background_unsupported";

/// Normalize a stored warning list for display: drop both background codes
/// (legacy and current), then re-add the current one iff the extension
/// actually declares a background context.
fn normalize_warnings(warnings: &[String], has_background: bool) -> Vec<String> {
  let mut out: Vec<String> = warnings
    .iter()
    .filter(|w| w.as_str() != BACKGROUND_WARNING && w.as_str() != LEGACY_BACKGROUND_WARNING)
    .cloned()
    .collect();
  if has_background {
    out.push(BACKGROUND_WARNING.to_string());
  }
  out
}

/// Fallback link for a popup that cannot work without its background:
/// the manifest `homepage_url`, else where the package was installed from
/// (Chrome Web Store page / direct URL). Only https URLs are handed to
/// the panel, which opens them in the system browser.
fn parse_homepage_url(
  manifest: Option<&serde_json::Value>,
  source_url: Option<&str>,
) -> Option<String> {
  let candidates = [
    manifest
      .and_then(|m| m.get("homepage_url"))
      .and_then(|v| v.as_str()),
    source_url,
  ];
  candidates.into_iter().flatten().find_map(|raw| {
    let parsed = url::Url::parse(raw.trim()).ok()?;
    if parsed.scheme() == "https" && parsed.host_str().is_some_and(|h| !h.is_empty()) {
      Some(parsed.to_string())
    } else {
      None
    }
  })
}

/// `action.default_title` / `browser_action.default_title`, shown as the
/// popup header subtitle when it differs from the extension name.
fn parse_default_title(manifest: &serde_json::Value) -> Option<String> {
  ["action", "browser_action", "page_action"]
    .iter()
    .find_map(|key| {
      manifest
        .get(key)
        .and_then(|a| a.get("default_title"))
        .and_then(|v| v.as_str())
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty() && !s.starts_with("__MSG_"))
    })
}

/// Chrome extension ids are 32 chars from `a`..=`p` (nibbles of a hash).
pub fn is_chrome_extension_id(value: &str) -> bool {
  value.len() == 32 && value.chars().all(|c| ('a'..='p').contains(&c))
}

fn chrome_id_from_hash_bytes(hash: &[u8]) -> Option<String> {
  if hash.len() < 16 {
    return None;
  }
  let mut id = String::with_capacity(32);
  for byte in &hash[..16] {
    id.push((b'a' + (byte >> 4)) as char);
    id.push((b'a' + (byte & 0x0f)) as char);
  }
  Some(id)
}

/// Read one protobuf varint; returns (value, next_offset).
fn read_protobuf_varint(data: &[u8], mut offset: usize) -> Option<(u64, usize)> {
  let mut value: u64 = 0;
  let mut shift = 0u32;
  loop {
    let byte = *data.get(offset)?;
    offset += 1;
    if shift >= 64 {
      return None;
    }
    value |= ((byte & 0x7f) as u64) << shift;
    if byte & 0x80 == 0 {
      return Some((value, offset));
    }
    shift += 7;
  }
}

/// Find a length-delimited protobuf field by number (first occurrence).
fn protobuf_bytes_field(data: &[u8], wanted_field: u64) -> Option<&[u8]> {
  let mut offset = 0usize;
  while offset < data.len() {
    let (tag, next) = read_protobuf_varint(data, offset)?;
    offset = next;
    let field = tag >> 3;
    match tag & 0x07 {
      0 => {
        let (_, next) = read_protobuf_varint(data, offset)?;
        offset = next;
      }
      1 => offset = offset.checked_add(8)?,
      2 => {
        let (len, next) = read_protobuf_varint(data, offset)?;
        let start = next;
        let end = start.checked_add(len as usize)?;
        let slice = data.get(start..end)?;
        if field == wanted_field {
          return Some(slice);
        }
        offset = end;
      }
      5 => offset = offset.checked_add(4)?,
      _ => return None,
    }
    if offset > data.len() {
      return None;
    }
  }
  None
}

pub struct CrxPackage {
  /// Offset of the embedded ZIP archive inside the package bytes.
  pub zip_offset: usize,
  pub chrome_id: Option<String>,
}

/// Parse a `.crx` header (CRX2 or CRX3). Returns `Ok(None)` when the bytes
/// are not a CRX package at all (caller then treats them as a plain zip).
pub fn parse_crx_package(bytes: &[u8]) -> Result<Option<CrxPackage>, String> {
  if bytes.len() < 16 || &bytes[..4] != b"Cr24" {
    return Ok(None);
  }
  let read_u32 = |offset: usize| -> Option<u32> {
    bytes
      .get(offset..offset + 4)
      .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
  };
  let version = read_u32(4).unwrap_or(0);
  let (zip_offset, chrome_id) = match version {
    2 => {
      // Header: magic, version, public key length, signature length,
      // then public key + signature, then the zip.
      let pubkey_len = read_u32(8).unwrap_or(0) as usize;
      let sig_len = read_u32(12).unwrap_or(0) as usize;
      let pubkey_start = 16usize;
      let pubkey_end = pubkey_start
        .checked_add(pubkey_len)
        .ok_or_else(|| "Header .crx rusak".to_string())?;
      let offset = pubkey_end
        .checked_add(sig_len)
        .ok_or_else(|| "Header .crx rusak".to_string())?;
      let chrome_id = bytes.get(pubkey_start..pubkey_end).and_then(|pubkey| {
        let digest = Sha256::digest(pubkey);
        chrome_id_from_hash_bytes(&digest)
      });
      (offset, chrome_id)
    }
    3 => {
      // Header: magic, version, header length, then a protobuf
      // CrxFileHeader, then the zip. Field 10000 is `signed_header_data`
      // (a SignedData message whose field 1 is the 16-byte crx_id).
      let header_len = read_u32(8).unwrap_or(0) as usize;
      let header_start = 12usize;
      let header_end = header_start
        .checked_add(header_len)
        .ok_or_else(|| "Header .crx rusak".to_string())?;
      let header = bytes
        .get(header_start..header_end)
        .ok_or_else(|| "Header .crx rusak (terpotong)".to_string())?;
      let chrome_id = protobuf_bytes_field(header, 10000)
        .and_then(|signed| protobuf_bytes_field(signed, 1))
        .and_then(chrome_id_from_hash_bytes);
      (header_end, chrome_id)
    }
    other => {
      return Err(format!(
        "Versi paket .crx {other} tidak didukung (hanya CRX2/CRX3)"
      ));
    }
  };
  if zip_offset >= bytes.len() || bytes.get(zip_offset..zip_offset + 2) != Some(b"PK".as_slice()) {
    return Err("Paket .crx rusak: arsip ZIP di dalamnya tidak ditemukan".to_string());
  }
  Ok(Some(CrxPackage {
    zip_offset,
    chrome_id,
  }))
}

/// Some hand-packed extensions ship a manifest with `//` comments or
/// trailing commas (Chrome's own parser tolerates both in practice).
/// Strip those outside string literals so serde_json can read it.
fn sanitize_manifest_json(raw: &str) -> String {
  let chars: Vec<char> = raw.chars().collect();
  let mut out = String::with_capacity(raw.len());
  let mut i = 0usize;
  let mut in_string = false;
  while i < chars.len() {
    let c = chars[i];
    if in_string {
      out.push(c);
      if c == '\\' && i + 1 < chars.len() {
        out.push(chars[i + 1]);
        i += 2;
        continue;
      }
      if c == '"' {
        in_string = false;
      }
      i += 1;
      continue;
    }
    match c {
      '"' => {
        in_string = true;
        out.push(c);
        i += 1;
      }
      '/' if chars.get(i + 1) == Some(&'/') => {
        while i < chars.len() && chars[i] != '\n' {
          i += 1;
        }
      }
      '/' if chars.get(i + 1) == Some(&'*') => {
        i += 2;
        while i + 1 < chars.len() && !(chars[i] == '*' && chars[i + 1] == '/') {
          i += 1;
        }
        i = (i + 2).min(chars.len());
      }
      ',' => {
        // Drop trailing commas before `}` or `]`.
        let mut j = i + 1;
        while j < chars.len() && chars[j].is_whitespace() {
          j += 1;
        }
        if j < chars.len() && (chars[j] == '}' || chars[j] == ']') {
          i += 1;
        } else {
          out.push(c);
          i += 1;
        }
      }
      _ => {
        out.push(c);
        i += 1;
      }
    }
  }
  out
}

fn parse_manifest_json(bytes: &[u8]) -> Result<serde_json::Value, String> {
  let text = String::from_utf8_lossy(bytes);
  let text = text.trim_start_matches('\u{feff}');
  if let Ok(value) = serde_json::from_str::<serde_json::Value>(text) {
    return Ok(value);
  }
  serde_json::from_str::<serde_json::Value>(&sanitize_manifest_json(text))
    .map_err(|e| format!("manifest.json tidak valid: {e}"))
}

/// Extract a Chrome Web Store extension id from a store page URL
/// (`chromewebstore.google.com/detail/<slug>/<id>` or the legacy
/// `chrome.google.com/webstore/detail/...`), an update-endpoint URL, or a
/// bare 32-char id. Returns `None` for anything else.
pub fn parse_web_store_id(input: &str) -> Option<String> {
  let trimmed = input.trim();
  if is_chrome_extension_id(trimmed) {
    return Some(trimmed.to_string());
  }
  let parsed = url::Url::parse(trimmed).ok()?;
  let host = parsed.host_str()?.to_ascii_lowercase();
  if host == "chromewebstore.google.com" || host == "chrome.google.com" {
    let segments: Vec<&str> = parsed
      .path_segments()
      .map(|segments| segments.collect())
      .unwrap_or_default();
    if segments.first() == Some(&"detail")
      || (segments.first() == Some(&"webstore") && segments.get(1) == Some(&"detail"))
    {
      if let Some(id) = segments.iter().rev().find(|s| is_chrome_extension_id(s)) {
        return Some((*id).to_string());
      }
    }
    return None;
  }
  if host == "clients2.google.com" {
    // Update endpoint URL pasted directly: x=id%3D<id>%26uc
    for (key, value) in parsed.query_pairs() {
      if key == "x" {
        for part in value.split('&') {
          if let Some(id) = part.strip_prefix("id=") {
            if is_chrome_extension_id(id) {
              return Some(id.to_string());
            }
          }
        }
      }
    }
  }
  None
}

/// Official Google update endpoint that serves the signed `.crx` package
/// for a Web Store extension id (same one Chrome itself uses).
pub fn web_store_crx_url(chrome_id: &str) -> String {
  format!(
    "https://clients2.google.com/service/update2/crx?response=redirect\
     &prodversion=144.0.0.0&acceptformat=crx2,crx3\
     &x=id%3D{chrome_id}%26installsource%3Dondemand%26uc"
  )
}

/// Install (or replace) an extension from raw `.zip` or `.crx` bytes.
/// `file_name` is only used as a fallback display name. The package format
/// is sniffed from the magic bytes, not the file name, because Android's
/// file picker often hands over files with a wrong/missing MIME type and
/// users rename `.crx` downloads to `.zip` (and vice versa).
pub fn install_extension_package_bytes(
  app_data_dir: &Path,
  file_name: &str,
  bytes: &[u8],
  source_url: Option<&str>,
) -> Result<BrowserExtensionMeta, String> {
  if bytes.is_empty() {
    return Err("File ekstensi kosong".to_string());
  }
  if bytes.len() > MAX_ZIP_BYTES {
    return Err(format!(
      "File ekstensi terlalu besar (maks {} MB)",
      MAX_ZIP_BYTES / 1024 / 1024
    ));
  }
  let (zip_bytes, chrome_id) = match parse_crx_package(bytes)? {
    Some(crx) => (&bytes[crx.zip_offset..], crx.chrome_id),
    None => {
      if bytes.len() < 4 || &bytes[..2] != b"PK" {
        let looks_html = bytes
          .iter()
          .take(256)
          .filter(|b| !b.is_ascii_whitespace())
          .take(1)
          .any(|b| *b == b'<');
        if looks_html {
          return Err(
            "Server mengembalikan halaman HTML, bukan paket ekstensi (.zip/.crx). \
             Periksa URL-nya, atau tempel URL halaman Chrome Web Store-nya."
              .to_string(),
          );
        }
        return Err(
          "File bukan paket ekstensi yang valid: pilih file .zip atau .crx \
           yang berisi manifest.json"
            .to_string(),
        );
      }
      (bytes, None)
    }
  };
  let mut archive = zip::ZipArchive::new(Cursor::new(zip_bytes.to_vec()))
    .map_err(|e| format!("Paket ekstensi rusak (arsip ZIP tidak valid): {e}"))?;
  if archive.len() > MAX_FILES {
    return Err(format!("Terlalu banyak file di dalam .zip (maks {MAX_FILES})"));
  }

  // First pass: validate every entry and collect normalized names.
  // (name with '/' separators, uncompressed size)
  let mut entries: Vec<(usize, String, u64)> = Vec::new();
  let mut total_uncompressed: u64 = 0;
  for i in 0..archive.len() {
    let entry = archive
      .by_index(i)
      .map_err(|e| format!("Gagal membaca isi .zip: {e}"))?;
    if entry.is_symlink() {
      return Err(format!("Symlink tidak diizinkan di dalam .zip: {}", entry.name()));
    }
    let raw_name = entry.name().replace('\\', "/");
    if raw_name.starts_with('/') || raw_name.contains(':') && raw_name.as_bytes().get(1) == Some(&b':') {
      return Err(format!("Path absolut tidak diizinkan: {raw_name}"));
    }
    // enclosed_name() rejects `..` traversal and absolute paths.
    let Some(enclosed) = entry.enclosed_name() else {
      return Err(format!("Path tidak aman di dalam .zip: {raw_name}"));
    };
    let name = enclosed.to_string_lossy().replace('\\', "/");
    if name.is_empty() || name.starts_with("__MACOSX/") {
      continue;
    }
    total_uncompressed = total_uncompressed.saturating_add(entry.size());
    if total_uncompressed > MAX_UNCOMPRESSED_BYTES {
      return Err(format!(
        "Isi .zip terlalu besar setelah dibuka (maks {} MB)",
        MAX_UNCOMPRESSED_BYTES / 1024 / 1024
      ));
    }
    entries.push((i, name, entry.size()));
  }
  if entries.is_empty() {
    return Err("File .zip kosong".to_string());
  }

  // Locate manifest.json: at the root, or inside a single wrapper folder.
  let prefix: String = if entries.iter().any(|(_, n, _)| n == "manifest.json") {
    String::new()
  } else {
    let wrappers: Vec<String> = entries
      .iter()
      .filter_map(|(_, n, _)| {
        let (dir, file) = n.rsplit_once('/')?;
        if file == "manifest.json" && !dir.contains('/') {
          Some(format!("{dir}/"))
        } else {
          None
        }
      })
      .collect();
    if wrappers.len() != 1 {
      return Err(
        "manifest.json tidak ditemukan di root .zip (atau satu folder pembungkus)".to_string(),
      );
    }
    let wrapper = wrappers.into_iter().next().unwrap();
    if !entries
      .iter()
      .all(|(_, n, _)| n.starts_with(&wrapper) || format!("{n}/") == wrapper)
    {
      return Err("manifest.json harus di root .zip atau satu folder pembungkus".to_string());
    }
    wrapper
  };

  let read_entry = |archive: &mut zip::ZipArchive<Cursor<Vec<u8>>>, rel: &str| -> Option<Vec<u8>> {
    let full = format!("{prefix}{rel}");
    let mut entry = archive.by_name(&full).ok()?;
    if entry.size() > MAX_UNCOMPRESSED_BYTES {
      return None;
    }
    let mut buf = Vec::with_capacity(entry.size() as usize);
    entry.read_to_end(&mut buf).ok()?;
    Some(buf)
  };

  let manifest_bytes = read_entry(&mut archive, "manifest.json")
    .ok_or_else(|| "Gagal membaca manifest.json".to_string())?;
  let manifest: serde_json::Value = parse_manifest_json(&manifest_bytes)?;
  let manifest_version = manifest
    .get("manifest_version")
    .and_then(|v| v.as_u64())
    .unwrap_or(2);
  if manifest_version != 2 && manifest_version != 3 {
    return Err(format!(
      "manifest_version {manifest_version} tidak didukung (hanya 2 atau 3)"
    ));
  }

  // Locale messages for __MSG_...__ resolution.
  let default_locale = manifest
    .get("default_locale")
    .and_then(|v| v.as_str())
    .map(|s| s.to_string());
  let mut locales: HashMap<String, serde_json::Value> = HashMap::new();
  for (_, name, _) in &entries {
    let Some(rel) = name.strip_prefix(&prefix) else {
      continue;
    };
    if let Some(rest) = rel.strip_prefix("_locales/") {
      if let Some((locale, file)) = rest.split_once('/') {
        if file == "messages.json" {
          if let Some(raw) = read_entry(&mut archive, rel) {
            if let Ok(parsed) = serde_json::from_slice::<serde_json::Value>(&raw) {
              locales.insert(locale.replace('-', "_").to_ascii_lowercase(), parsed);
            }
          }
        }
      }
    }
  }

  let fallback_name = Path::new(file_name)
    .file_stem()
    .map(|s| s.to_string_lossy().to_string())
    .filter(|s| !s.is_empty())
    .unwrap_or_else(|| "Browser Extension".to_string());
  let raw_name = manifest
    .get("name")
    .and_then(|v| v.as_str())
    .unwrap_or(&fallback_name)
    .to_string();
  let name = resolve_msg(&raw_name, &locales, default_locale.as_deref());
  let name = if name.starts_with("__MSG_") {
    fallback_name
  } else {
    name
  };
  let version = manifest
    .get("version")
    .and_then(|v| v.as_str())
    .unwrap_or("0")
    .to_string();
  let description = manifest
    .get("description")
    .and_then(|v| v.as_str())
    .map(|d| resolve_msg(d, &locales, default_locale.as_deref()))
    .filter(|d| !d.starts_with("__MSG_"))
    .unwrap_or_default();
  let content_scripts = parse_content_scripts(&manifest);

  let background = parse_background(&manifest);
  let mut warnings: Vec<String> = Vec::new();
  if background.is_some() {
    warnings.push(BACKGROUND_WARNING.to_string());
  }
  let popup_path = parse_popup_path(&manifest);
  let options_path = parse_options_path(&manifest);
  // A popup/options-only extension is usable from the account toolbar's
  // puzzle panel, so only warn when it can do nothing at all in-app.
  if content_scripts.is_empty() && popup_path.is_none() && options_path.is_none() {
    warnings.push("no_content_scripts".to_string());
  }
  for script in &content_scripts {
    for path in script.js.iter().chain(script.css.iter()) {
      match entries
        .iter()
        .find(|(_, n, _)| n.strip_prefix(&prefix) == Some(path.as_str()))
      {
        None => warnings.push(format!("missing_file:{path}")),
        Some((_, _, size)) if *size > MAX_SCRIPT_BYTES => {
          warnings.push(format!("script_too_large:{path}"))
        }
        _ => {}
      }
    }
  }

  let icon_data_url = pick_icon_path(&manifest).and_then(|icon_path| {
    let mime = mime_for_path(&icon_path)?;
    let raw = read_entry(&mut archive, &icon_path)?;
    if raw.len() as u64 > MAX_RESOURCE_BYTES {
      return None;
    }
    Some(format!(
      "data:{mime};base64,{}",
      base64::engine::general_purpose::STANDARD.encode(&raw)
    ))
  });

  // Deterministic id: reinstalling the same extension replaces it in place.
  let mut hasher = Sha256::new();
  hasher.update(name.as_bytes());
  hasher.update(b"\0");
  hasher.update(version.as_bytes());
  hasher.update(b"\0");
  hasher.update(&manifest_bytes);
  let digest = hasher.finalize();
  let hash8: String = digest[..4].iter().map(|b| format!("{b:02x}")).collect();
  let id = format!("{}-{hash8}", slugify(&name));
  validate_id(&id)?;

  let root = extensions_root(app_data_dir);
  std::fs::create_dir_all(&root).map_err(|e| format!("Gagal membuat folder ekstensi: {e}"))?;
  let final_dir = root.join(&id);
  let previously_enabled = read_meta(&final_dir).map(|m| m.enabled);
  let tmp_dir = root.join(format!(".tmp-{}-{}", std::process::id(), now_ms()));
  let _ = std::fs::remove_dir_all(&tmp_dir);
  std::fs::create_dir_all(&tmp_dir).map_err(|e| format!("Gagal menyiapkan folder ekstensi: {e}"))?;

  let extract_result = (|| -> Result<(), String> {
    let mut written_total: u64 = 0;
    for (index, name, _size) in &entries {
      let Some(rel) = name.strip_prefix(&prefix) else {
        continue;
      };
      if rel.is_empty() || rel.ends_with('/') {
        continue;
      }
      // Defense in depth: never write outside tmp_dir.
      let rel_path = Path::new(rel);
      if rel_path
        .components()
        .any(|c| !matches!(c, Component::Normal(_)))
      {
        return Err(format!("Path tidak aman di dalam .zip: {rel}"));
      }
      let dest = tmp_dir.join(rel_path);
      if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent)
          .map_err(|e| format!("Gagal membuat folder {rel}: {e}"))?;
      }
      let mut entry = archive
        .by_index(*index)
        .map_err(|e| format!("Gagal membaca {rel} dari .zip: {e}"))?;
      let mut buf = Vec::new();
      // Cap the actual bytes read, not just the header claim.
      let remaining = MAX_UNCOMPRESSED_BYTES.saturating_sub(written_total);
      entry
        .by_ref()
        .take(remaining + 1)
        .read_to_end(&mut buf)
        .map_err(|e| format!("Gagal membuka {rel}: {e}"))?;
      written_total += buf.len() as u64;
      if written_total > MAX_UNCOMPRESSED_BYTES {
        return Err("Isi .zip terlalu besar setelah dibuka".to_string());
      }
      std::fs::write(&dest, &buf).map_err(|e| format!("Gagal menulis {rel}: {e}"))?;
    }
    Ok(())
  })();
  if let Err(err) = extract_result {
    let _ = std::fs::remove_dir_all(&tmp_dir);
    return Err(err);
  }

  let meta = BrowserExtensionMeta {
    id: id.clone(),
    name,
    version,
    description,
    enabled: previously_enabled.unwrap_or(true),
    manifest_version: manifest_version as u32,
    content_scripts,
    icon_data_url,
    warnings,
    installed_at_ms: now_ms(),
    chrome_id,
    source_url: source_url.map(|u| u.to_string()),
    popup_path,
    options_path,
    background_kind: background.as_ref().map(|b| b.kind.to_string()),
    background_scripts: background
      .as_ref()
      .map(|b| b.scripts.clone())
      .unwrap_or_default(),
    background_page: background.as_ref().and_then(|b| b.page.clone()),
    background_type: background
      .as_ref()
      .and_then(|b| b.background_type.clone()),
    background_persistent: background.as_ref().and_then(|b| b.persistent),
  };
  if let Err(err) = write_meta(&tmp_dir, &meta) {
    let _ = std::fs::remove_dir_all(&tmp_dir);
    return Err(err);
  }
  let _ = std::fs::remove_dir_all(&final_dir);
  std::fs::rename(&tmp_dir, &final_dir)
    .map_err(|e| format!("Gagal menyelesaikan instalasi ekstensi: {e}"))?;
  Ok(meta)
}

pub fn install_extension_zip_base64(
  app_data_dir: &Path,
  file_name: &str,
  base64_data: &str,
) -> Result<BrowserExtensionMeta, String> {
  let trimmed = base64_data.trim();
  let payload = trimmed
    .split_once(',')
    .filter(|(head, _)| head.starts_with("data:"))
    .map(|(_, rest)| rest)
    .unwrap_or(trimmed);
  // Reject oversized payloads before allocating the decoded buffer.
  if payload.len() > (MAX_ZIP_BYTES / 3 + 1) * 4 + 1024 {
    return Err(format!(
      "File ekstensi terlalu besar (maks {} MB)",
      MAX_ZIP_BYTES / 1024 / 1024
    ));
  }
  let bytes = base64::engine::general_purpose::STANDARD
    .decode(payload)
    .map_err(|e| format!("Data file tidak valid (base64): {e}"))?;
  install_extension_package_bytes(app_data_dir, file_name, &bytes, None)
}

/// Chunked file install used by the Android file picker flow.
///
/// Sending a whole extension as one base64 string through the Tauri IPC
/// bridge means several multi-megabyte copies in the manager WebView
/// (ArrayBuffer + binary string + base64 + JSON), which is exactly where
/// installs from a phone used to die silently. The frontend now streams
/// the picked file in ~384 KB slices; each chunk is appended to a temp
/// file here and the last chunk triggers the real install.
///
/// `offset` is the byte offset of this chunk in the original file; it must
/// match the temp file length, so a dropped/reordered chunk fails loudly
/// instead of producing a corrupt package. Returns `Ok(None)` for
/// intermediate chunks and the installed meta for the final chunk.
pub fn append_extension_upload_chunk(
  app_data_dir: &Path,
  upload_id: &str,
  file_name: &str,
  offset: u64,
  chunk_base64: &str,
  is_last: bool,
) -> Result<Option<BrowserExtensionMeta>, String> {
  match append_extension_upload_chunk_bytes(
    app_data_dir,
    upload_id,
    offset,
    chunk_base64,
    is_last,
  )? {
    Some(bytes) => {
      install_extension_package_bytes(app_data_dir, file_name, &bytes, None).map(Some)
    }
    None => Ok(None),
  }
}

/// Android/GeckoView variant: assemble the uploaded package into a real
/// file the native plugin installs into GeckoView, instead of the
/// WebView shim storage the account browser no longer reads.
pub fn append_extension_upload_chunk_to_file(
  app_data_dir: &Path,
  upload_id: &str,
  file_name: &str,
  offset: u64,
  chunk_base64: &str,
  is_last: bool,
) -> Result<Option<std::path::PathBuf>, String> {
  match append_extension_upload_chunk_bytes(
    app_data_dir,
    upload_id,
    offset,
    chunk_base64,
    is_last,
  )? {
    Some(bytes) => write_package_file(app_data_dir, file_name, &bytes).map(Some),
    None => Ok(None),
  }
}

fn write_package_file(
  app_data_dir: &Path,
  file_name: &str,
  bytes: &[u8],
) -> Result<std::path::PathBuf, String> {
  let dir = extensions_root(app_data_dir).join(".gecko-install");
  std::fs::create_dir_all(&dir)
    .map_err(|e| format!("Gagal menyiapkan folder instalasi: {e}"))?;
  let safe_name: String = file_name
    .chars()
    .map(|c| {
      if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
        c
      } else {
        '_'
      }
    })
    .collect();
  let safe_name = if safe_name.contains('.') {
    safe_name
  } else {
    format!("{safe_name}.zip")
  };
  let stamp = std::time::SystemTime::now()
    .duration_since(std::time::UNIX_EPOCH)
    .map(|d| d.as_millis())
    .unwrap_or(0);
  let path = dir.join(format!("{stamp}-{safe_name}"));
  std::fs::write(&path, bytes).map_err(|e| format!("Gagal menulis paket ekstensi: {e}"))?;
  Ok(path)
}

fn append_extension_upload_chunk_bytes(
  app_data_dir: &Path,
  upload_id: &str,
  offset: u64,
  chunk_base64: &str,
  is_last: bool,
) -> Result<Option<Vec<u8>>, String> {
  let valid_id = (8..=64).contains(&upload_id.len())
    && upload_id
      .chars()
      .all(|c| c.is_ascii_alphanumeric() || c == '-');
  if !valid_id {
    return Err("ID unggahan tidak valid".to_string());
  }
  // One chunk may decode to at most 1 MiB; the frontend sends 384 KiB.
  if chunk_base64.len() > 1024 * 1024 * 4 / 3 + 1024 {
    return Err("Potongan file terlalu besar".to_string());
  }
  let chunk = base64::engine::general_purpose::STANDARD
    .decode(chunk_base64.trim())
    .map_err(|e| format!("Data file tidak valid (base64): {e}"))?;

  let root = extensions_root(app_data_dir);
  let uploads = root.join(".uploads");
  std::fs::create_dir_all(&uploads)
    .map_err(|e| format!("Gagal menyiapkan folder unggahan: {e}"))?;
  // Best-effort cleanup of abandoned uploads older than an hour.
  if let Ok(entries) = std::fs::read_dir(&uploads) {
    for entry in entries.flatten() {
      let stale = entry
        .metadata()
        .and_then(|m| m.modified())
        .map(|t| t.elapsed().map(|d| d.as_secs() > 3600).unwrap_or(false))
        .unwrap_or(false);
      if stale {
        let _ = std::fs::remove_file(entry.path());
      }
    }
  }
  let part_path = uploads.join(format!("{upload_id}.part"));
  if offset == 0 {
    let _ = std::fs::remove_file(&part_path);
  }
  let current_len = std::fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
  if current_len != offset {
    let _ = std::fs::remove_file(&part_path);
    return Err(
      "Urutan potongan file tidak sesuai, unggahan dibatalkan. Coba pilih file lagi."
        .to_string(),
    );
  }
  if offset + chunk.len() as u64 > MAX_ZIP_BYTES as u64 {
    let _ = std::fs::remove_file(&part_path);
    return Err(format!(
      "File ekstensi terlalu besar (maks {} MB)",
      MAX_ZIP_BYTES / 1024 / 1024
    ));
  }
  {
    use std::io::Write as _;
    let mut file = std::fs::OpenOptions::new()
      .create(true)
      .append(true)
      .open(&part_path)
      .map_err(|e| format!("Gagal menulis file sementara: {e}"))?;
    file
      .write_all(&chunk)
      .map_err(|e| format!("Gagal menulis file sementara: {e}"))?;
  }
  if !is_last {
    return Ok(None);
  }
  let bytes = std::fs::read(&part_path)
    .map_err(|e| format!("Gagal membaca file yang diunggah: {e}"))?;
  let _ = std::fs::remove_file(&part_path);
  Ok(Some(bytes))
}

async fn download_package_bytes(url: &str) -> Result<Vec<u8>, String> {
  let client = crate::platform::new_reqwest_client_builder()
    .timeout(std::time::Duration::from_secs(90))
    .redirect(reqwest::redirect::Policy::limited(8))
    .user_agent(
      "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 \
       (KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36",
    )
    .build()
    .map_err(|e| format!("Gagal menyiapkan unduhan: {e}"))?;
  let mut resp = client
    .get(url)
    .header(reqwest::header::ACCEPT, "application/x-chrome-extension,application/zip,*/*")
    .send()
    .await
    .map_err(|e| format!("Gagal mengunduh ekstensi: {e}"))?;
  if resp.url().scheme() != "https" {
    return Err("URL diarahkan ke non-https, instalasi dibatalkan".to_string());
  }
  if resp.status().as_u16() == 204 {
    // The Google update endpoint answers 204 when it has no package for
    // the id (unknown id, delisted, or needs a newer Chrome version).
    return Err(
      "Google tidak menyediakan paket untuk ekstensi ini (ID tidak ditemukan, \
       sudah dihapus dari Chrome Web Store, atau butuh versi Chrome lebih baru)"
        .to_string(),
    );
  }
  if !resp.status().is_success() {
    return Err(format!("Unduhan gagal: HTTP {}", resp.status().as_u16()));
  }
  if let Some(len) = resp.content_length() {
    if len > MAX_ZIP_BYTES as u64 {
      return Err(format!(
        "File ekstensi terlalu besar (maks {} MB)",
        MAX_ZIP_BYTES / 1024 / 1024
      ));
    }
  }
  let mut bytes: Vec<u8> = Vec::new();
  while let Some(chunk) = resp
    .chunk()
    .await
    .map_err(|e| format!("Gagal mengunduh ekstensi: {e}"))?
  {
    if bytes.len() + chunk.len() > MAX_ZIP_BYTES {
      return Err(format!(
        "File ekstensi terlalu besar (maks {} MB)",
        MAX_ZIP_BYTES / 1024 / 1024
      ));
    }
    bytes.extend_from_slice(&chunk);
  }
  if bytes.is_empty() {
    return Err("Unduhan kosong, server tidak mengirim paket ekstensi".to_string());
  }
  Ok(bytes)
}

/// AMO add-on page slug, e.g.
/// `https://addons.mozilla.org/en-US/firefox/addon/spoof-geolocation/`.
pub fn parse_amo_slug(input: &str) -> Option<String> {
  let parsed = url::Url::parse(input.trim()).ok()?;
  if parsed.host_str() != Some("addons.mozilla.org") {
    return None;
  }
  let segments: Vec<&str> = parsed.path_segments()?.collect();
  let index = segments.iter().position(|s| *s == "addon")?;
  segments
    .get(index + 1)
    .map(|s| s.to_string())
    .filter(|s| !s.is_empty())
}

/// Android/GeckoView variant of `install_extension_from_url`: resolve
/// AMO page / Chrome Web Store / direct package URL and download the
/// package to a file the native plugin installs into GeckoView.
/// Returns (package path, source URL for the update button).
pub async fn download_extension_package_to_file(
  app_data_dir: &Path,
  url: &str,
) -> Result<(std::path::PathBuf, String), String> {
  let trimmed = url.trim();
  if let Some(slug) = parse_amo_slug(trimmed) {
    let api = format!("https://addons.mozilla.org/api/v5/addons/addon/{slug}/");
    let client = crate::platform::new_reqwest_client_builder()
      .timeout(std::time::Duration::from_secs(30))
      .user_agent("MultiMuse/0.9.4")
      .build()
      .map_err(|e| format!("Gagal menyiapkan unduhan AMO: {e}"))?;
    let resp = client
      .get(&api)
      .header(reqwest::header::ACCEPT, "application/json")
      .send()
      .await
      .map_err(|e| format!("Gagal menghubungi AMO: {e}"))?;
    if resp.status().as_u16() == 404 {
      return Err(format!("Add-on AMO tidak ditemukan: {slug}"));
    }
    if !resp.status().is_success() {
      return Err(format!("AMO menjawab HTTP {}", resp.status().as_u16()));
    }
    let body: serde_json::Value = resp
      .json()
      .await
      .map_err(|e| format!("Respons AMO tidak valid: {e}"))?;
    let xpi_url = body
      .pointer("/current_version/file/url")
      .and_then(|v| v.as_str())
      .filter(|u| u.starts_with("https://"))
      .ok_or_else(|| format!("AMO tidak menyediakan file XPI untuk {slug}"))?
      .to_string();
    let bytes = download_package_bytes(&xpi_url).await?;
    let file_name = xpi_url
      .rsplit('/')
      .next()
      .filter(|s| s.ends_with(".xpi"))
      .unwrap_or("extension.xpi")
      .to_string();
    let path = write_package_file(app_data_dir, &file_name, &bytes)?;
    return Ok((path, trimmed.to_string()));
  }
  if let Some(chrome_id) = parse_web_store_id(trimmed) {
    let bytes = download_package_bytes(&web_store_crx_url(&chrome_id)).await?;
    if let Some(crx) = parse_crx_package(&bytes)? {
      if let Some(sent_id) = crx.chrome_id {
        if sent_id != chrome_id {
          return Err(format!(
            "Paket yang diunduh tidak cocok dengan ID yang diminta ({sent_id} != {chrome_id})"
          ));
        }
      }
    }
    let source_url = format!("https://chromewebstore.google.com/detail/{chrome_id}");
    let path = write_package_file(app_data_dir, &format!("{chrome_id}.crx"), &bytes)?;
    return Ok((path, source_url));
  }
  let parsed = url::Url::parse(trimmed).map_err(|_| {
    "URL tidak valid. Tempel URL halaman AMO, Chrome Web Store, ID ekstensi, \
     atau URL https langsung ke file .xpi/.zip/.crx"
      .to_string()
  })?;
  if parsed.scheme() != "https" {
    return Err("Hanya URL https yang diizinkan".to_string());
  }
  let file_name = parsed
    .path_segments()
    .and_then(|mut segments| segments.next_back())
    .filter(|s| s.contains('.'))
    .unwrap_or("extension.zip")
    .to_string();
  let bytes = download_package_bytes(trimmed).await?;
  let path = write_package_file(app_data_dir, &file_name, &bytes)?;
  Ok((path, trimmed.to_string()))
}

/// Install from a URL. Accepts:
/// - a Chrome Web Store page URL (or bare extension id): the signed `.crx`
///   is downloaded from Google's official update endpoint;
/// - a direct https URL to a `.zip`/`.crx` package.
pub async fn install_extension_from_url(
  app_data_dir: &Path,
  url: &str,
) -> Result<BrowserExtensionMeta, String> {
  let trimmed = url.trim();
  if let Some(chrome_id) = parse_web_store_id(trimmed) {
    let bytes = download_package_bytes(&web_store_crx_url(&chrome_id)).await?;
    // Verify Google actually sent the package we asked for.
    if let Some(crx) = parse_crx_package(&bytes)? {
      if let Some(sent_id) = crx.chrome_id {
        if sent_id != chrome_id {
          return Err(format!(
            "Paket yang diunduh tidak cocok dengan ID yang diminta ({sent_id} != {chrome_id})"
          ));
        }
      }
    }
    let source_url = format!("https://chromewebstore.google.com/detail/{chrome_id}");
    return install_extension_package_bytes(
      app_data_dir,
      &format!("{chrome_id}.crx"),
      &bytes,
      Some(&source_url),
    );
  }

  let parsed = url::Url::parse(trimmed).map_err(|_| {
    "URL tidak valid. Tempel URL halaman Chrome Web Store, ID ekstensi, \
     atau URL https langsung ke file .zip/.crx"
      .to_string()
  })?;
  if parsed.scheme() != "https" {
    return Err("Hanya URL https yang diizinkan".to_string());
  }
  if parsed.host_str().map(|h| h.is_empty()).unwrap_or(true) {
    return Err("URL tidak valid".to_string());
  }
  let file_name = parsed
    .path_segments()
    .and_then(|mut segments| segments.next_back())
    .filter(|s| !s.is_empty())
    .unwrap_or("extension.zip")
    .to_string();
  let bytes = download_package_bytes(trimmed).await?;
  install_extension_package_bytes(app_data_dir, &file_name, &bytes, Some(trimmed))
}

/// Read a file inside an extension dir, refusing paths that escape it.
fn read_extension_file(dir: &Path, rel: &str) -> Option<Vec<u8>> {
  let rel_path = Path::new(rel.trim_start_matches('/'));
  if rel_path
    .components()
    .any(|c| !matches!(c, Component::Normal(_)))
  {
    return None;
  }
  std::fs::read(dir.join(rel_path)).ok()
}

fn collect_resources(dir: &Path, budget: &mut usize) -> HashMap<String, String> {
  fn walk(
    base: &Path,
    dir: &Path,
    out: &mut HashMap<String, String>,
    budget: &mut usize,
    depth: usize,
  ) {
    if depth > 6 || *budget == 0 {
      return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
      return;
    };
    for entry in entries.flatten() {
      if *budget == 0 {
        return;
      }
      let path = entry.path();
      let Ok(file_type) = entry.file_type() else {
        continue;
      };
      if file_type.is_symlink() {
        continue;
      }
      if file_type.is_dir() {
        walk(base, &path, out, budget, depth + 1);
        continue;
      }
      let Ok(rel) = path.strip_prefix(base) else {
        continue;
      };
      let rel_str = rel.to_string_lossy().replace('\\', "/");
      let Some(mime) = mime_for_path(&rel_str) else {
        continue;
      };
      let Ok(metadata) = entry.metadata() else {
        continue;
      };
      if metadata.len() > MAX_RESOURCE_BYTES {
        continue;
      }
      let Ok(raw) = std::fs::read(&path) else {
        continue;
      };
      let data_url = format!(
        "data:{mime};base64,{}",
        base64::engine::general_purpose::STANDARD.encode(&raw)
      );
      if data_url.len() > *budget {
        continue;
      }
      *budget -= data_url.len();
      out.insert(rel_str, data_url);
    }
  }
  let mut out = HashMap::new();
  walk(dir, dir, &mut out, budget, 0);
  out
}

/// Build the JS that injects every enabled extension's content scripts into a
/// page. Returns an empty string when nothing is enabled.
///
/// Desktop: used as a webview `initialization_script`. Android: registered
/// with `WebViewCompat.addDocumentStartJavaScript` (plus an `onPageFinished`
/// re-evaluation fallback for parked/restored pages). iOS: an
/// atDocumentStart `WKUserScript`. So `document_start` really runs before
/// page scripts on every platform that supports document-start injection;
/// on older Android WebViews without it, the `onPageFinished` fallback
/// still runs the scripts right after load.

/// Flatten `_locales/<locale>/messages.json` into `{ key: message }` for
/// the `chrome.i18n.getMessage` shim. Named placeholders (`$NAME$`) are
/// pre-substituted with their `content` (usually `$1`, `$2`, ...) so the
/// runtime only has to handle positional substitutions.
fn load_i18n_messages(dir: &Path) -> HashMap<String, String> {
  let manifest = read_extension_file(dir, "manifest.json")
    .and_then(|raw| parse_manifest_json(&raw).ok());
  let default_locale = manifest
    .as_ref()
    .and_then(|m| m.get("default_locale"))
    .and_then(|v| v.as_str())
    .map(|s| s.replace('-', "_").to_ascii_lowercase());
  let locales_dir = dir.join("_locales");
  let Ok(entries) = std::fs::read_dir(&locales_dir) else {
    return HashMap::new();
  };
  // Prefer default_locale, then English, then Indonesian, then anything.
  let mut candidates: Vec<(i32, PathBuf)> = Vec::new();
  for entry in entries.flatten() {
    let path = entry.path();
    if !path.is_dir() {
      continue;
    }
    let name = entry
      .file_name()
      .to_string_lossy()
      .replace('-', "_")
      .to_ascii_lowercase();
    let rank = if Some(&name) == default_locale.as_ref() {
      0
    } else if name == "en" || name.starts_with("en_") {
      1
    } else if name == "id" || name.starts_with("id_") {
      2
    } else {
      3
    };
    candidates.push((rank, path.join("messages.json")));
  }
  candidates.sort_by_key(|(rank, _)| *rank);
  for (_, messages_path) in candidates {
    let Ok(raw) = std::fs::read(&messages_path) else {
      continue;
    };
    if raw.len() > 256 * 1024 {
      continue;
    }
    let Ok(parsed) = serde_json::from_slice::<serde_json::Value>(&raw) else {
      continue;
    };
    let Some(obj) = parsed.as_object() else {
      continue;
    };
    let mut out = HashMap::new();
    let mut total = 0usize;
    for (key, value) in obj {
      let Some(message) = value.get("message").and_then(|m| m.as_str()) else {
        continue;
      };
      let mut text = message.to_string();
      if let Some(placeholders) = value.get("placeholders").and_then(|v| v.as_object()) {
        for (name, spec) in placeholders {
          if let Some(content) = spec.get("content").and_then(|c| c.as_str()) {
            // Placeholder names are case-insensitive in Chrome.
            let needle = format!("${}$", name.to_ascii_lowercase());
            let mut replaced = String::with_capacity(text.len());
            let lower = text.to_ascii_lowercase();
            let mut start = 0usize;
            while let Some(pos) = lower[start..].find(&needle) {
              let abs = start + pos;
              replaced.push_str(&text[start..abs]);
              replaced.push_str(content);
              start = abs + needle.len();
            }
            replaced.push_str(&text[start..]);
            text = replaced;
          }
        }
      }
      total += key.len() + text.len();
      if total > 128 * 1024 {
        break;
      }
      out.insert(key.clone(), text);
    }
    if !out.is_empty() {
      return out;
    }
  }
  HashMap::new()
}

/// Manifest handed to the popup/content shims for
/// `chrome.runtime.getManifest()`, capped at 128 KiB serialized; huge
/// manifests (long `web_accessible_resources` lists etc.) fall back to the
/// fields extension code realistically reads.
fn capped_manifest_value(
  manifest: Option<&serde_json::Value>,
  meta: &BrowserExtensionMeta,
) -> serde_json::Value {
  match manifest {
    Some(value)
      if serde_json::to_string(value).map(|s| s.len()).unwrap_or(usize::MAX) <= 128 * 1024 =>
    {
      value.clone()
    }
    _ => serde_json::json!({
      "name": meta.name,
      "version": meta.version,
      "description": meta.description,
      "manifest_version": meta.manifest_version,
    }),
  }
}

pub fn build_extension_runtime_js(app_data_dir: &Path) -> String {
  let root = extensions_root(app_data_dir);
  let mut payload: Vec<serde_json::Value> = Vec::new();
  let mut payload_budget = MAX_RUNTIME_PAYLOAD_BYTES;
  let mut resource_budget = MAX_RESOURCE_TOTAL_BYTES;

  for meta in list_extensions(app_data_dir) {
    if !meta.enabled {
      continue;
    }
    // Enabled popup/options-only extensions (no content scripts) still get
    // a minimal payload entry below: the runtime's popup->content dispatch
    // helper must exist on the account page even when nothing is injected.
    let dir = root.join(&meta.id);
    let mut scripts: Vec<serde_json::Value> = Vec::new();
    for script in &meta.content_scripts {
      let mut js_files: Vec<serde_json::Value> = Vec::new();
      for path in &script.js {
        let Some(raw) = read_extension_file(&dir, path) else {
          continue;
        };
        if raw.len() as u64 > MAX_SCRIPT_BYTES || raw.len() > payload_budget {
          continue;
        }
        let Ok(code) = String::from_utf8(raw) else {
          continue;
        };
        payload_budget -= code.len();
        js_files.push(serde_json::json!({ "path": path, "code": code }));
      }
      let mut css_files: Vec<serde_json::Value> = Vec::new();
      for path in &script.css {
        let Some(raw) = read_extension_file(&dir, path) else {
          continue;
        };
        if raw.len() as u64 > MAX_SCRIPT_BYTES || raw.len() > payload_budget {
          continue;
        }
        let Ok(code) = String::from_utf8(raw) else {
          continue;
        };
        payload_budget -= code.len();
        css_files.push(serde_json::json!({ "path": path, "code": code }));
      }
      if js_files.is_empty() && css_files.is_empty() {
        continue;
      }
      // Content hash: the runtime's already-injected guard keys on this,
      // so reinstalling/updating an extension re-runs its new code on an
      // already-open (parked) account page instead of being skipped.
      let mut hasher = Sha256::new();
      hasher.update(meta.version.as_bytes());
      // Matching config is part of the hash: changing only
      // exclude/run_at/all_frames/match_* on update must re-run too.
      for pattern in script
        .matches
        .iter()
        .chain(script.exclude_matches.iter())
        .chain(script.include_globs.iter())
        .chain(script.exclude_globs.iter())
      {
        hasher.update(pattern.as_bytes());
        hasher.update(b"\0");
      }
      hasher.update(script.run_at.as_bytes());
      hasher.update([
        script.all_frames as u8,
        script.match_about_blank as u8,
        script.match_origin_as_fallback as u8,
      ]);
      for file in js_files.iter().chain(css_files.iter()) {
        if let Some(code) = file.get("code").and_then(|c| c.as_str()) {
          hasher.update(code.as_bytes());
          hasher.update(b"\0");
        }
      }
      let digest = hasher.finalize();
      let hash: String = digest[..6].iter().map(|b| format!("{b:02x}")).collect();
      scripts.push(serde_json::json!({
        "matches": script.matches,
        "excludeMatches": script.exclude_matches,
        "includeGlobs": script.include_globs,
        "excludeGlobs": script.exclude_globs,
        "runAt": script.run_at,
        "allFrames": script.all_frames,
        "matchAboutBlank": script.match_about_blank,
        "matchOriginAsFallback": script.match_origin_as_fallback,
        "hash": hash,
        "js": js_files,
        "css": css_files,
      }));
    }
    let resources = if scripts.is_empty() {
      HashMap::new()
    } else {
      collect_resources(&dir, &mut resource_budget)
    };
    // Fuller getManifest() in content scripts, capped like the panel's and
    // charged against the payload budget; if it no longer fits, the
    // minimal fallback manifest is used instead of dropping scripts.
    let manifest = read_extension_file(&dir, "manifest.json")
      .and_then(|raw| parse_manifest_json(&raw).ok());
    let mut manifest_value = capped_manifest_value(manifest.as_ref(), &meta);
    let manifest_len = serde_json::to_string(&manifest_value)
      .map(|s| s.len())
      .unwrap_or(usize::MAX);
    if manifest_len > payload_budget {
      manifest_value = capped_manifest_value(None, &meta);
    } else {
      payload_budget -= manifest_len;
    }
    payload.push(serde_json::json!({
      "id": meta.id,
      "chromeId": meta.chrome_id,
      "name": meta.name,
      "version": meta.version,
      "manifestVersion": meta.manifest_version,
      "manifest": manifest_value,
      "scripts": scripts,
      "resources": resources,
      "messages": load_i18n_messages(&dir),
    }));
  }

  if payload.is_empty() {
    return String::new();
  }
  let data = serde_json::to_string(&payload).unwrap_or_else(|_| "[]".to_string());
  // Keep the payload safe even if it is ever embedded in an HTML script tag.
  let data = data.replace("</", "<\\/");
  EXTENSION_RUNTIME_JS.replace("__MAAM_EXT_DATA__", &data)
}

/// Extension runtime for the mobile account WebView, delivered on its own
/// channel (`extension_script`) so Android can register it as a
/// document-start script and iOS as an atDocumentStart user script.
/// `None` when no extension is enabled.
#[cfg(mobile)]
pub fn extension_script_option(app_data_dir: &Path) -> Option<String> {
  let ext_js = build_extension_runtime_js(app_data_dir);
  if ext_js.is_empty() {
    None
  } else {
    Some(ext_js)
  }
}

/// Absolute path of the extensions root (`<app_data_dir>/browser-extensions`).
/// Passed to the Android account activity so its puzzle panel/popup serves
/// files from exactly the storage this module manages — the native side
/// never guesses where Tauri put the app data dir.
pub fn extensions_root_path(app_data_dir: &Path) -> String {
  extensions_root(app_data_dir).to_string_lossy().to_string()
}

/// JSON array describing every installed extension for the Android account
/// toolbar's puzzle panel: identity, enabled state, icon, popup/options
/// page, i18n messages and the manifest (for the popup shim's
/// `chrome.runtime.getManifest()`). Popup/options paths are re-derived
/// from `manifest.json` when the stored meta predates popup support, so
/// extensions installed before this feature still open their popup.
/// This reads the same `meta.json` + installed folders as the manager UI;
/// there is no second source of truth.
pub fn build_extension_panel_json(app_data_dir: &Path) -> String {
  let root = extensions_root(app_data_dir);
  let mut items: Vec<serde_json::Value> = Vec::new();
  for meta in list_extensions(app_data_dir) {
    let dir = root.join(&meta.id);
    let manifest = read_extension_file(&dir, "manifest.json")
      .and_then(|raw| parse_manifest_json(&raw).ok());
    let popup_path = meta
      .popup_path
      .clone()
      .or_else(|| manifest.as_ref().and_then(parse_popup_path));
    let options_path = meta
      .options_path
      .clone()
      .or_else(|| manifest.as_ref().and_then(parse_options_path));
    let default_title = manifest.as_ref().and_then(parse_default_title);
    // Re-derive background/homepage from the manifest too: metas written
    // before these fields existed must still describe their background to
    // the native broker (which loads backgroundScripts/backgroundPage into
    // its hidden WebView) and warn honestly in the popup panel. Fall back
    // to the meta's stored declaration if the manifest is unreadable.
    let background = manifest.as_ref().and_then(parse_background).or_else(|| {
      meta.background_kind.as_deref().map(|kind| BackgroundInfo {
        kind: match kind {
          "service_worker" => "service_worker",
          "scripts" => "scripts",
          _ => "page",
        },
        scripts: meta.background_scripts.clone(),
        page: meta.background_page.clone(),
        background_type: meta.background_type.clone(),
        persistent: meta.background_persistent,
      })
    });
    let homepage_url = parse_homepage_url(manifest.as_ref(), meta.source_url.as_deref());
    // Legacy metas carry `background_unsupported`; the Android broker runs
    // a background subset now, so always present the current code.
    let warnings = normalize_warnings(&meta.warnings, background.is_some());
    let manifest_value = capped_manifest_value(manifest.as_ref(), &meta);
    items.push(serde_json::json!({
      "id": meta.id,
      "chromeId": meta.chrome_id,
      "name": meta.name,
      "version": meta.version,
      "description": meta.description,
      "enabled": meta.enabled,
      "manifestVersion": meta.manifest_version,
      "iconDataUrl": meta.icon_data_url,
      "popupPath": popup_path,
      "optionsPath": options_path,
      "defaultTitle": default_title,
      "hasContentScripts": !meta.content_scripts.is_empty(),
      "contentScriptMatches": meta.content_scripts.iter()
        .flat_map(|cs| cs.matches.iter().cloned()).collect::<Vec<_>>(),
      "hasBackground": background.is_some(),
      "backgroundKind": background.as_ref().map(|b| b.kind),
      "backgroundScripts": background.as_ref().map(|b| b.scripts.clone()).unwrap_or_default(),
      "backgroundPage": background.as_ref().and_then(|b| b.page.clone()),
      "backgroundType": background.as_ref().and_then(|b| b.background_type.clone()),
      "backgroundPersistent": background.as_ref().and_then(|b| b.persistent),
      "homepageUrl": homepage_url,
      "warnings": warnings,
      "messages": load_i18n_messages(&dir),
      "manifest": manifest_value,
    }));
  }
  serde_json::to_string(&items).unwrap_or_else(|_| "[]".to_string())
}

const EXTENSION_RUNTIME_JS: &str = r#"
(() => {
  let EXTS = __MAAM_EXT_DATA__;

  // ---- Native broker bridge (Android) ----
  // Kotlin exposes window.__maamExtNative.post(envelopeJson):String before
  // document-start scripts run. Capture it into this closure and delete the
  // window property immediately so page scripts cannot casually use the
  // broker. Desktop/iOS have no bridge: everything below falls back to
  // same-page messaging/ports and per-origin localStorage storage.
  function captureBridge(win) {
    try {
      const bridge = win.__maamExtNative;
      if (bridge) {
        try { delete win.__maamExtNative; } catch (_) {}
        try { if (win.__maamExtNative) win.__maamExtNative = undefined; } catch (_) {}
        if (typeof bridge.post === 'function') return bridge;
      }
    } catch (_) {}
    return null;
  }
  let nativeBridge = captureBridge(window);
  if (!Array.isArray(EXTS) || EXTS.length === 0) return;

  // Shared registry root. When this runtime also runs inside a same-origin
  // subframe (Android document-start injection is per-frame), reuse the
  // top frame's root so listeners/ports/pending requests registered from
  // any frame are reachable by the native delivery handlers on the top
  // window. Cross-origin frames cannot see the parent root and get their
  // own (native evaluateJavascript only reaches the top frame anyway).
  function findSharedRoot() {
    let win = window;
    for (let i = 0; i < 10; i++) {
      try {
        if (win.__maamBrowserExtensions) {
          return { root: win.__maamBrowserExtensions, owner: win };
        }
      } catch (_) { return null; }
      let parent = null;
      try { parent = win.parent; } catch (_) { return null; }
      if (!parent || parent === win) return null;
      win = parent;
    }
    return null;
  }
  const foundRoot = findSharedRoot();
  const rootIsShared = !!(foundRoot && foundRoot.owner !== window);
  const root = foundRoot ? foundRoot.root : (window.__maamBrowserExtensions = {});

  // Reinjection into the same document (parked page re-evaluation, updated
  // payload): the bridge property was deleted by the first run, so hand the
  // new payload to the first closure, which still holds the bridge.
  if (foundRoot && foundRoot.owner === window &&
      typeof root.__maamUpdatePayload === 'function') {
    root.__maamUpdatePayload(EXTS, nativeBridge);
    return;
  }
  if (!root.__maamOwnerWindow) root.__maamOwnerWindow = window;

  const REGISTRIES = [
    'listeners', 'messageExternalListeners',
    'connectListeners', 'connectExternalListeners',
    'storageListeners', 'alarmListeners',
    'installedListeners', 'startupListeners', 'suspendListeners',
    'actionClickedListeners',
    'tabsCreatedListeners', 'tabsUpdatedListeners',
    'tabsActivatedListeners', 'tabsRemovedListeners',
  ];
  root.injected = root.injected || Object.create(null);
  if (!root.scheduled) root.scheduled = new Set();
  for (const name of REGISTRIES) {
    root[name] = root[name] || Object.create(null);
    // Normalize entries from an older runtime version (bare functions).
    for (const extId of Object.keys(root[name])) {
      root[name][extId] = (root[name][extId] || []).map((entry) =>
        typeof entry === 'function' ? { fn: entry, owner: null, env: null, shim: null } : entry);
    }
  }
  if (!root.ports) root.ports = new Map();
  if (!root.pending) root.pending = new Map();
  root.responses = root.responses || Object.create(null);
  if (!root.nextId) root.nextId = 1;
  if (!root.frameIds) root.frameIds = new WeakMap();
  if (!root.docIds) root.docIds = new WeakMap();
  if (!root.nextFrameId) root.nextFrameId = 1;
  if (!root.nextDocId) root.nextDocId = 1;
  if (!root.observedDocs) root.observedDocs = new WeakSet();
  if (!root.observedFrameElements) root.observedFrameElements = new WeakSet();
  if (!root.historyHookedWindows) root.historyHookedWindows = new WeakSet();
  if (!root.chromeHookedWindows) root.chromeHookedWindows = new WeakSet();
  if (!root.urlChangeHandlers) root.urlChangeHandlers = new Map();
  if (!root.seeded) root.seeded = new Set();
  root.fallbackAlarms = root.fallbackAlarms || Object.create(null);
  if (!root.alarmTimers) root.alarmTimers = new Map();
  root.actionState = root.actionState || Object.create(null);
  root.uninstallUrls = root.uninstallUrls || Object.create(null);
  if (!root.currentChromeByWindow) root.currentChromeByWindow = new WeakMap();
  if (!root.originalChromeByWindow) root.originalChromeByWindow = new WeakMap();
  root.currentChrome = root.currentChrome || null;
  root.onUrlChange = function () {
    for (const handler of Array.from(root.urlChangeHandlers.values())) {
      try { handler(); } catch (_) {}
    }
  };

  const RECEIVING_END = 'Could not establish connection. Receiving end does not exist.';

  function isTop(win) {
    try { return win === win.top; } catch (_) { return false; }
  }
  function frameIdFor(win) {
    if (isTop(win)) return 0;
    let id = root.frameIds.get(win);
    if (!id) { id = root.nextFrameId++; root.frameIds.set(win, id); }
    return id;
  }
  function docIdFor(doc) {
    let id = root.docIds.get(doc);
    if (!id) { id = root.nextDocId++; root.docIds.set(doc, id); }
    return id;
  }
  function envFor(win, ownerKey) {
    return { win, ownerKey: ownerKey || null, shim: null };
  }
  function findExt(id) {
    return EXTS.find((e) => e.id === id || (e.chromeId && e.chromeId === id)) || null;
  }
  function genId(prefix) {
    return prefix + '-' + (root.nextId++) + '-' +
      Math.random().toString(36).slice(2, 10);
  }
  function clone(value) {
    if (value === undefined) return undefined;
    try { return JSON.parse(JSON.stringify(value)); } catch (_) { return value; }
  }
  function parseJsonArg(value, fallback) {
    if (typeof value === 'string') {
      try { return JSON.parse(value); } catch (_) { return fallback; }
    }
    return value === undefined ? fallback : value;
  }
  function senderFor(ext, env) {
    let href = '';
    let title = '';
    let origin = '';
    try { href = env.win.location.href; } catch (_) {}
    try { origin = env.win.location.origin; } catch (_) {}
    try { title = env.win.document.title || ''; } catch (_) {}
    return {
      id: ext.chromeId || ext.id,
      url: href,
      origin,
      frameId: frameIdFor(env.win),
      tab: { id: 1, windowId: 1, index: 0, active: true, url: href, title },
    };
  }

  // ---- Native envelope plumbing ----
  // Envelope: {v:1, extId, context:'content', type, requestId?, payload}.
  // post() answers synchronously with a JSON string, usually
  // {ok:true, result:...} or {ok:false, error:'...'}; async message
  // responses arrive via window.__maamExtDeliver(requestId, payloadJson).
  function nativePost(extId, type, payload, requestId) {
    if (!nativeBridge) return null;
    const envelope = { v: 1, extId, context: 'content', type, payload: payload || {} };
    if (requestId) envelope.requestId = requestId;
    let raw;
    try {
      raw = nativeBridge.post(JSON.stringify(envelope));
    } catch (err) {
      return { ok: false, error: String((err && err.message) || err) };
    }
    if (raw == null || raw === '') return { ok: true };
    if (typeof raw === 'string') {
      try { return JSON.parse(raw); } catch (_) { return { ok: true, result: raw }; }
    }
    if (typeof raw === 'object') return raw;
    return { ok: true, result: raw };
  }
  function respError(resp) {
    if (!resp || typeof resp !== 'object') return null;
    if (resp.ok === false) {
      const err = resp.error;
      return String((err && err.message) || err || 'Native extension broker error');
    }
    return null;
  }
  function respResult(resp, keys) {
    if (!resp || typeof resp !== 'object') return undefined;
    if ('result' in resp) return resp.result;
    for (const key of keys || []) {
      if (key in resp) return resp[key];
    }
    // Bare result object (no ok envelope) vs {ok:true} with no payload.
    return resp.ok === true ? undefined : resp;
  }
  function registerNative(ext) {
    if (!nativeBridge) return;
    const count = (name) => (root[name][ext.id] || []).length;
    let url = '';
    try { url = window.location.href; } catch (_) {}
    nativePost(ext.id, 'register', {
      onMessage: count('listeners'),
      onConnect: count('connectListeners'),
      onMessageExternal: count('messageExternalListeners'),
      onConnectExternal: count('connectExternalListeners'),
      url,
      frameId: frameIdFor(window),
      isTop: isTop(window),
    });
  }

  // Chrome-style callback/promise + runtime.lastError handling: with a
  // callback, lastError is set for the callback and the promise resolves;
  // without one, errors reject (MV3 behavior).
  function callbackPromise(runtime, callback, executor) {
    return new Promise((resolve, reject) => {
      let settled = false;
      const settle = (value, error) => {
        if (settled) return;
        settled = true;
        if (typeof callback === 'function') {
          runtime.lastError = error ? { message: error } : null;
          queueMicrotask(() => {
            try { callback(value); } catch (_) {}
            runtime.lastError = null;
          });
          resolve(value);
        } else if (error) {
          runtime.lastError = { message: error };
          reject(new Error(error));
        } else {
          runtime.lastError = null;
          resolve(value);
        }
      };
      executor(settle);
    });
  }
  function finish(runtime, callback, value, error) {
    return callbackPromise(runtime, callback, (settle) => settle(value, error || null));
  }
  function splitCallback(args) {
    const list = Array.prototype.slice.call(args);
    let callback = null;
    if (typeof list[list.length - 1] === 'function') callback = list.pop();
    return { args: list, callback };
  }

  // ---- window.chrome / window.browser exposure ----
  // Content scripts receive the shim as a function parameter, but many read
  // the bare/window global instead. Expose the currently-executing
  // extension's shim per window without permanently clobbering a
  // page-provided value.
  function hookChrome(win) {
    if (root.chromeHookedWindows.has(win)) return;
    root.chromeHookedWindows.add(win);
    for (const name of ['chrome', 'browser']) {
      try {
        const descriptor = Object.getOwnPropertyDescriptor(win, name);
        if (descriptor && !descriptor.configurable) continue;
        const originals = root.originalChromeByWindow.get(win) || {};
        originals[name] = win[name];
        root.originalChromeByWindow.set(win, originals);
        Object.defineProperty(win, name, {
          configurable: true,
          enumerable: true,
          get() {
            const current = root.currentChromeByWindow.get(win);
            if (current) return current;
            const stored = root.originalChromeByWindow.get(win) || {};
            return stored[name];
          },
          set(value) {
            const stored = root.originalChromeByWindow.get(win) || {};
            stored[name] = value;
            root.originalChromeByWindow.set(win, stored);
          },
        });
      } catch (_) {}
    }
  }
  function withChrome(shim, env, fn) {
    const win = env && env.win ? env.win : window;
    hookChrome(win);
    const previous = root.currentChrome;
    const previousForWin = root.currentChromeByWindow.get(win);
    root.currentChrome = shim;
    if (shim) root.currentChromeByWindow.set(win, shim);
    try {
      return fn();
    } finally {
      root.currentChrome = previous;
      if (previousForWin) root.currentChromeByWindow.set(win, previousForWin);
      else root.currentChromeByWindow.delete(win);
    }
  }

  // ---- Listener registries ----
  function registryEntries(name, extId) {
    return root[name][extId] || (root[name][extId] = []);
  }
  function makeRegistryEvent(ext, env, registryName, options) {
    const opts = options || {};
    return {
      addListener(fn) {
        if (typeof fn !== 'function') return;
        const entries = registryEntries(registryName, ext.id);
        const exists = entries.some((e) => e.fn === fn && (e.area || null) === (opts.area || null));
        if (!exists) {
          entries.push({
            fn, owner: env.ownerKey, env, shim: env.shim, area: opts.area || null,
          });
          if (opts.onChange) opts.onChange();
        }
      },
      removeListener(fn) {
        const entries = registryEntries(registryName, ext.id);
        const idx = entries.findIndex((e) => e.fn === fn && (e.area || null) === (opts.area || null));
        if (idx >= 0) {
          entries.splice(idx, 1);
          if (opts.onChange) opts.onChange();
        }
      },
      hasListener(fn) {
        return registryEntries(registryName, ext.id).some((e) => e.fn === fn);
      },
      hasListeners() {
        return registryEntries(registryName, ext.id).length > 0;
      },
    };
  }
  // Remove everything a previous run of the same script slot registered, so
  // SPA re-injection / extension update does not duplicate listeners/ports.
  function removeOwnerListeners(ownerKey) {
    if (!ownerKey) return;
    const touchedExts = new Set();
    for (const name of REGISTRIES) {
      for (const extId of Object.keys(root[name])) {
        const before = root[name][extId].length;
        root[name][extId] = root[name][extId].filter((e) => e.owner !== ownerKey);
        if (root[name][extId].length !== before &&
            (name === 'listeners' || name === 'connectListeners' ||
             name === 'messageExternalListeners' || name === 'connectExternalListeners')) {
          touchedExts.add(extId);
        }
      }
    }
    for (const record of Array.from(root.ports.values())) {
      if (record.owner === ownerKey) disconnectRecord(record);
    }
    for (const extId of touchedExts) {
      const ext = findExt(extId);
      if (ext) registerNative(ext);
    }
  }
  function dispatchRegistry(registryName, ext, args, filter) {
    const entries = registryEntries(registryName, ext.id).slice();
    for (const entry of entries) {
      if (filter && !filter(entry)) continue;
      try {
        const env = entry.env || envFor(window, null);
        const shim = entry.shim || makeChrome(ext, env);
        withChrome(shim, env, () => entry.fn.apply(null, args));
      } catch (err) {
        console.warn('[Multi Muse extension]', ext.name, registryName, 'listener error', err);
      }
    }
  }

  // ---- Storage ----
  function storageWindow() {
    try {
      const owner = root.__maamOwnerWindow;
      if (owner && owner.localStorage) return owner;
    } catch (_) {}
    return window;
  }
  function legacyNs(extId, area) {
    return '__maam_ext_storage__' + area + '__' + extId;
  }
  function legacyRead(extId, area) {
    try {
      const parsed = JSON.parse(
        storageWindow().localStorage.getItem(legacyNs(extId, area)) || '{}');
      return parsed && typeof parsed === 'object' ? parsed : {};
    } catch (_) {
      return {};
    }
  }
  // One-time migration: older builds kept storage in per-origin
  // localStorage (sync aliased local). Seed the native shared store from
  // it; the broker only applies the seed when its store is still empty.
  // Legacy keys are removed and a flag set so a later storage.clear()
  // cannot resurrect stale data on the next page load.
  function seedLegacyStorage(ext) {
    if (!nativeBridge || root.seeded.has(ext.id)) return;
    root.seeded.add(ext.id);
    const flagKey = '__maam_ext_seeded__' + ext.id;
    try {
      if (storageWindow().localStorage.getItem(flagKey)) return;
    } catch (_) {}
    const legacy = {
      local: legacyRead(ext.id, 'local'),
      // sync used to alias the local area, so it seeds from the same data.
      sync: legacyRead(ext.id, 'local'),
      session: legacyRead(ext.id, 'session'),
    };
    let allOk = true;
    for (const area of ['local', 'sync', 'session']) {
      if (Object.keys(legacy[area]).length === 0) continue;
      const resp = nativePost(ext.id, 'storageSeed', {
        area, areaName: area, items: legacy[area],
      });
      if (!resp || respError(resp)) allOk = false;
    }
    if (allOk) {
      try {
        const ls = storageWindow().localStorage;
        ls.removeItem(legacyNs(ext.id, 'local'));
        ls.removeItem(legacyNs(ext.id, 'session'));
        ls.setItem(flagKey, '1');
      } catch (_) {}
    }
  }
  function dispatchStorageChanged(extId, changes, areaName) {
    const ext = findExt(extId);
    if (!ext || !changes || Object.keys(changes).length === 0) return;
    dispatchRegistry('storageListeners', ext, [clone(changes), areaName],
      (entry) => !entry.area || entry.area === areaName);
  }
  function pickKeys(all, keys) {
    const result = {};
    if (keys == null) return clone(all) || {};
    if (typeof keys === 'string') {
      if (keys in all) result[keys] = clone(all[keys]);
    } else if (Array.isArray(keys)) {
      for (const k of keys) if (k in all) result[k] = clone(all[k]);
    } else if (typeof keys === 'object') {
      for (const k of Object.keys(keys)) {
        result[k] = k in all ? clone(all[k]) : keys[k];
      }
    }
    return result;
  }
  function makeStorageArea(ext, env, area, runtime) {
    const readAll = () => legacyRead(ext.id, area);
    const writeAll = (obj) => {
      try {
        storageWindow().localStorage.setItem(legacyNs(ext.id, area), JSON.stringify(obj));
      } catch (_) {}
    };
    const nativeGetAll = () => {
      seedLegacyStorage(ext);
      const resp = nativePost(ext.id, 'storageGet', {
        area, areaName: area, keys: null,
      });
      const error = respError(resp);
      if (error) return { error };
      const all = respResult(resp, ['items', 'value', 'data', 'storage']);
      return { all: all && typeof all === 'object' ? all : {} };
    };
    const readonlyError = area === 'managed'
      ? 'storage.managed is read-only' : null;
    return {
      QUOTA_BYTES: area === 'sync' ? 102400 : 10485760,
      QUOTA_BYTES_PER_ITEM: area === 'sync' ? 8192 : undefined,
      MAX_ITEMS: area === 'sync' ? 512 : undefined,
      get(keys, callback) {
        if (typeof keys === 'function') { callback = keys; keys = null; }
        if (nativeBridge) {
          seedLegacyStorage(ext);
          const resp = nativePost(ext.id, 'storageGet', {
            area, areaName: area, keys: keys === undefined ? null : keys,
          });
          const error = respError(resp);
          if (error) {
            // No managed-storage policy in this subset: empty, not error.
            if (area === 'managed') return finish(runtime, callback, {});
            return finish(runtime, callback, undefined, error);
          }
          const all = respResult(resp, ['items', 'value', 'data', 'storage']);
          return finish(runtime, callback,
            pickKeys(all && typeof all === 'object' ? all : {}, keys));
        }
        return finish(runtime, callback, pickKeys(readAll(), keys));
      },
      set(items, callback) {
        if (readonlyError) return finish(runtime, callback, undefined, readonlyError);
        if (!items || typeof items !== 'object' || Array.isArray(items)) {
          return finish(runtime, callback, undefined, 'storage.set requires an object');
        }
        if (nativeBridge) {
          seedLegacyStorage(ext);
          const resp = nativePost(ext.id, 'storageSet', {
            area, areaName: area, items,
          });
          // Native broadcasts storageChanged to every context (including
          // this one); do not also fire locally or listeners run twice.
          return finish(runtime, callback, undefined, respError(resp));
        }
        const all = readAll();
        const changes = {};
        for (const k of Object.keys(items)) {
          changes[k] = { oldValue: clone(all[k]), newValue: clone(items[k]) };
          all[k] = items[k];
        }
        writeAll(all);
        dispatchStorageChanged(ext.id, changes, area);
        return finish(runtime, callback, undefined);
      },
      remove(keys, callback) {
        if (readonlyError) return finish(runtime, callback, undefined, readonlyError);
        const list = Array.isArray(keys) ? keys : [keys];
        if (nativeBridge) {
          seedLegacyStorage(ext);
          const resp = nativePost(ext.id, 'storageRemove', {
            area, areaName: area, keys: list,
          });
          return finish(runtime, callback, undefined, respError(resp));
        }
        const all = readAll();
        const changes = {};
        for (const k of list) {
          if (k in all) {
            changes[k] = { oldValue: clone(all[k]), newValue: undefined };
            delete all[k];
          }
        }
        writeAll(all);
        dispatchStorageChanged(ext.id, changes, area);
        return finish(runtime, callback, undefined);
      },
      clear(callback) {
        if (readonlyError) return finish(runtime, callback, undefined, readonlyError);
        if (nativeBridge) {
          seedLegacyStorage(ext);
          const resp = nativePost(ext.id, 'storageClear', { area, areaName: area });
          return finish(runtime, callback, undefined, respError(resp));
        }
        const all = readAll();
        const changes = {};
        for (const k of Object.keys(all)) {
          changes[k] = { oldValue: clone(all[k]), newValue: undefined };
        }
        writeAll({});
        dispatchStorageChanged(ext.id, changes, area);
        return finish(runtime, callback, undefined);
      },
      getBytesInUse(keys, callback) {
        if (typeof keys === 'function') { callback = keys; keys = null; }
        let all;
        if (nativeBridge) {
          const got = nativeGetAll();
          if (got.error) return finish(runtime, callback, undefined, got.error);
          all = got.all;
        } else {
          all = readAll();
        }
        let size = 0;
        try { size = JSON.stringify(pickKeys(all, keys)).length; } catch (_) {}
        return finish(runtime, callback, size);
      },
      setAccessLevel(options, callback) {
        if (nativeBridge) {
          nativePost(ext.id, 'storageSetAccessLevel', {
            area, areaName: area,
            accessLevel: options && options.accessLevel,
          });
        }
        return finish(runtime, callback, undefined);
      },
      onChanged: makeRegistryEvent(ext, env, 'storageListeners', { area }),
    };
  }

  // ---- Messaging ----
  // respond(hasListener, response); first sendResponse / returned promise
  // wins, returning true keeps the channel open (Chrome semantics).
  function dispatchMessage(ext, message, sender, respond, external) {
    const entries = registryEntries(
      external ? 'messageExternalListeners' : 'listeners', ext.id).slice();
    if (entries.length === 0) {
      respond(false, undefined);
      return;
    }
    let settled = false;
    let keepOpen = false;
    const done = (value) => {
      if (settled) return;
      settled = true;
      respond(true, value);
    };
    for (const entry of entries) {
      try {
        const env = entry.env || envFor(window, null);
        const shim = entry.shim || makeChrome(ext, env);
        const returned = withChrome(shim, env, () => entry.fn(message, sender, done));
        if (returned === true) keepOpen = true;
        if (returned && typeof returned.then === 'function') {
          keepOpen = true;
          returned.then(done, () => done(undefined));
        }
      } catch (err) {
        console.warn('[Multi Muse extension]', ext.name, 'onMessage listener error', err);
      }
      if (settled) break;
    }
    if (!settled && !keepOpen) done(undefined);
  }
  function sendMessageRouted(ext, env, runtime, target, message, callback, extra) {
    if (!nativeBridge) {
      // Desktop/iOS fallback: deliver to this page's own listeners. (Real
      // Chrome never delivers runtime.sendMessage to content scripts; the
      // broker path above is the faithful one.)
      return callbackPromise(runtime, callback, (settle) => {
        dispatchMessage(ext, clone(message), senderFor(ext, env),
          (hasListener, response) => {
            if (hasListener) settle(response, null);
            else settle(undefined, RECEIVING_END);
          }, false);
      });
    }
    return callbackPromise(runtime, callback, (settle) => {
      const requestId = genId('msg');
      root.pending.set(requestId, { settle, extId: ext.id });
      const payload = Object.assign(
        { target, message: message === undefined ? null : message, sender: senderFor(ext, env) }, extra || {});
      const resp = nativePost(ext.id, 'sendMessage', payload, requestId);
      const error = respError(resp);
      if (error) {
        root.pending.delete(requestId);
        settle(undefined, error);
        return;
      }
      // A broker may also answer synchronously when it already knows there
      // is no receiver (or has a cached response); otherwise the answer
      // arrives via __maamExtDeliver.
      if (resp && typeof resp === 'object' && resp.async !== true &&
          ('response' in resp || resp.hasListener === false)) {
        root.pending.delete(requestId);
        if (resp.hasListener === false) settle(undefined, RECEIVING_END);
        else settle(resp.hasResponse === false ? undefined : resp.response, null);
      }
    });
  }

  // ---- Ports ----
  function makePortRecord(ext, env, portId, name, sender, kind) {
    const record = {
      extId: ext.id, portId, owner: env.ownerKey, kind,
      peer: null, msgListeners: [], discListeners: [], pendingMessages: [],
      disconnected: false, disconnectFired: false, port: null,
    };
    const portEvent = (list, isMessage) => ({
      addListener(fn) {
        if (typeof fn === 'function' && !list.some((e) => e.fn === fn)) {
          list.push({ fn, env, shim: env.shim });
          // Messages posted before the first listener attached (e.g.
          // immediately after connect(), before onConnect ran) are
          // queued by Chrome, not dropped.
          if (isMessage && record.pendingMessages.length > 0) {
            const queued = record.pendingMessages.splice(0);
            for (const queuedMessage of queued) {
              deliverPortMessage(record, queuedMessage);
            }
          }
        }
      },
      removeListener(fn) {
        const idx = list.findIndex((e) => e.fn === fn);
        if (idx >= 0) list.splice(idx, 1);
      },
      hasListener(fn) { return list.some((e) => e.fn === fn); },
      hasListeners() { return list.length > 0; },
    });
    record.port = {
      name: name || '',
      sender: sender || undefined,
      error: undefined,
      onMessage: portEvent(record.msgListeners, true),
      onDisconnect: portEvent(record.discListeners),
      postMessage(message) {
        if (record.disconnected) {
          throw new Error('Attempting to use a disconnected port object');
        }
        if (record.kind === 'native') {
          nativePost(ext.id, 'portMessage',
            { portId, message: message === undefined ? null : message });
        } else if (record.peer) {
          deliverPortMessage(record.peer, clone(message));
        }
      },
      disconnect() {
        disconnectRecord(record);
      },
    };
    root.ports.set(portId, record);
    return record;
  }
  function deliverPortMessage(record, message) {
    if (record.disconnected) return;
    if (record.msgListeners.length === 0) {
      record.pendingMessages.push(message);
      return;
    }
    for (const entry of record.msgListeners.slice()) {
      try {
        const env = entry.env || envFor(window, null);
        const shim = entry.shim || env.shim;
        const invoke = () => entry.fn(message, record.port);
        if (shim) withChrome(shim, env, invoke); else invoke();
      } catch (err) {
        console.warn('[Multi Muse extension] port onMessage listener error', err);
      }
    }
  }
  function firePortDisconnect(record, errorMessage) {
    if (record.disconnectFired) return;
    record.disconnectFired = true;
    record.disconnected = true;
    if (errorMessage) record.port.error = { message: errorMessage };
    root.ports.delete(record.portId);
    for (const entry of record.discListeners.slice()) {
      try {
        const env = entry.env || envFor(window, null);
        const shim = entry.shim || env.shim;
        const invoke = () => entry.fn(record.port);
        if (shim) withChrome(shim, env, invoke); else invoke();
      } catch (err) {
        console.warn('[Multi Muse extension] port onDisconnect listener error', err);
      }
    }
  }
  // disconnect() does not fire the caller's own onDisconnect (Chrome rule);
  // the other end is notified through the broker / local peer.
  function disconnectRecord(record) {
    if (record.disconnected) return;
    record.disconnected = true;
    root.ports.delete(record.portId);
    if (record.kind === 'native') {
      nativePost(record.extId, 'portDisconnect', { portId: record.portId });
    } else if (record.peer) {
      firePortDisconnect(record.peer, null);
    }
  }
  function connectRouted(ext, env, runtime, target, name, extra, external) {
    if (!nativeBridge) {
      // Desktop/iOS fallback: loopback pair delivered to this page's
      // onConnect listeners; no listener -> disconnect + lastError, like
      // connecting to an extension with no background.
      const local = makePortRecord(ext, env, genId('port'), name, undefined, 'local');
      const remoteEnv = envFor(env.win, null);
      remoteEnv.shim = env.shim;
      const remote = makePortRecord(
        ext, remoteEnv, genId('port'), name, senderFor(ext, env), 'local');
      local.peer = remote;
      remote.peer = local;
      queueMicrotask(() => {
        const entries = registryEntries(
          external ? 'connectExternalListeners' : 'connectListeners', ext.id).slice();
        if (entries.length === 0) {
          runtime.lastError = { message: RECEIVING_END };
          firePortDisconnect(local, RECEIVING_END);
          runtime.lastError = null;
          return;
        }
        for (const entry of entries) {
          try {
            const entryEnv = entry.env || envFor(window, null);
            const shim = entry.shim || makeChrome(ext, entryEnv);
            withChrome(shim, entryEnv, () => entry.fn(remote.port));
          } catch (err) {
            console.warn('[Multi Muse extension]', ext.name, 'onConnect listener error', err);
          }
        }
      });
      return local.port;
    }
    const portId = genId('port');
    const record = makePortRecord(ext, env, portId, name, undefined, 'native');
    const payload = Object.assign(
      { portId, name: name || '', target, sender: senderFor(ext, env) }, extra || {});
    const resp = nativePost(ext.id, 'connect', payload);
    const error = respError(resp) ||
      (resp && resp.hasListener === false ? RECEIVING_END : null);
    if (error) {
      queueMicrotask(() => {
        runtime.lastError = { message: error };
        firePortDisconnect(record, error);
        runtime.lastError = null;
      });
    }
    return record.port;
  }

  // ---- Alarms / action / tabs (routed when the broker exists) ----
  function dispatchAlarm(extId, alarm) {
    const ext = findExt(extId);
    if (!ext || !alarm) return;
    dispatchRegistry('alarmListeners', ext, [clone(alarm)]);
  }
  function scheduleFallbackAlarm(ext, alarm) {
    const key = ext.id + ':' + alarm.name;
    const existing = root.alarmTimers.get(key);
    if (existing) clearTimeout(existing);
    const delay = Math.max(0, alarm.scheduledTime - Date.now());
    const timer = setTimeout(() => {
      root.alarmTimers.delete(key);
      const store = root.fallbackAlarms[ext.id] || {};
      if (store[alarm.name] !== alarm) return;
      dispatchAlarm(ext.id, alarm);
      if (alarm.periodInMinutes) {
        do {
          alarm.scheduledTime += alarm.periodInMinutes * 60000;
        } while (alarm.scheduledTime <= Date.now());
        scheduleFallbackAlarm(ext, alarm);
      } else {
        delete store[alarm.name];
      }
    }, Math.min(delay, 2147483647));
    root.alarmTimers.set(key, timer);
  }
  function makeAlarms(ext, env, runtime) {
    const store = () => root.fallbackAlarms[ext.id] ||
      (root.fallbackAlarms[ext.id] = Object.create(null));
    return {
      create() {
        const split = splitCallback(arguments);
        let name = '';
        let info = {};
        if (typeof split.args[0] === 'string') {
          name = split.args[0];
          info = split.args[1] || {};
        } else {
          info = split.args[0] || {};
        }
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'alarmsCreate', {
            name, alarmInfo: info, alarm: Object.assign({ name }, info),
          });
          return finish(runtime, split.callback, undefined, respError(resp));
        }
        const alarm = {
          name,
          scheduledTime: info.when ||
            Date.now() + (info.delayInMinutes || 0) * 60000,
          periodInMinutes: info.periodInMinutes || undefined,
        };
        store()[name] = alarm;
        scheduleFallbackAlarm(ext, alarm);
        return finish(runtime, split.callback, undefined);
      },
      get() {
        const split = splitCallback(arguments);
        const name = typeof split.args[0] === 'string' ? split.args[0] : '';
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'alarmsGet', { name });
          const error = respError(resp);
          if (error) return finish(runtime, split.callback, undefined, error);
          return finish(runtime, split.callback,
            respResult(resp, ['alarm', 'value']) || undefined);
        }
        return finish(runtime, split.callback, clone(store()[name]) || undefined);
      },
      getAll(callback) {
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'alarmsGetAll', {});
          const error = respError(resp);
          if (error) return finish(runtime, callback, undefined, error);
          const alarms = respResult(resp, ['alarms', 'value']);
          return finish(runtime, callback, Array.isArray(alarms) ? alarms : []);
        }
        return finish(runtime, callback,
          Object.values(store()).map((a) => clone(a)));
      },
      clear() {
        const split = splitCallback(arguments);
        const name = typeof split.args[0] === 'string' ? split.args[0] : '';
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'alarmsClear', { name });
          const error = respError(resp);
          if (error) return finish(runtime, split.callback, undefined, error);
          const cleared = respResult(resp, ['cleared', 'value']);
          return finish(runtime, split.callback, cleared !== false);
        }
        const existed = name in store();
        delete store()[name];
        const timer = root.alarmTimers.get(ext.id + ':' + name);
        if (timer) clearTimeout(timer);
        return finish(runtime, split.callback, existed);
      },
      clearAll(callback) {
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'alarmsClearAll', {});
          const error = respError(resp);
          if (error) return finish(runtime, callback, undefined, error);
          const cleared = respResult(resp, ['cleared', 'value']);
          return finish(runtime, callback, cleared !== false);
        }
        root.fallbackAlarms[ext.id] = Object.create(null);
        return finish(runtime, callback, true);
      },
      onAlarm: makeRegistryEvent(ext, env, 'alarmListeners'),
    };
  }
  function makeAction(ext, env, runtime) {
    const state = () => root.actionState[ext.id] ||
      (root.actionState[ext.id] = Object.create(null));
    const setter = (method) => function () {
      const split = splitCallback(arguments);
      let details = split.args[0];
      if (method === 'enable' || method === 'disable') {
        details = { tabId: typeof split.args[0] === 'number' ? split.args[0] : undefined };
      } else if (!details || typeof details !== 'object') {
        details = {};
      }
      if (details.imageData) {
        return finish(runtime, split.callback, undefined,
          'chrome.action.setIcon with imageData is not supported in the Multi Muse subset; use path');
      }
      if (method === 'enable' || method === 'disable') {
        state().enabled = method === 'enable';
      }
      if (nativeBridge) {
        const resp = nativePost(ext.id, 'actionSet',
          Object.assign({ action: method, method, details }, details));
        const error = respError(resp);
        if (error) return finish(runtime, split.callback, undefined, error);
      }
      state()[method] = clone(details);
      return finish(runtime, split.callback, undefined);
    };
    const getter = (method, stateKey, fallback) => function () {
      const split = splitCallback(arguments);
      const details = split.args[0] && typeof split.args[0] === 'object'
        ? split.args[0] : {};
      if (nativeBridge) {
        const resp = nativePost(ext.id, 'actionGet',
          Object.assign({ action: method, method, details }, details));
        const error = respError(resp);
        if (error) return finish(runtime, split.callback, undefined, error);
        const value = respResult(resp, ['value', 'text', 'title', 'color', 'popup', 'enabled']);
        if (value !== undefined) return finish(runtime, split.callback, value);
      }
      const stored = state()[stateKey];
      const value = stored && typeof stored === 'object'
        ? (stored.text !== undefined ? stored.text
          : stored.title !== undefined ? stored.title
          : stored.color !== undefined ? stored.color
          : stored.popup !== undefined ? stored.popup : fallback)
        : fallback;
      return finish(runtime, split.callback, value);
    };
    return {
      setBadgeText: setter('setBadgeText'),
      setBadgeBackgroundColor: setter('setBadgeBackgroundColor'),
      setBadgeTextColor: setter('setBadgeTextColor'),
      setTitle: setter('setTitle'),
      setIcon: setter('setIcon'),
      setPopup: setter('setPopup'),
      enable: setter('enable'),
      disable: setter('disable'),
      getBadgeText: getter('getBadgeText', 'setBadgeText', ''),
      getBadgeBackgroundColor: getter('getBadgeBackgroundColor', 'setBadgeBackgroundColor', [0, 0, 0, 0]),
      getTitle: getter('getTitle', 'setTitle', ''),
      getPopup: getter('getPopup', 'setPopup', ''),
      isEnabled() {
        const split = splitCallback(arguments);
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'actionGet',
            { action: 'isEnabled', method: 'isEnabled', details: {} });
          const value = respResult(resp, ['value', 'enabled']);
          if (!respError(resp) && value !== undefined) {
            return finish(runtime, split.callback, !!value);
          }
        }
        return finish(runtime, split.callback, state().enabled !== false);
      },
      onClicked: makeRegistryEvent(ext, env, 'actionClickedListeners'),
    };
  }
  function currentTab(env) {
    let href = '';
    let title = '';
    let status = 'complete';
    try { href = env.win.location.href; } catch (_) {}
    try {
      title = env.win.document.title || '';
      status = env.win.document.readyState === 'complete' ? 'complete' : 'loading';
    } catch (_) {}
    return {
      id: 1, windowId: 1, index: 0, active: true, highlighted: true,
      pinned: false, incognito: false, url: href, title, status,
      favIconUrl: '',
    };
  }
  function makeTabs(ext, env, runtime) {
    const unsupported = (callback, what) => finish(runtime, callback, undefined,
      'chrome.tabs.' + what + ' is not supported in the Multi Muse WebView subset');
    return {
      query(queryInfo, callback) {
        if (typeof queryInfo === 'function') { callback = queryInfo; queryInfo = {}; }
        queryInfo = queryInfo || {};
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'tabsQuery', { queryInfo });
          const error = respError(resp);
          if (error) return finish(runtime, callback, undefined, error);
          const tabs = respResult(resp, ['tabs', 'value']);
          if (Array.isArray(tabs)) return finish(runtime, callback, tabs);
        }
        const tab = currentTab(env);
        let matches = true;
        if (queryInfo.active === false) matches = false;
        if (queryInfo.url) {
          const patterns = Array.isArray(queryInfo.url) ? queryInfo.url : [queryInfo.url];
          try {
            const url = new URL(tab.url);
            matches = matches && patterns.some((p) => matchPattern(p, url));
          } catch (_) { matches = false; }
        }
        return finish(runtime, callback, matches ? [tab] : []);
      },
      get(tabId, callback) {
        if (nativeBridge) {
          const resp = nativePost(ext.id, 'tabsGet', { tabId });
          const error = respError(resp);
          if (error) return finish(runtime, callback, undefined, error);
          const tab = respResult(resp, ['tab', 'value']);
          if (tab) return finish(runtime, callback, tab);
        }
        if (tabId === 1) return finish(runtime, callback, currentTab(env));
        return finish(runtime, callback, undefined, 'No tab with id: ' + tabId);
      },
      getCurrent(callback) {
        return finish(runtime, callback, currentTab(env));
      },
      sendMessage(tabId, message, options, callback) {
        if (typeof options === 'function') { callback = options; options = null; }
        return sendMessageRouted(ext, env, runtime, 'content', message, callback, {
          tabId,
          frameId: options && options.frameId !== undefined ? options.frameId : undefined,
        });
      },
      connect(tabId, connectInfo) {
        const name = connectInfo && connectInfo.name ? connectInfo.name : '';
        return connectRouted(ext, env, runtime, 'content', name, { tabId }, false);
      },
      create(createProperties, callback) {
        if (!nativeBridge) return unsupported(callback, 'create');
        const resp = nativePost(ext.id, 'tabsCreate', { createProperties });
        const error = respError(resp);
        if (error) return finish(runtime, callback, undefined, error);
        return finish(runtime, callback, respResult(resp, ['tab', 'value']));
      },
      update() {
        const split = splitCallback(arguments);
        if (!nativeBridge) return unsupported(split.callback, 'update');
        const tabId = typeof split.args[0] === 'number' ? split.args[0] : 1;
        const updateProperties = split.args[split.args.length - 1] || {};
        const resp = nativePost(ext.id, 'tabsUpdate', { tabId, updateProperties });
        const error = respError(resp);
        if (error) return finish(runtime, split.callback, undefined, error);
        return finish(runtime, split.callback, respResult(resp, ['tab', 'value']));
      },
      remove(tabIds, callback) {
        if (!nativeBridge) return unsupported(callback, 'remove');
        const resp = nativePost(ext.id, 'tabsRemove', { tabIds });
        return finish(runtime, callback, undefined, respError(resp));
      },
      reload() {
        const split = splitCallback(arguments);
        if (!nativeBridge) return unsupported(split.callback, 'reload');
        const tabId = typeof split.args[0] === 'number' ? split.args[0] : 1;
        const resp = nativePost(ext.id, 'tabsReload', { tabId });
        return finish(runtime, split.callback, undefined, respError(resp));
      },
      onCreated: makeRegistryEvent(ext, env, 'tabsCreatedListeners'),
      onUpdated: makeRegistryEvent(ext, env, 'tabsUpdatedListeners'),
      onActivated: makeRegistryEvent(ext, env, 'tabsActivatedListeners'),
      onRemoved: makeRegistryEvent(ext, env, 'tabsRemovedListeners'),
    };
  }

  // ---- chrome.* shim ----
  // Deliberately absent (honest subset, same as real content scripts):
  // proxy, declarativeNetRequest, webRequest, scripting, devtools, etc.
  function makeChrome(ext, env) {
    env = env || envFor(window, null);
    const runtimeId = ext.chromeId || ext.id;
    const register = () => registerNative(ext);
    const runtime = {
      id: runtimeId,
      lastError: null,
      getURL(path) {
        const clean = String(path || '').replace(/^\/+/, '');
        const resources = ext.resources || {};
        if (Object.prototype.hasOwnProperty.call(resources, clean)) return resources[clean];
        try {
          const decoded = decodeURIComponent(clean);
          if (Object.prototype.hasOwnProperty.call(resources, decoded)) return resources[decoded];
        } catch (_) {}
        return 'data:,';
      },
      getManifest() {
        const manifest = clone(ext.manifest) || {};
        if (!manifest.name) manifest.name = ext.name;
        if (!manifest.version) manifest.version = ext.version;
        if (!manifest.manifest_version) manifest.manifest_version = ext.manifestVersion;
        return manifest;
      },
      getPlatformInfo(callback) {
        const ua = navigator.userAgent || '';
        const os = /Android/i.test(ua) ? 'android'
          : /Windows/i.test(ua) ? 'win'
          : /Macintosh|Mac OS/i.test(ua) ? 'mac'
          : /CrOS/i.test(ua) ? 'cros' : 'linux';
        return finish(runtime, callback, { os, arch: '', nacl_arch: '' });
      },
      sendMessage() {
        const split = splitCallback(arguments);
        // sendMessage(message) | sendMessage(extensionId, message[, options])
        let extensionId;
        let message;
        if (split.args.length > 1 && typeof split.args[0] === 'string') {
          extensionId = split.args[0];
          message = split.args[1];
        } else {
          message = split.args[0];
        }
        const extra = extensionId && extensionId !== runtimeId && extensionId !== ext.id
          ? { extensionId } : {};
        return sendMessageRouted(
          ext, env, runtime, 'extension', message, split.callback, extra);
      },
      connect() {
        const split = splitCallback(arguments);
        let extensionId;
        let info = {};
        for (const arg of split.args) {
          if (typeof arg === 'string') extensionId = arg;
          else if (arg && typeof arg === 'object') info = arg;
        }
        const extra = extensionId && extensionId !== runtimeId && extensionId !== ext.id
          ? { extensionId } : {};
        return connectRouted(ext, env, runtime, 'extension',
          info.name || '', extra, false);
      },
      onMessage: makeRegistryEvent(ext, env, 'listeners', { onChange: register }),
      onMessageExternal: makeRegistryEvent(
        ext, env, 'messageExternalListeners', { onChange: register }),
      onConnect: makeRegistryEvent(ext, env, 'connectListeners', { onChange: register }),
      onConnectExternal: makeRegistryEvent(
        ext, env, 'connectExternalListeners', { onChange: register }),
      // Exist so registration code does not crash; the broker may fire them
      // via __maamExtEvent, but Chrome does not deliver them to content
      // scripts, so normally they simply never fire here.
      onInstalled: makeRegistryEvent(ext, env, 'installedListeners'),
      onStartup: makeRegistryEvent(ext, env, 'startupListeners'),
      onSuspend: makeRegistryEvent(ext, env, 'suspendListeners'),
      openOptionsPage(callback) {
        if (!nativeBridge) {
          return finish(runtime, callback, undefined,
            'chrome.runtime.openOptionsPage is not supported without the Android extension broker');
        }
        const resp = nativePost(ext.id, 'openOptionsPage', {});
        return finish(runtime, callback, undefined, respError(resp));
      },
      reload() {
        console.warn('[Multi Muse extension]', ext.name,
          'chrome.runtime.reload is not supported in the WebView subset');
      },
      requestUpdateCheck(callback) {
        return finish(runtime, callback, undefined,
          'chrome.runtime.requestUpdateCheck is not supported in the Multi Muse WebView subset');
      },
      setUninstallURL(url, callback) {
        root.uninstallUrls[ext.id] = String(url || '');
        return finish(runtime, callback, undefined);
      },
      getBackgroundPage(callback) {
        return finish(runtime, callback, undefined,
          'chrome.runtime.getBackgroundPage is not available (MV3-style background subset)');
      },
    };
    const messages = ext.messages || {};
    const action = makeAction(ext, env, runtime);
    const shim = {
      runtime,
      storage: {
        local: makeStorageArea(ext, env, 'local', runtime),
        sync: makeStorageArea(ext, env, 'sync', runtime),
        session: makeStorageArea(ext, env, 'session', runtime),
        managed: makeStorageArea(ext, env, 'managed', runtime),
        onChanged: makeRegistryEvent(ext, env, 'storageListeners'),
        AccessLevel: {
          TRUSTED_CONTEXTS: 'TRUSTED_CONTEXTS',
          TRUSTED_AND_UNTRUSTED_CONTEXTS: 'TRUSTED_AND_UNTRUSTED_CONTEXTS',
        },
      },
      i18n: {
        getMessage(key, substitutions) {
          const template = messages[key];
          if (typeof template !== 'string') return '';
          const subs = substitutions == null
            ? []
            : Array.isArray(substitutions) ? substitutions : [substitutions];
          return template.replace(/\$(?:\$|([1-9]))/g, (whole, index) => {
            if (whole === '$$') return '$';
            const value = subs[Number(index) - 1];
            return value == null ? '' : String(value);
          });
        },
        getUILanguage() { return navigator.language || 'id'; },
        getAcceptLanguages(callback) {
          const langs = navigator.languages
            ? Array.from(navigator.languages) : [navigator.language || 'id'];
          return finish(runtime, callback, langs);
        },
        detectLanguage(text, callback) {
          return finish(runtime, callback, { isReliable: false, languages: [] });
        },
      },
      alarms: makeAlarms(ext, env, runtime),
      action,
      browserAction: action,
      pageAction: action,
      tabs: makeTabs(ext, env, runtime),
      extension: {
        getURL: runtime.getURL,
        onMessage: runtime.onMessage,
        onConnect: runtime.onConnect,
        inIncognitoContext: false,
        isAllowedIncognitoAccess(callback) {
          return finish(runtime, callback, false);
        },
        isAllowedFileSchemeAccess(callback) {
          return finish(runtime, callback, false);
        },
      },
    };
    Object.defineProperty(shim.extension, 'lastError', {
      enumerable: true,
      get() { return runtime.lastError; },
    });
    runtime.__maamShim = shim;
    env.shim = shim;
    return shim;
  }

  // ---- Dispatch helpers + native delivery handlers ----
  // Installed only by the top-frame (or standalone-frame) runtime: the
  // popup/background/native side evaluates these on the account page and
  // polls root.responses[requestId] (a JSON string). Same-origin subframe
  // runtimes share the registries but must not overwrite these helpers.
  function storeResponse(requestId, value) {
    try {
      root.responses[requestId] = JSON.stringify(value);
    } catch (_) {
      root.responses[requestId] = JSON.stringify(
        { ok: false, error: 'Response is not JSON-serializable' });
    }
    setTimeout(() => { delete root.responses[requestId]; }, 60000);
  }
  function defineDeliveryHandler(name, fn) {
    try {
      Object.defineProperty(window, name, {
        value: fn, configurable: true, writable: true, enumerable: false,
      });
    } catch (_) {
      try { window[name] = fn; } catch (_) {}
    }
  }
  if (!rootIsShared) {
    root.dispatchPopupMessage = function (extId, requestId, messageJson) {
      const ext = findExt(extId);
      if (!ext) {
        storeResponse(requestId,
          { ok: true, hasListener: false, response: null, hasResponse: false });
        return;
      }
      const message = parseJsonArg(messageJson, null);
      const sender = senderFor(ext, envFor(window, null));
      dispatchMessage(ext, message, sender, (hasListener, response) => {
        storeResponse(requestId, {
          ok: true,
          hasListener,
          response: response === undefined ? null : response,
          hasResponse: response !== undefined,
        });
      }, false);
    };
    root.dispatchExtensionMessage = root.dispatchPopupMessage;
    root.evalPopupCode = function (requestId, code) {
      let result;
      try {
        // Legacy helper: global-scope eval in the page world.
        result = (0, eval)(String(code));
      } catch (err) {
        storeResponse(requestId,
          { ok: false, error: String((err && err.message) || err) });
        return;
      }
      if (result && typeof result.then === 'function') {
        result.then(
          (value) => storeResponse(requestId, {
            ok: true, result: value === undefined ? null : value,
            hasResult: value !== undefined,
          }),
          (err) => storeResponse(requestId,
            { ok: false, error: String((err && err.message) || err) }));
      } else {
        storeResponse(requestId, {
          ok: true, result: result === undefined ? null : result,
          hasResult: result !== undefined,
        });
      }
    };
    // chrome.scripting.executeScript backend: `code` is either plain code
    // (argsJson null) or a serialized function (argsJson a JSON array,
    // possibly empty) called with those args. Runs with that extension's
    // chrome shim in the top page.
    root.evalExtensionCode = function (extId, requestId, code, argsJson) {
      const ext = findExt(extId);
      if (!ext) {
        storeResponse(requestId, { ok: false, error: 'Extension not found: ' + extId });
        return;
      }
      const env = envFor(window, 'eval:' + requestId);
      const shim = makeChrome(ext, env);
      let result;
      try {
        const argsProvided = argsJson !== undefined && argsJson !== null &&
          argsJson !== '' && argsJson !== 'null';
        if (argsProvided) {
          let args = parseJsonArg(argsJson, []);
          if (!Array.isArray(args)) args = [args];
          let fn;
          try {
            fn = (0, eval)('(' + String(code) + ')');
          } catch (_) {
            // Method-shorthand serialization: "name(args) { ... }".
            const obj = (0, eval)('({' + String(code) + '})');
            fn = obj[Object.keys(obj)[0]];
          }
          if (typeof fn !== 'function') {
            throw new Error('executeScript func did not evaluate to a function');
          }
          result = withChrome(shim, env, () => fn.apply(window, args));
        } else {
          const FrameFunction = window.Function;
          const fn = new FrameFunction('chrome', 'browser',
            String(code) + '\n//# sourceURL=maam-extension://' + ext.id + '/executeScript');
          result = withChrome(shim, env, () => fn.call(window, shim, shim));
        }
      } catch (err) {
        storeResponse(requestId,
          { ok: false, error: String((err && err.message) || err) });
        return;
      }
      if (result && typeof result.then === 'function') {
        result.then(
          (value) => storeResponse(requestId, {
            ok: true, result: value === undefined ? null : value,
            hasResult: value !== undefined,
          }),
          (err) => storeResponse(requestId,
            { ok: false, error: String((err && err.message) || err) }));
      } else {
        storeResponse(requestId, {
          ok: true, result: result === undefined ? null : result,
          hasResult: result !== undefined,
        });
      }
    };
    root.insertExtensionCss = function (extId, requestId, css, cssId) {
      try {
        const doc = document;
        let style = null;
        if (cssId) {
          for (const el of doc.querySelectorAll('style[data-maam-extension-css-id]')) {
            if (el.getAttribute('data-maam-extension-css-id') === String(cssId) &&
                el.getAttribute('data-maam-extension') === String(extId)) {
              style = el;
              break;
            }
          }
        }
        if (!style) {
          style = doc.createElement('style');
          style.setAttribute('data-maam-extension', String(extId || ''));
          style.setAttribute('data-maam-injected-css', '1');
          if (cssId) style.setAttribute('data-maam-extension-css-id', String(cssId));
          const parent = doc.head || doc.documentElement;
          if (parent) parent.appendChild(style);
          else {
            doc.addEventListener('DOMContentLoaded', () => {
              (doc.head || doc.documentElement).appendChild(style);
            }, { once: true });
          }
        }
        style.textContent = String(css || '');
        storeResponse(requestId, { ok: true, result: null, cssId: cssId || null });
      } catch (err) {
        storeResponse(requestId,
          { ok: false, error: String((err && err.message) || err) });
      }
    };
    root.removeExtensionCss = function (extId, requestId, css, cssId) {
      let removed = 0;
      try {
        for (const el of Array.from(document.querySelectorAll('style'))) {
          const elExt = el.getAttribute('data-maam-extension');
          if (extId && elExt && elExt !== String(extId)) continue;
          const byId = cssId &&
            (el.getAttribute('data-maam-extension-css-id') === String(cssId) ||
             el.getAttribute('data-maam-extension-css') === String(cssId));
          const byText = css != null && el.textContent === String(css) &&
            el.hasAttribute('data-maam-injected-css');
          if (byId || byText) {
            el.remove();
            removed++;
          }
        }
        storeResponse(requestId, { ok: true, result: null, removed });
      } catch (err) {
        storeResponse(requestId,
          { ok: false, error: String((err && err.message) || err) });
      }
    };

    // Native -> content delivery. Payloads are JSON strings.
    defineDeliveryHandler('__maamExtDeliver', function (requestId, payloadJson) {
      const pending = root.pending.get(requestId);
      if (!pending) return;
      root.pending.delete(requestId);
      const payload = parseJsonArg(payloadJson, null);
      if (payload && typeof payload === 'object') {
        if (payload.ok === false ||
            (Object.keys(payload).length === 1 && 'error' in payload)) {
          const err = payload.error;
          pending.settle(undefined, String((err && err.message) || err || RECEIVING_END));
          return;
        }
        if (payload.hasListener === false) {
          pending.settle(undefined, RECEIVING_END);
          return;
        }
        if ('response' in payload) {
          pending.settle(
            payload.hasResponse === false ? undefined : payload.response, null);
          return;
        }
      }
      pending.settle(payload, null);
    });
    defineDeliveryHandler('__maamExtMessage', function (requestId, envelopeJson) {
      const envelope = parseJsonArg(envelopeJson, {}) || {};
      const payload = envelope.payload && typeof envelope.payload === 'object'
        ? envelope.payload : {};
      const ext = findExt(envelope.extId || payload.extId);
      if (!ext) {
        nativePost(envelope.extId || '', 'messageResponse',
          { response: null, hasListener: false, hasResponse: false }, requestId);
        return;
      }
      const message = 'message' in payload ? payload.message : payload;
      const sender = payload.sender || envelope.sender ||
        { id: ext.chromeId || ext.id };
      const external = !!(sender.id && sender.id !== ext.id &&
        sender.id !== ext.chromeId);
      dispatchMessage(ext, message, sender, (hasListener, response) => {
        nativePost(ext.id, 'messageResponse', {
          response: response === undefined ? null : response,
          hasListener,
          hasResponse: response !== undefined,
        }, requestId);
      }, external);
    });
    defineDeliveryHandler('__maamExtPortOpen', function (portId, name, senderJson) {
      if (root.ports.has(portId)) return;
      const sender = parseJsonArg(senderJson, {}) || {};
      let ext = findExt(sender.extId || sender.id);
      if (!ext && EXTS.length === 1) ext = EXTS[0];
      if (!ext) {
        nativePost(sender.extId || '', 'portDisconnect', { portId });
        return;
      }
      const env = envFor(window, null);
      makeChrome(ext, env);
      const record = makePortRecord(ext, env, portId, name, sender, 'native');
      const external = !!(sender.id && sender.id !== ext.id &&
        sender.id !== ext.chromeId);
      const entries = registryEntries(
        external ? 'connectExternalListeners' : 'connectListeners', ext.id).slice();
      if (entries.length === 0) {
        disconnectRecord(record);
        return;
      }
      for (const entry of entries) {
        try {
          const entryEnv = entry.env || env;
          const shim = entry.shim || makeChrome(ext, entryEnv);
          withChrome(shim, entryEnv, () => entry.fn(record.port));
        } catch (err) {
          console.warn('[Multi Muse extension]', ext.name, 'onConnect listener error', err);
        }
      }
    });
    defineDeliveryHandler('__maamExtPortMessage', function (portId, messageJson) {
      const record = root.ports.get(portId);
      if (record) deliverPortMessage(record, parseJsonArg(messageJson, null));
    });
    defineDeliveryHandler('__maamExtPortDisconnect', function (portId, errorJson) {
      const record = root.ports.get(portId);
      if (!record) return;
      const parsed = parseJsonArg(errorJson, null);
      const error = typeof parsed === 'string' ? parsed
        : parsed && parsed.message ? String(parsed.message) : null;
      firePortDisconnect(record, error);
    });
    defineDeliveryHandler('__maamExtEvent', function (type, payloadJson) {
      const payload = parseJsonArg(payloadJson, {}) || {};
      const ext = payload.extId ? findExt(payload.extId) : null;
      if (type === 'storageChanged') {
        dispatchStorageChanged(payload.extId, payload.changes, payload.areaName);
      } else if (type === 'alarm') {
        dispatchAlarm(payload.extId, payload.alarm);
      } else if (!ext) {
        return;
      } else if (type === 'installed' || type === 'onInstalled') {
        dispatchRegistry('installedListeners', ext, [payload.details || payload]);
      } else if (type === 'startup' || type === 'onStartup') {
        dispatchRegistry('startupListeners', ext, []);
      } else if (type === 'actionClicked') {
        dispatchRegistry('actionClickedListeners', ext, [payload.tab || payload]);
      } else if (type === 'tabCreated') {
        dispatchRegistry('tabsCreatedListeners', ext, [payload.tab || payload]);
      } else if (type === 'tabUpdated') {
        dispatchRegistry('tabsUpdatedListeners', ext,
          [payload.tabId, payload.changeInfo || {}, payload.tab || payload]);
      } else if (type === 'tabActivated') {
        dispatchRegistry('tabsActivatedListeners', ext, [payload.activeInfo || payload]);
      } else if (type === 'tabRemoved') {
        dispatchRegistry('tabsRemovedListeners', ext,
          [payload.tabId, payload.removeInfo || {}]);
      }
    });
    root.__maamUpdatePayload = function (newExts, bridge) {
      if (bridge) nativeBridge = bridge;
      EXTS = newExts;
      for (const ext of EXTS) {
        seedLegacyStorage(ext);
        registerNative(ext);
      }
      checkAll();
    };
  }

  // ---- Match patterns ----
  function globToRegExp(glob) {
    const escaped = String(glob).replace(/[.+?^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*');
    return new RegExp('^' + escaped + '$');
  }
  // Chrome match patterns: <all_urls>, scheme://host/path.
  // '*' scheme means http/https; '*.domain' matches domain and subdomains.
  function matchPattern(pattern, url) {
    try {
      if (pattern === '<all_urls>') {
        return ['http:', 'https:', 'file:', 'ftp:'].includes(url.protocol);
      }
      const m = /^(\*|https?|file|ftp):\/\/([^/]*)(\/.*)$/.exec(pattern);
      if (!m) return false;
      const scheme = m[1];
      if (scheme === '*') {
        if (url.protocol !== 'http:' && url.protocol !== 'https:') return false;
      } else if (url.protocol !== scheme + ':') {
        return false;
      }
      let hostPattern = m[2].toLowerCase();
      const portIdx = hostPattern.indexOf(':');
      if (portIdx >= 0) hostPattern = hostPattern.slice(0, portIdx);
      const host = url.hostname.toLowerCase();
      if (hostPattern === '*') {
        // any host
      } else if (hostPattern.startsWith('*.')) {
        const domain = hostPattern.slice(2);
        if (host !== domain && !host.endsWith('.' + domain)) return false;
      } else if (host !== hostPattern) {
        return false;
      }
      return globToRegExp(m[3]).test(url.pathname + url.search);
    } catch (_) {
      return false;
    }
  }
  function scriptMatchesUrl(script, url) {
    if (!script.matches.some((pattern) => matchPattern(pattern, url))) return false;
    if ((script.excludeMatches || []).some((pattern) => matchPattern(pattern, url))) {
      return false;
    }
    const href = url.href;
    const includeGlobs = script.includeGlobs || [];
    if (includeGlobs.length > 0 &&
        !includeGlobs.some((glob) => globToRegExp(glob).test(href))) {
      return false;
    }
    if ((script.excludeGlobs || []).some((glob) => globToRegExp(glob).test(href))) {
      return false;
    }
    return true;
  }
  // URL a frame is matched against, honoring match_about_blank and
  // match_origin_as_fallback: opaque frames (about:blank/srcdoc, data:,
  // blob:) inherit the initiator/parent URL when the manifest opts in.
  // Without the opt-in, about: frames never match (Chrome behavior).
  function effectiveUrl(script, win) {
    let href;
    try { href = win.location.href; } catch (_) { return null; }
    let url;
    try { url = new URL(href); } catch (_) { return null; }
    const isAbout = url.protocol === 'about:';
    const isOpaque = isAbout || url.protocol === 'data:' || url.protocol === 'blob:';
    if (url.protocol === 'blob:' && script.matchOriginAsFallback) {
      try {
        const inner = new URL(url.pathname);
        if (inner.protocol === 'http:' || inner.protocol === 'https:') return inner;
      } catch (_) {}
    }
    const useFallback = isOpaque &&
      ((isAbout && script.matchAboutBlank) || script.matchOriginAsFallback);
    if (useFallback) {
      try {
        let parent = win.parent;
        for (let i = 0; i < 5 && parent && parent !== win; i++) {
          const parentHref = parent.location.href;
          if (!parentHref.startsWith('about:')) return new URL(parentHref);
          const grandParent = parent.parent;
          if (!grandParent || grandParent === parent) break;
          win = parent;
          parent = grandParent;
        }
      } catch (_) {}
      return null;
    }
    if (isAbout) return null;
    return url;
  }

  // ---- Injection (top frame + same-origin subframes) ----
  function runScriptInWindow(ext, scriptIndex, script, win) {
    if (!isTop(win) && !script.allFrames) return;
    // A frame the top runtime traverses into may still expose the broker
    // (no per-frame document-start runtime ran there): capture + delete it
    // before any extension/page code runs in that frame.
    if (win !== window) {
      const frameBridge = captureBridge(win);
      if (frameBridge && !nativeBridge) nativeBridge = frameBridge;
    }
    const url = effectiveUrl(script, win);
    if (!url || !scriptMatchesUrl(script, url)) return;
    let doc;
    try { doc = win.document; } catch (_) { return; }
    if (!doc) return;
    let href = '';
    try { href = win.location.href; } catch (_) {}
    // Guard keyed by document identity + content hash + URL: same code
    // never runs twice in one document, updated code (new hash) does, and
    // a frame navigating back to a previous URL is a new document.
    const guardKey = docIdFor(doc) + ':' + ext.id + ':' +
      (script.hash || scriptIndex) + ':' + href;
    if (root.injected[guardKey]) return;
    root.injected[guardKey] = true;

    const slotKey = ext.id + ':' + scriptIndex + ':' + frameIdFor(win);
    removeOwnerListeners(slotKey);
    try {
      for (const el of Array.from(doc.querySelectorAll('style[data-maam-extension-slot]'))) {
        if (el.getAttribute('data-maam-extension-slot') === slotKey) el.remove();
      }
    } catch (_) {}
    for (const css of script.css || []) {
      try {
        const marker = ext.id + ':' + (script.hash || scriptIndex) + ':' + css.path;
        if (doc.querySelector('style[data-maam-extension-css="' + marker + '"]')) continue;
        const style = doc.createElement('style');
        style.setAttribute('data-maam-extension', ext.id);
        style.setAttribute('data-maam-extension-css', marker);
        style.setAttribute('data-maam-extension-slot', slotKey);
        style.textContent = css.code;
        const parent = doc.head || doc.documentElement;
        if (parent) {
          parent.appendChild(style);
        } else {
          doc.addEventListener('DOMContentLoaded', () => {
            (doc.head || doc.documentElement).appendChild(style);
          }, { once: true });
        }
      } catch (err) {
        console.warn('[Multi Muse extension]', ext.name, css.path, err);
      }
    }
    const env = envFor(win, slotKey);
    const chromeShim = makeChrome(ext, env);
    for (const file of script.js || []) {
      try {
        // Use the frame's own Function constructor so bare globals
        // (document, location, ...) resolve in that frame's realm.
        const FrameFunction = win.Function;
        const fn = new FrameFunction('chrome', 'browser',
          file.code + '\n//# sourceURL=maam-extension://' + ext.id + '/' + file.path);
        withChrome(chromeShim, env, () => fn.call(win, chromeShim, chromeShim));
      } catch (err) {
        console.warn('[Multi Muse extension]', ext.name, file.path, err);
      }
    }
  }
  function scheduleInWindow(ext, scriptIndex, script, win) {
    let doc;
    try { doc = win.document; } catch (_) { return; }
    if (!doc) return;
    let href = '';
    try { href = win.location.href; } catch (_) {}
    const schedKey = docIdFor(doc) + ':' + ext.id + ':' +
      (script.hash || scriptIndex) + ':' + href;
    if (root.scheduled.has(schedKey)) return;
    root.scheduled.add(schedKey);
    const run = () => {
      try { runScriptInWindow(ext, scriptIndex, script, win); } catch (err) {
        console.warn('[Multi Muse extension]', ext.name, err);
      }
    };
    if (script.runAt === 'document_start') {
      // Best effort: a frame discovered after load runs immediately
      // instead of at its document start (per-frame document-start
      // injection, when the platform provides it, is on time).
      run();
    } else if (script.runAt === 'document_end') {
      if (doc.readyState === 'loading') {
        doc.addEventListener('DOMContentLoaded', run, { once: true });
      } else {
        run();
      }
    } else {
      // document_idle
      const idle = () => {
        if (typeof win.requestIdleCallback === 'function') {
          win.requestIdleCallback(run, { timeout: 2000 });
        } else {
          win.setTimeout(run, 0);
        }
      };
      if (doc.readyState === 'complete') {
        idle();
      } else {
        win.addEventListener('load', idle, { once: true });
      }
    }
  }
  function observeFrameElement(el) {
    if (root.observedFrameElements.has(el)) return;
    root.observedFrameElements.add(el);
    try {
      el.addEventListener('load', () => {
        try {
          const frameWin = el.contentWindow;
          if (frameWin) checkWindow(frameWin, 0, new Set());
        } catch (_) {}
        checkAll();
      });
    } catch (_) {}
  }
  function observeDocument(win, doc) {
    if (root.observedDocs.has(doc)) return;
    root.observedDocs.add(doc);
    try {
      let queued = false;
      const observer = new MutationObserver((mutations) => {
        const hasFrame = mutations.some((mutation) =>
          Array.from(mutation.addedNodes || []).some((node) =>
            node.nodeType === 1 &&
            (node.nodeName === 'IFRAME' || node.nodeName === 'FRAME' ||
             (node.querySelector && node.querySelector('iframe,frame')))));
        if (!hasFrame || queued) return;
        queued = true;
        queueMicrotask(() => {
          queued = false;
          checkWindow(win, 0, new Set());
        });
      });
      observer.observe(doc.documentElement || doc,
        { childList: true, subtree: true });
    } catch (_) {}
  }
  function hookHistory(win) {
    if (root.historyHookedWindows.has(win)) return;
    root.historyHookedWindows.add(win);
    try {
      const notify = () => {
        queueMicrotask(() => {
          root.onUrlChange();
          checkWindow(win, 0, new Set());
        });
      };
      for (const method of ['pushState', 'replaceState']) {
        const original = win.history[method];
        if (typeof original === 'function') {
          win.history[method] = function () {
            const result = original.apply(this, arguments);
            notify();
            return result;
          };
        }
      }
      win.addEventListener('popstate', notify);
      win.addEventListener('hashchange', notify);
    } catch (_) {}
  }
  function checkWindow(win, depth, seen) {
    if (depth > 10 || seen.size > 100 || seen.has(win)) return;
    seen.add(win);
    let doc;
    try { doc = win.document; } catch (_) { return; }
    if (!doc) return;
    hookChrome(win);
    hookHistory(win);
    observeDocument(win, doc);
    const top = isTop(win);
    for (const ext of EXTS) {
      (ext.scripts || []).forEach((script, index) => {
        if (!top && !script.allFrames) return;
        try { scheduleInWindow(ext, index, script, win); } catch (err) {
          console.warn('[Multi Muse extension]', ext.name, err);
        }
      });
    }
    try {
      doc.querySelectorAll('iframe,frame').forEach(observeFrameElement);
    } catch (_) {}
    let frames = [];
    try { frames = Array.from(win.frames || []); } catch (_) {}
    for (const frameWin of frames) {
      try {
        // Cross-origin frames throw / return null here and are honestly
        // unreachable from page JS; only same-origin subframes inject.
        if (!frameWin.document) continue;
      } catch (_) { continue; }
      checkWindow(frameWin, depth + 1, seen);
    }
  }
  function checkAll() {
    checkWindow(window, 0, new Set());
  }
  root.urlChangeHandlers.set(window, checkAll);

  // Seed legacy storage + announce this context before content scripts run
  // so their first storage/message calls see migrated state and the broker
  // knows a content context exists for tabs.sendMessage routing.
  hookChrome(window);
  for (const ext of EXTS) {
    seedLegacyStorage(ext);
    if (isTop(window) || !rootIsShared) registerNative(ext);
  }
  checkAll();
  // Frames parsed after document start are caught by the mutation
  // observer / frame load listeners; these rechecks cover the rest.
  try {
    document.addEventListener('DOMContentLoaded', checkAll, { once: true });
    window.addEventListener('load', checkAll, { once: true });
  } catch (_) {}
})();
"#;

#[cfg(test)]
mod tests {
  use super::*;
  use std::io::Write as _;

  fn make_zip(files: &[(&str, &str)]) -> Vec<u8> {
    let mut writer = zip::ZipWriter::new(Cursor::new(Vec::new()));
    let options = zip::write::SimpleFileOptions::default();
    for (name, content) in files {
      writer.start_file(*name, options).unwrap();
      writer.write_all(content.as_bytes()).unwrap();
    }
    writer.finish().unwrap().into_inner()
  }

  fn sample_zip() -> Vec<u8> {
    make_zip(&[
      (
        "manifest.json",
        r#"{
          // a comment Chrome tolerates
          "manifest_version": 3,
          "name": "__MSG_appName__",
          "version": "1.2.3",
          "default_locale": "en",
          "action": { "default_popup": "popup.html", "default_title": "Sample Popup" },
          "options_ui": { "page": "options.html" },
          "homepage_url": "https://example.com/sample-ext",
          "background": { "service_worker": "bg.js", "type": "module" },
          "content_scripts": [{
            "matches": ["*://*.claude.ai/*"],
            "exclude_matches": ["*://claude.ai/logout*"],
            "js": ["content.js"],
            "css": ["content.css"],
            "run_at": "document_start",
            "all_frames": true,
            "match_about_blank": true,
            "match_origin_as_fallback": true,
          }],
        }"#,
      ),
      ("content.js", "window.__sampleExt = true;"),
      ("popup.html", "<html><body>popup</body></html>"),
      ("options.html", "<html><body>options</body></html>"),
      ("content.css", "body { outline: 1px solid red; }"),
      (
        "_locales/en/messages.json",
        r#"{"appName": {"message": "Sample Ext"}, "greeting": {"message": "Hi $NAME$", "placeholders": {"name": {"content": "$1"}}}}"#,
      ),
    ])
  }

  fn temp_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
      "maam-ext-test-{tag}-{}-{}",
      std::process::id(),
      now_ms()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    dir
  }

  #[test]
  fn installs_zip_with_tolerant_manifest_and_warnings() {
    let dir = temp_dir("zip");
    let meta = install_extension_package_bytes(&dir, "sample.zip", &sample_zip(), None).unwrap();
    assert_eq!(meta.name, "Sample Ext");
    assert_eq!(meta.version, "1.2.3");
    assert_eq!(meta.content_scripts.len(), 1);
    assert_eq!(
      meta.content_scripts[0].exclude_matches,
      vec!["*://claude.ai/logout*".to_string()]
    );
    // The Android broker runs a background subset now; the old
    // `background_unsupported` code must no longer be emitted at install.
    assert!(meta.warnings.contains(&BACKGROUND_WARNING.to_string()));
    assert!(!meta
      .warnings
      .contains(&LEGACY_BACKGROUND_WARNING.to_string()));
    // Popups open from the account toolbar puzzle panel now.
    assert!(!meta.warnings.contains(&"popup_unsupported".to_string()));
    assert_eq!(meta.popup_path.as_deref(), Some("popup.html"));
    assert_eq!(meta.options_path.as_deref(), Some("options.html"));
    assert_eq!(meta.background_kind.as_deref(), Some("service_worker"));
    assert_eq!(meta.background_scripts, vec!["bg.js".to_string()]);
    assert_eq!(meta.background_page, None);
    assert_eq!(meta.background_type.as_deref(), Some("module"));
    assert_eq!(meta.background_persistent, None);
    assert!(meta.content_scripts[0].all_frames);
    assert!(meta.content_scripts[0].match_about_blank);
    assert!(meta.content_scripts[0].match_origin_as_fallback);
    assert!(meta.chrome_id.is_none());
    let runtime = build_extension_runtime_js(&dir);
    assert!(runtime.contains("window.__sampleExt = true;"));
    assert!(runtime.contains("Hi $1"));
    assert!(runtime.contains("excludeMatches"));
    assert!(runtime.contains("matchAboutBlank"));
    assert!(runtime.contains("matchOriginAsFallback"));
    // Fuller getManifest(): the (capped) manifest rides in the payload.
    assert!(runtime.contains(r#""service_worker":"bg.js""#));
    // Native broker bridge + dispatch helpers for popup/background.
    assert!(runtime.contains("__maamExtNative"));
    assert!(runtime.contains("__maamExtMessage"));
    assert!(runtime.contains("dispatchPopupMessage"));
    assert!(runtime.contains("evalPopupCode"));
    assert!(runtime.contains("evalExtensionCode"));
    assert!(runtime.contains("insertExtensionCss"));
    assert!(runtime.contains("removeExtensionCss"));
    let _ = std::fs::remove_dir_all(&dir);
  }

  fn wrap_crx3(zip_bytes: &[u8], crx_id: &[u8; 16]) -> Vec<u8> {
    // SignedData { crx_id: field 1 } inside CrxFileHeader field 10000.
    let mut signed = vec![0x0a, 16];
    signed.extend_from_slice(crx_id);
    let mut header = Vec::new();
    // tag for field 10000, wire type 2: varint (10000 << 3) | 2 = 80002
    let mut tag = 80002u64;
    loop {
      let mut byte = (tag & 0x7f) as u8;
      tag >>= 7;
      if tag > 0 {
        byte |= 0x80;
      }
      header.push(byte);
      if tag == 0 {
        break;
      }
    }
    header.push(signed.len() as u8);
    header.extend_from_slice(&signed);
    let mut out = Vec::new();
    out.extend_from_slice(b"Cr24");
    out.extend_from_slice(&3u32.to_le_bytes());
    out.extend_from_slice(&(header.len() as u32).to_le_bytes());
    out.extend_from_slice(&header);
    out.extend_from_slice(zip_bytes);
    out
  }

  #[test]
  fn installs_crx3_and_extracts_chrome_id() {
    let dir = temp_dir("crx3");
    let crx_id = [0x01u8; 16]; // nibbles 0,1 -> "ab" * 16
    let crx = wrap_crx3(&sample_zip(), &crx_id);
    let parsed = parse_crx_package(&crx).unwrap().unwrap();
    assert_eq!(parsed.chrome_id.as_deref(), Some("abababababababababababababababab"));
    let meta = install_extension_package_bytes(&dir, "sample.crx", &crx, None).unwrap();
    assert_eq!(meta.name, "Sample Ext");
    assert_eq!(
      meta.chrome_id.as_deref(),
      Some("abababababababababababababababab")
    );
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn installs_crx2() {
    let dir = temp_dir("crx2");
    let pubkey = b"fake-public-key-bytes";
    let sig = b"fake-signature";
    let mut crx = Vec::new();
    crx.extend_from_slice(b"Cr24");
    crx.extend_from_slice(&2u32.to_le_bytes());
    crx.extend_from_slice(&(pubkey.len() as u32).to_le_bytes());
    crx.extend_from_slice(&(sig.len() as u32).to_le_bytes());
    crx.extend_from_slice(pubkey);
    crx.extend_from_slice(sig);
    crx.extend_from_slice(&sample_zip());
    let meta = install_extension_package_bytes(&dir, "sample.crx", &crx, None).unwrap();
    assert_eq!(meta.name, "Sample Ext");
    assert!(meta.chrome_id.as_ref().is_some_and(|id| is_chrome_extension_id(id)));
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn rejects_html_and_garbage() {
    let dir = temp_dir("garbage");
    let err = install_extension_package_bytes(&dir, "x.zip", b"<!doctype html><html></html>", None)
      .unwrap_err();
    assert!(err.contains("HTML"), "{err}");
    assert!(install_extension_package_bytes(&dir, "x.zip", b"not a package", None).is_err());
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn chunked_upload_installs_and_rejects_bad_offset() {
    let dir = temp_dir("chunk");
    let zip = sample_zip();
    let encode = |bytes: &[u8]| base64::engine::general_purpose::STANDARD.encode(bytes);
    let split = zip.len() / 2;
    let first = append_extension_upload_chunk(
      &dir,
      "upload-test-1234",
      "sample.zip",
      0,
      &encode(&zip[..split]),
      false,
    )
    .unwrap();
    assert!(first.is_none());
    // Wrong offset must fail and clear the partial upload.
    assert!(append_extension_upload_chunk(
      &dir,
      "upload-test-1234",
      "sample.zip",
      999,
      &encode(&zip[split..]),
      true,
    )
    .is_err());
    // Restart cleanly and finish.
    append_extension_upload_chunk(&dir, "upload-test-1234", "sample.zip", 0, &encode(&zip[..split]), false)
      .unwrap();
    let meta = append_extension_upload_chunk(
      &dir,
      "upload-test-1234",
      "sample.zip",
      split as u64,
      &encode(&zip[split..]),
      true,
    )
    .unwrap()
    .unwrap();
    assert_eq!(meta.name, "Sample Ext");
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn parses_popup_and_options_paths() {
    let mv3: serde_json::Value = serde_json::json!({
      "action": { "default_popup": "/ui/popup.html?x=1" },
      "options_ui": { "page": "options.html" },
      "options_page": "legacy.html"
    });
    assert_eq!(parse_popup_path(&mv3).as_deref(), Some("ui/popup.html"));
    assert_eq!(parse_options_path(&mv3).as_deref(), Some("options.html"));
    let mv2: serde_json::Value = serde_json::json!({
      "browser_action": { "default_popup": "pop.html" },
      "options_page": "opts.html"
    });
    assert_eq!(parse_popup_path(&mv2).as_deref(), Some("pop.html"));
    assert_eq!(parse_options_path(&mv2).as_deref(), Some("opts.html"));
    let page_action: serde_json::Value =
      serde_json::json!({ "page_action": { "default_popup": "page.html" } });
    assert_eq!(parse_popup_path(&page_action).as_deref(), Some("page.html"));
    // Traversal / absolute URLs are refused, empty means no popup.
    let evil: serde_json::Value = serde_json::json!({
      "action": { "default_popup": "../secret.html" },
      "browser_action": { "default_popup": "https://example.com/p.html" }
    });
    assert_eq!(parse_popup_path(&evil), None);
    assert_eq!(parse_popup_path(&serde_json::json!({})), None);
    assert_eq!(parse_options_path(&serde_json::json!({})), None);
  }

  #[test]
  fn panel_json_derives_popup_for_legacy_meta() {
    let dir = temp_dir("panel");
    let meta = install_extension_package_bytes(&dir, "sample.zip", &sample_zip(), None).unwrap();
    // Simulate a meta.json written before popup/background support
    // existed, including the legacy background warning code.
    let meta_path = extensions_root(&dir).join(&meta.id).join("meta.json");
    let mut raw: serde_json::Value =
      serde_json::from_str(&std::fs::read_to_string(&meta_path).unwrap()).unwrap();
    let obj = raw.as_object_mut().unwrap();
    obj.remove("popupPath");
    obj.remove("optionsPath");
    obj.remove("backgroundKind");
    obj.remove("backgroundScripts");
    obj.remove("backgroundPage");
    obj.remove("backgroundType");
    obj.remove("backgroundPersistent");
    obj.insert(
      "warnings".to_string(),
      serde_json::json!([LEGACY_BACKGROUND_WARNING]),
    );
    std::fs::write(&meta_path, raw.to_string()).unwrap();
    let panel: serde_json::Value =
      serde_json::from_str(&build_extension_panel_json(&dir)).unwrap();
    let item = &panel.as_array().unwrap()[0];
    assert_eq!(item["id"], meta.id);
    assert_eq!(item["popupPath"], "popup.html");
    assert_eq!(item["optionsPath"], "options.html");
    assert_eq!(item["defaultTitle"], "Sample Popup");
    assert_eq!(item["enabled"], true);
    assert_eq!(item["hasContentScripts"], true);
    // Background/homepage are re-derived from the manifest so the native
    // broker can load the background and the popup panel can warn + offer
    // fallbacks even for legacy metas.
    assert_eq!(item["hasBackground"], true);
    assert_eq!(item["backgroundKind"], "service_worker");
    assert_eq!(item["backgroundScripts"], serde_json::json!(["bg.js"]));
    assert!(item["backgroundPage"].is_null());
    assert_eq!(item["backgroundType"], "module");
    assert!(item["backgroundPersistent"].is_null());
    assert_eq!(item["homepageUrl"], "https://example.com/sample-ext");
    // Legacy warning code is rewritten to the current subset code.
    let warnings = item["warnings"].as_array().unwrap();
    assert!(warnings.iter().any(|w| w == BACKGROUND_WARNING));
    assert!(!warnings.iter().any(|w| w == LEGACY_BACKGROUND_WARNING));
    assert_eq!(item["messages"]["appName"], "Sample Ext");
    assert!(extensions_root_path(&dir).ends_with("browser-extensions"));
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn popup_only_extension_still_gets_runtime_dispatch() {
    let dir = temp_dir("popup-only");
    let zip = make_zip(&[
      (
        "manifest.json",
        r#"{"manifest_version":3,"name":"Popup Only","version":"1.0","action":{"default_popup":"popup.html"}}"#,
      ),
      ("popup.html", "<html><body>hi</body></html>"),
    ]);
    let meta = install_extension_package_bytes(&dir, "popup.zip", &zip, None).unwrap();
    assert!(meta.warnings.is_empty(), "{:?}", meta.warnings);
    let runtime = build_extension_runtime_js(&dir);
    assert!(runtime.contains("dispatchPopupMessage"));
    assert!(runtime.contains("Popup Only"));
    // Disabling removes it from the runtime payload entirely.
    set_extension_enabled(&dir, &meta.id, false).unwrap();
    assert!(build_extension_runtime_js(&dir).is_empty());
    let panel: serde_json::Value =
      serde_json::from_str(&build_extension_panel_json(&dir)).unwrap();
    assert_eq!(panel.as_array().unwrap()[0]["enabled"], false);
    assert_eq!(panel.as_array().unwrap()[0]["hasBackground"], false);
    assert!(panel.as_array().unwrap()[0]["backgroundKind"].is_null());
    assert_eq!(
      panel.as_array().unwrap()[0]["backgroundScripts"],
      serde_json::json!([])
    );
    assert!(panel.as_array().unwrap()[0]["backgroundPage"].is_null());
    assert!(panel.as_array().unwrap()[0]["backgroundType"].is_null());
    assert!(panel.as_array().unwrap()[0]["backgroundPersistent"].is_null());
    assert!(panel.as_array().unwrap()[0]["homepageUrl"].is_null());
    let _ = std::fs::remove_dir_all(&dir);
  }

  #[test]
  fn parses_background_declarations() {
    let mv3 = serde_json::json!({
      "background": { "service_worker": "/sw.js", "type": "module" }
    });
    let info = parse_background(&mv3).unwrap();
    assert_eq!(info.kind, "service_worker");
    assert_eq!(info.scripts, vec!["sw.js".to_string()]);
    assert_eq!(info.page, None);
    assert_eq!(info.background_type.as_deref(), Some("module"));
    assert_eq!(info.persistent, None);
    assert_eq!(parse_background_kind(&mv3), Some("service_worker"));

    let mv2_scripts = serde_json::json!({
      "background": {
        "scripts": ["a.js", "lib/b.js", "../evil.js", "https://example.com/x.js"],
        "persistent": false
      }
    });
    let info = parse_background(&mv2_scripts).unwrap();
    assert_eq!(info.kind, "scripts");
    // Traversal / absolute URLs never reach the native broker as entries.
    assert_eq!(info.scripts, vec!["a.js".to_string(), "lib/b.js".to_string()]);
    assert_eq!(info.persistent, Some(false));

    let mv2_page = serde_json::json!({
      "background": { "page": "background.html", "persistent": true }
    });
    let info = parse_background(&mv2_page).unwrap();
    assert_eq!(info.kind, "page");
    assert!(info.scripts.is_empty());
    assert_eq!(info.page.as_deref(), Some("background.html"));
    assert_eq!(info.persistent, Some(true));

    // No / empty / malformed background declarations.
    assert_eq!(parse_background(&serde_json::json!({})), None);
    assert_eq!(parse_background(&serde_json::json!({ "background": {} })), None);
    assert_eq!(
      parse_background(&serde_json::json!({ "background": "bg.js" })),
      None
    );
    // Unknown type values are dropped, kind still reported.
    let odd = serde_json::json!({
      "background": { "service_worker": "bg.js", "type": "weird" }
    });
    assert_eq!(parse_background(&odd).unwrap().background_type, None);

    // Warning normalization: legacy code rewritten, dropped when the
    // extension has no background, other warnings preserved.
    let legacy = vec![
      LEGACY_BACKGROUND_WARNING.to_string(),
      "missing_file:x.js".to_string(),
    ];
    assert_eq!(
      normalize_warnings(&legacy, true),
      vec!["missing_file:x.js".to_string(), BACKGROUND_WARNING.to_string()]
    );
    assert_eq!(
      normalize_warnings(&legacy, false),
      vec!["missing_file:x.js".to_string()]
    );
  }

  #[test]
  fn parses_web_store_urls_and_ids() {
    let id = "cjpalhdlnbpafiamejdnhcphjbkeiagm";
    assert_eq!(parse_web_store_id(id).as_deref(), Some(id));
    assert_eq!(
      parse_web_store_id(&format!(
        "https://chromewebstore.google.com/detail/ublock-origin/{id}?hl=id"
      ))
      .as_deref(),
      Some(id)
    );
    assert_eq!(
      parse_web_store_id(&format!(
        "https://chrome.google.com/webstore/detail/ublock-origin/{id}"
      ))
      .as_deref(),
      Some(id)
    );
    assert_eq!(
      parse_web_store_id(&web_store_crx_url(id)).as_deref(),
      Some(id)
    );
    assert_eq!(parse_web_store_id("https://example.com/ext.zip"), None);
    assert_eq!(parse_web_store_id("https://chromewebstore.google.com/category/extensions"), None);
    assert!(web_store_crx_url(id).starts_with("https://clients2.google.com/service/update2/crx?"));
  }
}
