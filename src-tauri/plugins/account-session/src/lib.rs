#[cfg(mobile)]
use serde::{Deserialize, Serialize};
#[cfg(mobile)]
use tauri::{
  ipc::Channel,
  plugin::{Builder, PluginHandle, TauriPlugin},
  AppHandle, Manager, Runtime,
};

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_account_session);

#[cfg(mobile)]
pub struct MobileSessionBridge<R: Runtime>(pub PluginHandle<R>);

#[cfg(mobile)]
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OpenMobileAccountPayload {
  pub provider_id: String,
  pub provider_name: String,
  pub uuid: String,
  pub alias: String,
  pub auto_alias: bool,
  pub entry_url: String,
  pub allowed_hosts: Vec<String>,
  pub proxy_url: Option<String>,
  pub timezone: Option<String>,
  pub timezone_init_script: Option<String>,
  /// Structured fake-location + effective timezone/locale JSON for the
  /// GeckoView built-in content script (the init script string alone
  /// cannot be parsed back reliably on the Android side).
  #[serde(default)]
  pub fake_location_json: Option<String>,
  pub switch_seq: u64,
  pub view_instance_id: u64,
  pub is_cold_start: bool,
  #[serde(default)]
  pub desktop_bridge_script: Option<String>,
  /// Browser-extension content-script runtime, delivered separately from
  /// the desktop bridge so it can be registered as a document-start
  /// script (Android `addDocumentStartJavaScript`, iOS atDocumentStart).
  #[serde(default)]
  pub extension_script: Option<String>,
  /// JSON array for the Android account toolbar puzzle panel (installed
  /// browser extensions: name/icon/enabled/popup/options/messages),
  /// built by `chrome_extensions::build_extension_panel_json` from the
  /// same storage the manager UI uses.
  #[serde(default)]
  pub extension_panel_json: Option<String>,
  /// Absolute path of `<app_data_dir>/browser-extensions`, so the native
  /// panel/popup serves installed extension files from the real storage
  /// instead of guessing Tauri's Android data dir.
  #[serde(default)]
  pub extensions_root: Option<String>,
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileCapabilitiesResponse {
  pub multi_profile_supported: bool,
  pub profile_names: Vec<String>,
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum MobileSessionEvent {
  #[serde(rename_all = "camelCase")]
  PageCommitVisible {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    url: String,
  },
  #[serde(rename_all = "camelCase")]
  IdentityDetected {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    identity: String,
    #[serde(default)]
    avatar_url: Option<String>,
    #[serde(default)]
    quota_text: Option<String>,
    #[serde(default)]
    quota_percent: Option<u8>,
    #[serde(default)]
    quota_detail_json: Option<String>,
  },
  #[serde(rename_all = "camelCase")]
  SessionFailed {
    switch_seq: u64,
    view_instance_id: u64,
    reason: String,
  },
  #[serde(rename_all = "camelCase")]
  ActivityClosed {
    switch_seq: u64,
    view_instance_id: u64,
  },
  #[serde(rename_all = "camelCase")]
  ExternalAuthUnavailable {
    switch_seq: u64,
    view_instance_id: u64,
    reason: String,
    #[serde(default)]
    url: Option<String>,
  },
  /// User returned from an external connect/OAuth tab (Custom Tab or
  /// native app) to the account activity. The manager refreshes the
  /// account status; connector Connected itself is only ever proven by
  /// the Android-side server verification, never assumed from return.
  #[serde(rename_all = "camelCase")]
  ExternalAuthReturned {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
    #[serde(default)]
    auth_host: Option<String>,
    #[serde(default)]
    connector_slug: Option<String>,
  },
  #[serde(rename_all = "camelCase")]
  OAuthCallback {
    url: String,
  },
  #[serde(rename_all = "camelCase")]
  RecreateRequested {
    previous_switch_seq: u64,
  },
  #[serde(rename_all = "camelCase")]
  AppForegrounded {},
  #[serde(rename_all = "camelCase")]
  UpdateProgress {
    stage: String,
    downloaded: u64,
    #[serde(default)]
    total: Option<u64>,
    #[serde(default)]
    percent: Option<u8>,
    message: String,
  },
  #[serde(rename_all = "camelCase")]
  SessionLoggedOut {
    provider_id: String,
    uuid: String,
    switch_seq: u64,
    view_instance_id: u64,
  },
  #[serde(rename_all = "camelCase")]
  DesktopActionRequested {
    switch_seq: u64,
    view_instance_id: u64,
    request_id: String,
    raw_json: String,
    approved_by_user: bool,
  },
  /// Puzzle-panel toggle in the Android account toolbar. Rust persists
  /// the enabled flag (same `meta.json` as the manager UI), rebuilds the
  /// content-script runtime and pushes it back via `update_extensions`,
  /// which re-registers the document-start script and reloads the page.
  #[serde(rename_all = "camelCase")]
  ExtensionToggleRequested {
    switch_seq: u64,
    view_instance_id: u64,
    extension_id: String,
    enabled: bool,
  },
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileFetchTextResponse {
  pub status: u16,
  pub body: String,
}

#[cfg(target_os = "android")]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AndroidInstallApkResponse {
  pub status: String,
  pub message: String,
}

#[cfg(mobile)]
pub fn init<R: Runtime>() -> TauriPlugin<R> {
  Builder::new("account-session")
    .setup(|app, api| {
      #[cfg(target_os = "android")]
      let handle =
        api.register_android_plugin("com.hendra.musemultiapp", "AccountSessionPlugin")?;
      #[cfg(target_os = "ios")]
      let handle = api.register_ios_plugin(init_plugin_account_session)?;
      app.manage(MobileSessionBridge(handle));
      Ok(())
    })
    .build()
}

#[cfg(mobile)]
pub async fn subscribe_events(
  app: &AppHandle,
  channel: Channel<serde_json::Value>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "subscribeEvents",
      serde_json::json!({ "channel": channel }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn set_ui_language(
  app: &AppHandle,
  english: bool,
  language: &str,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "setUiLanguage",
      // `english` is the legacy boolean (true for both id/en so native
      // strings never fall back to Mandarin); `language` carries the real
      // id/en choice for newer native UI. iOS ignores the extra field.
      serde_json::json!({ "english": english, "language": language }),
    )
    .await
    .map(|_| ())
    .map_err(|err| err.to_string())
}

#[cfg(mobile)]
pub async fn check_capabilities(app: &AppHandle) -> Result<MobileCapabilitiesResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("checkCapabilities", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn open_account_session(
  app: &AppHandle,
  payload: OpenMobileAccountPayload,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>("openAccountSession", payload)
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn update_account_title(
  app: &AppHandle,
  switch_seq: u64,
  title: &str,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "updateAccountTitle",
      serde_json::json!({ "switchSeq": switch_seq, "title": title }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn eval_active_webview_js(
  app: &AppHandle,
  switch_seq: u64,
  script: &str,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "evalActiveWebviewJs",
      serde_json::json!({ "switchSeq": switch_seq, "script": script }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn close_active_session(app: &AppHandle, switch_seq: u64) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "closeActiveSession",
      serde_json::json!({ "switchSeq": switch_seq }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn delete_profile(app: &AppHandle, uuid: &str) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "deleteProfile",
      serde_json::json!({ "uuid": uuid }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileImportedCookie {
  pub name: String,
  pub value: String,
  pub domain: String,
  pub path: String,
  pub secure: bool,
  pub http_only: bool,
  pub same_site: Option<String>,
  pub max_age_secs: Option<i64>,
}

#[cfg(mobile)]
pub async fn copy_profile_cookie(
  app: &AppHandle,
  uuid: &str,
  url: &str,
  text: Option<String>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "copyProfileCookie",
      serde_json::json!({ "uuid": uuid, "url": url, "text": text }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn import_profile_cookies(
  app: &AppHandle,
  uuid: &str,
  url: &str,
  cookies: Vec<String>,
  cookie_specs: Vec<MobileImportedCookie>,
  clear_hosts: Vec<String>,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "importProfileCookies",
      serde_json::json!({
        "uuid": uuid,
        "url": url,
        "cookies": cookies,
        "cookieSpecs": cookie_specs,
        "clearHosts": clear_hosts,
      }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileExportedCookie {
  pub name: String,
  pub value: String,
  pub domain: String,
  pub path: String,
  pub secure: bool,
  pub http_only: bool,
  pub same_site: Option<String>,
  pub max_age_secs: Option<i64>,
}

#[cfg(mobile)]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MobileExportCookiesResponse {
  cookies: Vec<MobileExportedCookie>,
}

#[cfg(mobile)]
pub async fn export_profile_cookies(
  app: &AppHandle,
  uuid: &str,
  allowed_hosts: Vec<String>,
  urls: Vec<String>,
) -> Result<Vec<MobileExportedCookie>, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: MobileExportCookiesResponse = bridge
    .0
    .run_mobile_plugin_async(
      "exportProfileCookies",
      serde_json::json!({ "uuid": uuid, "allowedHosts": allowed_hosts, "urls": urls }),
    )
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.cookies)
}

#[cfg(mobile)]
pub async fn open_external_url(app: &AppHandle, url: &str) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "openExternalUrl",
      serde_json::json!({ "url": url }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn open_auth_tab(app: &AppHandle, url: &str) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "openAuthTab",
      serde_json::json!({ "url": url }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "ios")]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct MobileWebAuthResponse {
  callback_url: String,
}

#[cfg(target_os = "ios")]
pub async fn authenticate_web_session(
  app: &AppHandle,
  url: &str,
  callback_scheme: &str,
  ephemeral: bool,
) -> Result<String, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: MobileWebAuthResponse = bridge
    .0
    .run_mobile_plugin_async(
      "authenticateWebSession",
      serde_json::json!({
        "url": url,
        "callbackScheme": callback_scheme,
        "ephemeral": ephemeral,
      }),
    )
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.callback_url)
}

#[cfg(mobile)]
pub async fn fetch_text(
  app: &AppHandle,
  url: &str,
  user_agent: &str,
  accept: Option<&str>,
) -> Result<MobileFetchTextResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "fetchText",
      serde_json::json!({
        "url": url,
        "userAgent": user_agent,
        "accept": accept,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
pub async fn http_request(
  app: &AppHandle,
  method: &str,
  url: &str,
  headers: std::collections::HashMap<String, String>,
  body: Option<String>,
) -> Result<MobileFetchTextResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "httpRequest",
      serde_json::json!({
        "method": method,
        "url": url,
        "headers": headers,
        "body": body,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileDeviceIdentity {
  pub device_id: String,
  pub device_name: String,
}

#[cfg(mobile)]
pub async fn get_device_identity(app: &AppHandle) -> Result<MobileDeviceIdentity, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("getDeviceIdentity", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(mobile)]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MobileScanQrResponse {
  pub content: String,
  pub cancelled: bool,
}

#[cfg(target_os = "android")]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct LocalNetworkPermissionResponse {
  granted: bool,
}

#[cfg(mobile)]
pub async fn ensure_local_network_permission(app: &AppHandle) -> Result<bool, String> {
  #[cfg(target_os = "android")]
  {
    let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
    let resp: LocalNetworkPermissionResponse = bridge
      .0
      .run_mobile_plugin_async("ensureLocalNetworkPermission", serde_json::json!({}))
      .await
      .map_err(|e| e.to_string())?;
    Ok(resp.granted)
  }
  #[cfg(target_os = "ios")]
  {
    let _ = app;
    Ok(true)
  }
}

#[cfg(mobile)]
pub async fn scan_qr_code(app: &AppHandle) -> Result<MobileScanQrResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("scanQrCode", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn save_download(
  app: &AppHandle,
  source: &std::path::Path,
  filename: &str,
  mime_type: &str,
) -> Result<String, String> {
  #[derive(Deserialize)]
  struct SavedDownload {
    location: String,
  }

  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let saved: SavedDownload = bridge
    .0
    .run_mobile_plugin_async(
      "saveDownload",
      serde_json::json!({ "source": source, "filename": filename, "mimeType": mime_type }),
    )
    .await
    .map_err(|err| err.to_string())?;
  Ok(saved.location)
}

#[cfg(target_os = "android")]
pub async fn download_and_install_apk(
  app: &AppHandle,
  url: &str,
  sha256: Option<&str>,
  filename: &str,
  user_agent: &str,
) -> Result<AndroidInstallApkResponse, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "downloadAndInstallApk",
      serde_json::json!({
        "url": url,
        "sha256": sha256,
        "filename": filename,
        "userAgent": user_agent,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MockLocationStatus {
  pub developer_options_enabled: bool,
  pub mock_active: bool,
  pub providers: Vec<String>,
  pub error: Option<String>,
  #[serde(default)]
  pub latitude: f64,
  #[serde(default)]
  pub longitude: f64,
  #[serde(default)]
  pub speed_mps: f64,
  #[serde(default)]
  pub bearing_deg: f64,
  #[serde(default)]
  pub moving: bool,
}

#[cfg(target_os = "android")]
pub async fn open_developer_settings(app: &AppHandle) -> Result<bool, String> {
  #[derive(Deserialize)]
  struct Resp {
    opened: bool,
  }
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  let resp: Resp = bridge
    .0
    .run_mobile_plugin_async("openDeveloperSettings", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())?;
  Ok(resp.opened)
}

#[cfg(target_os = "android")]
pub async fn mock_location_status(app: &AppHandle) -> Result<MockLocationStatus, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("getMockLocationStatus", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn set_mock_location(
  app: &AppHandle,
  enabled: bool,
  latitude: f64,
  longitude: f64,
  accuracy_m: f64,
) -> Result<MockLocationStatus, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "setMockLocation",
      serde_json::json!({
        "enabled": enabled,
        "latitude": latitude,
        "longitude": longitude,
        "accuracyM": accuracy_m,
      }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn set_mock_movement(
  app: &AppHandle,
  speed_mps: f64,
  bearing_deg: f64,
) -> Result<MockLocationStatus, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "setMockMovement",
      serde_json::json!({ "speedMps": speed_mps, "bearingDeg": bearing_deg }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn move_mock_step(
  app: &AppHandle,
  bearing_deg: f64,
  meters: f64,
) -> Result<MockLocationStatus, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "moveMockStep",
      serde_json::json!({ "bearingDeg": bearing_deg, "meters": meters }),
    )
    .await
    .map_err(|e| e.to_string())
}

/// Push a rebuilt extension runtime + panel list to the open Android
/// account activity after a puzzle-panel toggle. The activity replaces
/// its document-start script handler and reloads the account page, so
/// enabling injects and disabling actually removes content scripts/CSS.
/// Android only: iOS has no puzzle panel and never emits the toggle event.
#[cfg(target_os = "android")]
pub async fn update_extensions(
  app: &AppHandle,
  switch_seq: u64,
  extension_script: Option<String>,
  extension_panel_json: String,
) -> Result<(), String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async::<serde_json::Value>(
      "updateExtensions",
      serde_json::json!({
        "switchSeq": switch_seq,
        "extensionScript": extension_script,
        "extensionPanelJson": extension_panel_json,
      }),
    )
    .await
    .map(|_| ())
    .map_err(|e| e.to_string())
}

/// GeckoView extensions (Android): the single extension system shared
/// by the manager Me dialog and the account-browser puzzle panel.
#[cfg(target_os = "android")]
pub async fn gecko_list_extensions(app: &AppHandle) -> Result<serde_json::Value, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async("geckoListExtensions", serde_json::json!({}))
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn gecko_install_extension(
  app: &AppHandle,
  url: Option<&str>,
  path: Option<&str>,
  source_url: Option<&str>,
) -> Result<serde_json::Value, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "geckoInstallExtension",
      serde_json::json!({ "url": url, "path": path, "sourceUrl": source_url }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn gecko_set_extension_enabled(
  app: &AppHandle,
  id: &str,
  enabled: bool,
) -> Result<serde_json::Value, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "geckoSetExtensionEnabled",
      serde_json::json!({ "id": id, "enabled": enabled }),
    )
    .await
    .map_err(|e| e.to_string())
}

#[cfg(target_os = "android")]
pub async fn gecko_uninstall_extension(
  app: &AppHandle,
  id: &str,
) -> Result<serde_json::Value, String> {
  let bridge = app.state::<MobileSessionBridge<tauri::Wry>>();
  bridge
    .0
    .run_mobile_plugin_async(
      "geckoUninstallExtension",
      serde_json::json!({ "id": id, "enabled": false }),
    )
    .await
    .map_err(|e| e.to_string())
}
