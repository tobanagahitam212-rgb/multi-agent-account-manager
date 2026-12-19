# Fake GPS research & implementation notes

Verified 2026-12-19 via the public GitHub API
(`GET https://api.github.com/repos/OWNER/REPO`, plus `/contents` and
`/license` where noted). Star counts move; re-check before quoting.

## Candidates

| Repo | Stars | Forks | License (API) | Last push | Archived | Approach |
| --- | ---: | ---: | --- | --- | --- | --- |
| [ZCShou/GoGoGo](https://github.com/ZCShou/GoGoGo) | 12,162 | 1,392 | GPL-3.0 | 2026-12-16 | No | Android debug (mock location) API + Baidu Map, free-move joystick |
| [mcastillof/FakeTraveler](https://github.com/mcastillof/FakeTraveler) | 1,625 | 200 | GPL-3.0 | 2026-05-14 | No | Mock location app (React Native), pick a point on a map |
| [noobexon1/XposedFakeLocation](https://github.com/noobexon1/XposedFakeLocation) | 816 | 123 | MIT | 2026-12-02 | No | Xposed/LSPosed module — needs root/framework, spoofs without mock-location setting |
| [xiangtailiang/FakeGPS](https://github.com/xiangtailiang/FakeGPS) | 479 | 101 | **none found** | 2026-03-07 | No | GPS simulator, joystick direction keys, continuous output |

Notes per candidate:

- **ZCShou/GoGoGo** — by far the most popular and actively pushed
  (2026-12-16). Its feature set is the reference for what a fake-GPS
  app feels like: mock providers + a joystick you can hold to walk.
  But it is **GPL-3.0** and built around Baidu Map.
- **mcastillof/FakeTraveler** — well-known, F-Droid friendly, but also
  **GPL-3.0** and point-and-teleport rather than joystick movement.
- **noobexon1/XposedFakeLocation** — MIT and active, but it is an
  Xposed module: it requires LSPosed/root, which Multi Muse users do
  not have. Not usable as the mechanism, whatever the license.
- **xiangtailiang/FakeGPS** — joystick walking simulator, but contrary
  to the initial shortlist note it is **not MIT**: the GitHub API
  reports `license: null`, `GET /repos/xiangtailiang/FakeGPS/license`
  returns 404, and the repo root has no LICENSE file (checked
  2026-12-19). No license means all rights reserved by default — code
  must not be copied.

## Decision

This repo is **Apache-2.0**. GPL-3.0 code (GoGoGo, FakeTraveler)
cannot be copied into it without relicensing the combined work under
GPL-3.0, and FakeGPS has no license granting any use. So **no code was
copied from any candidate**. Instead the general, uncopyrightable
approach those apps share was implemented from scratch:

- official Android test providers (`addTestProvider` /
  `setTestProviderLocation`) on gps + network + fused (API 31+),
  requiring the user to select Multi Muse as the mock location app;
- a position + speed (m/s) + bearing (degrees) movement model,
  advanced once per second along a great circle, with real
  `speed`/`bearing` filled into each `Location`;
- joystick-style controls: continuous movement and discrete steps.

Inspiration attribution: the joystick movement UX follows the pattern
popularized by ZCShou/GoGoGo and xiangtailiang/FakeGPS. No source,
assets, or text were taken from them.

## What was implemented

`MockLocationManager.kt` (Android plugin):

- `start/stop/status` keep their existing signatures and meaning.
  `start` is now idempotent and self-healing: re-starting while active
  moves the anchor without flickering providers or killing movement;
  if previously-added providers turn out to be revoked, it recreates
  them once before reporting failure.
- Movement: every 1 s tick advances the position by
  `speed * actual elapsed time` (elapsed-realtime based, capped at
  5 s per tick so doze/wake is not a teleport) using the spherical
  great-circle destination formula. Antimeridian crossings normalize
  longitude to [-180, 180); pole crossings flip longitude ~180°.
- `Location.speed` / `Location.bearing` carry the real movement
  values (previously hard-coded 0). Static mocking keeps the last
  heading with speed 0.
- Honest failure: providers that refuse a push are dropped; if all
  refuse mid-session (mock app deselected), pushing stops and
  `status().error` explains instead of claiming a live mock. Partial
  refusal is reported as a warning in `status().error` while the
  remaining providers keep working.
- `stop()` is a clean stop: tick cancelled, providers disabled and
  removed, movement reset to 0.
- No random jitter, deliberately: it would fight the accuracy the
  user chose and make joystick movement non-deterministic. The
  accuracy field already communicates fix uncertainty.

`src-tauri/src/fake_location.rs` (webview override): added the same
movement math as pure, unit-tested Rust helpers
(`destination_point`, `normalize_bearing_deg`,
`normalize_longitude_deg`) so the webview position can later advance
in lockstep with the Android mock. Not wired to settings yet:
`FakeLocationSettings` in `storage.rs` has no speed/bearing fields,
so the injected geolocation still reports a static position with
`heading: null, speed: null`.

## New Android API (for the coordinator's joystick UI)

All on `MockLocationManager`, all return `String?` (null = success,
otherwise an Indonesian error message), all require `start()` first
except `stopMovement`:

```kotlin
fun setMovement(context: Context, speedMps: Double, bearingDeg: Double): String?
// Continuous joystick movement. speedMps clamped to [0, 100] (360 km/h);
// bearingDeg any finite value, normalized to [0, 360), clockwise from
// north. Speed 0 = stop moving, keep bearing as last heading.
// Safe at drag frequency: state updates immediately, provider pushes
// throttled to one per 200 ms (plus the regular 1 s tick).

fun stopMovement(context: Context): String?
// Stop moving, keep mocking current position. Idempotent, also safe
// when mock is inactive.

fun moveStep(context: Context, bearingDeg: Double, meters: Double): String?
// One discrete step (arrow buttons / joystick tap), meters clamped to
// ±10_000, negative = backwards. Pushed immediately with a transient
// speed/bearing; continuous movement settings unchanged.
```

`Status` gained fields (existing fields unchanged):

```kotlin
val latitude: Double   // current, possibly moving, position
val longitude: Double
val speedMps: Double   // 0 when inactive or static
val bearingDeg: Double // current/last heading, [0, 360)
val moving: Boolean    // mockActive && speedMps > 0
```

Suggested joystick presets: walk 1.4 m/s, run 3 m/s, cycle 6 m/s,
drive 14 m/s (~50 km/h). Bearing from joystick angle:
`bearingDeg = (degrees(atan2(dx, -dy)) + 360) % 360` for screen
coordinates where up is north.

### Wiring still needed (files owned by other workers — not done here)

1. `AccountSessionPlugin.kt`: add arg classes + commands, and include
   the new status fields in the existing `getMockLocationStatus` /
   `setMockLocation` responses:

   ```kotlin
   @InvokeArg
   class MockMovementArgs {
       var speedMps: Double = 0.0
       var bearingDeg: Double = 0.0
   }

   @InvokeArg
   class MockStepArgs {
       var bearingDeg: Double = 0.0
       var meters: Double = 0.0
   }

   @Command
   fun setMockMovement(invoke: Invoke) {
       val args = invoke.parseArgs(MockMovementArgs::class.java)
       val error = MockLocationManager.setMovement(activity, args.speedMps, args.bearingDeg)
       // resolve with the same JSObject shape as getMockLocationStatus,
       // using `error` for the "error" field
   }

   @Command
   fun moveMockStep(invoke: Invoke) {
       val args = invoke.parseArgs(MockStepArgs::class.java)
       val error = MockLocationManager.moveStep(activity, args.bearingDeg, args.meters)
       // resolve like above
   }
   ```

   In the status JSObjects add: `latitude`, `longitude`, `speedMps`,
   `bearingDeg`, `moving` from `status`.

2. `src-tauri/plugins/account-session/src/lib.rs`: extend
   `MockLocationStatus` with `#[serde(default)]` fields
   `latitude: f64, longitude: f64, speed_mps: f64, bearing_deg: f64,
   moving: bool`, and add `set_mock_movement(app, speed_mps,
   bearing_deg)` / `move_mock_step(app, bearing_deg, meters)` calling
   `run_mobile_plugin_async("setMockMovement", ...)` /
   `("moveMockStep", ...)` like `set_mock_location` does.

3. `src-tauri/src/lib.rs`: extend `MockLocationStatusOut` the same
   way, add `set_mock_movement` / `move_mock_step` Tauri commands
   (manager-webview guard like the existing mock commands), register
   them next to `get_mock_location_status, apply_mock_location` in
   the invoke handler, and let Tauri regenerate permissions.

4. Optional, for webview lockstep: add `speed_mps`/`bearing_deg`
   (and a moving anchor timestamp) to `FakeLocationSettings` in
   `storage.rs`, then use `fake_location::destination_point` when
   building the JS so `coords.heading`/`coords.speed` are real.

## Testing

- Movement math verified with a standalone Python replica of the
  formula (same constants): 1° east at the equator, 60 × 1 s walking
  ticks from Toronto (43.65, -79.38) equal one 84 m step and land at
  43.650755, -79.38, driving east 13.9 m/s for 60 s covers 834 m,
  antimeridian crossings both directions, north/south pole crossings,
  bearing wrap (450° = 90°), negative step = opposite bearing, zero
  distance identity, and 3,600 ticks at the 100 m/s cap stay finite
  and in range. All passed.
- The same cases exist as Rust unit tests in `fake_location.rs`
  (`cargo test fake_location`).
- Kotlin was not compiled in this environment (no JDK/Android SDK);
  it needs the normal Android build. On-device check: select Multi
  Muse as mock location app, start mock at Toronto, call
  `setMovement(1.4, 0.0)`, watch `status().latitude` grow ~0.0000126°/s
  and another app (e.g. a GPS status app) show speed ≈ 1.4 m/s,
  bearing ≈ 0°. Then deselect the mock app in Developer Options and
  confirm `status()` reports `mockActive=false` with an error within
  ~1 s, and that `start()` again (after re-selecting) recovers.

## Limitations

- Still requires Developer Options + selecting Multi Muse as the
  mock location app; without that Android refuses and we say so.
- Apps can detect mock locations (`Location.isMock` on API 31+);
  this is the official mechanism, not a stealth spoof. The Xposed
  route that hides it needs root/LSPosed and was rejected above.
- Google Play services' fused provider may blend or ignore test
  providers on some devices; gps/network are always pushed too.
- Spherical-Earth math: < 0.5% distance error vs WGS84 geodesic,
  negligible at joystick speeds next to GPS accuracy.
- Movement only advances while the app process lives; if Android
  kills the app, the mock stops with it (providers are removed by
  the system when the mock app dies).
