# Changelog

All notable changes to this project will be documented in this file.

## [1.8.1] - 2027-01-02

### Fixed
- **Narrow-screen & large-font layout wrapping**:
  - Stacked the Tasks header speed summary (`↓` / `↑`) directly beneath the `Downloads` title and enforced single-line rendering on speed labels so upload speeds never wrap into a vertical column next to the Settings icon on narrow displays or scaled fonts.
  - Stacked task status badges (`DOWNLOADING`, `SEEDING · ratio`) above the downloaded/total size progress line with single-line ellipsis so status labels never break mid-word across lines.

## [1.8.0] - 2026-12-26

### Added
- **Google Play Store Readiness**:
  - Updated `targetSdk` to **Android 16 (API 36)** and set `applicationId` to `com.antimirov.betterdownloadstationclient` (`Better Download Station Client`).
  - Added an in-process **Demo Mode** button on the bottom right of the login screen (`DemoNasServer`) with sample legal open-source download tasks, live progress, BT search, and offline country flags so testers and reviewers can explore every screen without a live NAS.
  - Added `PRIVACY_POLICY.md` and an in-app **Privacy Policy** link in Settings → About.
  - Extended `.github/workflows/android.yml` to build and sign the Play Store **`.aab`** alongside the GitHub Release `.apk` in the secret-isolated signing job.
- **100% Offline IP Geolocation**: Bundled a compressed CC0 IPv4-to-country database (`res/raw/ipv4_country.gz`, 334k ranges) with O(log N) binary search, replacing cleartext `http://ip-api.com` calls so zero peer/tracker IPs leave the device.

### Security & Reliability
- **Pinning `HostnameVerifier`**: Replaced the permissive `(hostname, session) -> true` verifier in `SynologyClient` with a pinning-aware verifier that checks the platform default verifier first and otherwise validates the peer leaf certificate's SAN/CN or SHA-256 TOFU pin.
- **Android 15/16 Foreground Service Timeout Handling**: Overrode `SmartDownloadService.onTimeout()` to stop cleanly when the OS 6-hour `dataSync` limit is reached, and wired `CertPinStore` into `SmartDownloadService`'s `SynologyClient`.

## [1.7.3] - 2026-12-26

### Performance
- **Fast cold-start session restore**: Reuses the persisted encrypted `_sid` and disk-cached Synology API metadata on launch so a warm session validates in **1 HTTP request** instead of 4 (`probe` → `SYNO.API.Info?query=all` → `login` → `getInfo`), and an expired session (e.g. after 12h idle) skips both probing and API discovery to re-authenticate directly in 2 requests.
- **HTTPS keep-alive & TLS session resumption**: Caches the platform `X509TrustManager`, `HostnameVerifier`, and per-host pinned `SSLSocketFactory` instead of rebuilding a fresh `SSLContext` and reloading the system CA trust store on every HTTPS request, and avoids tearing down healthy sockets with `conn.disconnect()` after clean responses.
- **Narrowed `SYNO.API.Info` discovery**: Queries only the 16 Synology WebAPIs Better DS Get uses (~1.5 KB) instead of `query=all` (~100 KB).
- **Automatic Relay-to-LAN upgrade**: Remembers the last working direct LAN URL and checks it first when the saved endpoint is a `*.quickconnect.to` relay, so returning to home Wi-Fi upgrades back to LAN instead of staying stuck on a slow remote relay.

## [1.7.2] - 2026-12-20

### Security
- **Encrypted credential storage** ([#10](https://github.com/antimirov/better-ds-get/issues/10)): The saved NAS password and session id are now encrypted at rest with an Android Keystore-backed AES-GCM key (existing plaintext values migrate automatically on first load), and the preferences file is excluded from cloud backup and device transfer. Credential deletion is flushed synchronously.
- **TLS certificate pinning instead of trust-all** ([#9](https://github.com/antimirov/better-ds-get/issues/9)): HTTPS connections now validate via the platform trust store when the certificate chain and hostname check out, and otherwise pin the NAS leaf certificate on first use (SHA-256, per host:port); a changed certificate is rejected with a "Trust new certificate" recovery prompt on the login screen instead of being silently accepted. Connection Info no longer claims "HTTPS / SECURE" — it shows `HTTPS`, `HTTPS (pinned cert)`, or `HTTP (cleartext)`.
- **HTTPS by default for bare addresses** ([#14](https://github.com/antimirov/better-ds-get/issues/14)): typing a host without a scheme now defaults to `https://host:5001` instead of cleartext HTTP; explicit `:5000` still means HTTP, other ports default to HTTPS, and an explicit `http://` is honoured.

### Fixed
- **Safer .torrent intent handling** ([#11](https://github.com/antimirov/better-ds-get/issues/11)): .torrent files from other apps and the file picker are now read off the UI thread with a 20 MB cap and a bencode sanity check, so a huge or bogus file can no longer freeze or crash the app at startup; oversized/invalid files show an error instead. Magnet links are no longer logged in full (tracker passkeys) or URL-decoded as a whole (which corrupted encoded `dn=`/`tr=` values), and received torrents are no longer copied into the cache directory.
- **BT Search start/stop races** ([#12](https://github.com/antimirov/better-ds-get/issues/12)): a failed search start no longer leaves the UI spinning on a dead task, stopping during start cleans up the just-created NAS search task instead of orphaning it, concurrent starts are serialized, and stale poll results cannot overwrite newer ones.
- **Clear failed tasks** ([#13](https://github.com/antimirov/better-ds-get/issues/13)): now clears every failed status (e.g. out-of-space, invalid torrent, permission denied), not only generic errors.

## [1.7.1] - 2026-12-20

### Fixed
- **Slow / failing session restore** ([#5](https://github.com/antimirov/better-ds-get/issues/5)): Restore no longer attempts a full login against the stale saved LAN/WAN/relay endpoint (which hung under "Authorizing session..." for the whole timeout before QuickConnect was consulted). The saved endpoint is now trusted only after a short reachability probe, QuickConnect resolution returns ordered candidates that are tried until one fully connects (with one re-resolution retry), `getInfo` network failures correctly trigger fallback instead of dropping to the Login screen, credentials are persisted only after the endpoint validates, and a failed restore now shows the error. Manual Connect likewise tries QuickConnect candidates in order.

## [1.7.0] - 2026-12-19

### Added
- **Torrent Ratio Percentage & Max Seeding Ratio** ([#1](https://github.com/antimirov/better-ds-get/issues/1), [#4](https://github.com/antimirov/better-ds-get/pull/4)): Displays a `Ratio:` row in Task Detail → **Info** for BT tasks (including configured max seeding ratio or `Unlimited` when available) and a compact ratio on `SEEDING` task cards (`SEEDING · 42.9% / 150%`). Fetches the global setting via `SYNO.DownloadStation2.Settings.BT` (`get`) with a safe `try/catch` fallback to `SYNO.DownloadStation.Info` (`getconfig`).
- **Automated Signed APK CI/CD**: Added `.github/workflows/android.yml` to run unit/integration tests, build the signed release APK, and publish GitHub Releases automatically on `v*` tags.

### Changed
- **Java-Only Repository Layout**: Retired all legacy JavaScript / TypeScript / React Native / Expo files (`App.tsx`, `index.ts`, `src/`, `plugins/`, `assets/`, `app.json`, `eas.json`, `package.json`, `package-lock.json`, `tsconfig.json`) and promoted `native-android/` to the repository root.

## [1.6.0] - 2026-11-25

### Changed
- **Pure Native Android (Java) Rewrite**: Rewrote the app from React Native / Expo into pure Android Java (`native-android/`) with zero external runtime dependencies, reducing the release APK size from ~61 MB to ~609 KB and eliminating JS bridge cold-start overhead.
- **Direct In-Memory `.torrent` Multipart Upload**: Replaced base64 temp-file staging with direct in-memory ordered multipart streaming in `SynologyClient`.
- **UI & Visual Refinements**: Added colored up/down speed arrows and color-coded progress text in the Tasks list, live step-by-step progress labels during session restore and QuickConnect resolution, an inline download spinner on Search rows with instant optimistic task cards on Tasks, keyboard-aware scrollable login screen (`WindowInsets.Type.ime()`), preserved login form fields across 2FA/OTP prompts with an inline Connect spinner, `(Default)` destination folder label, and tighter Task Info URL / file path middle-ellipsizing.

### Added
- **QuickConnect Relay & Roaming Re-Resolution**: Falls back to Synology QuickConnect Relay (`relay_dn` / `request_tunnel`) when direct LAN/WAN/DDNS ports are unreachable (e.g., without router port forwarding), and automatically re-resolves QuickConnect IDs on `NetworkError` during session restore or reconnect with self-signed HTTPS probe support.
- **Automated Test Suite**: Added 37 JUnit & `MockWebServer` unit/integration tests covering Synology WebAPI v1/v2 flows, QuickConnect Relay fallback, search state machine, `.torrent` intents, and UI invariants.

## [1.5.1] - 2026-11-06

### Changed
- **Respect DSM User-Configured Search Engines**: BT Search now uses `module: 'enabled'` and discovers user-specific engine configurations via `SYNO.DownloadStation2.Settings.BTSearch`, avoiding dead or disabled plugins.
- **Settings & Actions Layout**: Optimized the Settings modal layout to fit without scrolling. Moved the app information to a dedicated "About Better DS Get" modal with a single clean version indicator.

### Fixed
- **Concurrent Request Abort & Timeout Isolation**: Replaced the shared client abort controller with an isolated set of per-request abort controllers, preventing background download tracking from interrupting active search requests.
- **Search Engine Result Attribution**: Enhanced result counting and engine progress tracking across different module ID formats returned by DSM 7.

## [1.5.0] - 2026-09-26

### Added
- **Torrent Intent Destination Selection**: Opening `.torrent` files from external applications (such as Firefox, Chrome, or file managers) now opens the Add Task modal with the destination folder selector, allowing you to select or change the download folder before uploading instead of forcing the default share.
- **Cold-Start & Auth Intent Queue**: Incoming intent URLs and torrent files are now reliably queued across the entire startup lifecycle, persisting through cold-start delays, authentication, and two-factor MFA prompts without dropping tasks.
- **Enhanced Torrent Content URI Detection**: Native `TorrentIntentHelper` now resolves file display names via `OpenableColumns.DISPLAY_NAME` from Android's `ContentResolver`, ensuring torrent files from opaque download providers (e.g. Firefox download manager) are properly detected and copied to cache.
- **Native Background Timer**: Integrated `react-native-background-timer` to ensure foreground speed tracking and live speedometer notifications survive Android Doze and deep sleep states.

### Changed
- **Decoupled Notification & Polling Loop**: The notification clock now updates continuously every 3 seconds independently of network requests, preventing notification freezes while waiting for slow NAS responses.
- **Cached Synology Client**: Background checks now reuse the API discovery cache and client instance, reducing network round-trip overhead by over 50%.
- **Updated onNewIntent Intent Handling**: Added `setIntent(intent)` in `MainActivity` to ensure warm-start intents update Android activity state reliably.

### Fixed
- **Unknown Status 14**: Mapped Synology Download Station's `unknown_14` status code explicitly to "extracting".
- **Intent Upload Error Handling**: If an intent upload fails, the modal remains open with clear feedback rather than silently discarding the task.

## [1.4.0] - 2026-03-08

### Added
- **Expandable Engine Status Panel**: Tapping the search status bar now reveals a per-engine breakdown showing each engine's name, number of results found, and status (Searching / Finished). Auto-expands on search start, auto-collapses when all engines finish.
- **Sortable Search Results**: Results can now be sorted by **Seeds** (default, descending) or **Size**. Tapping the same sort option again flips the direction (toggle). Active sort key is highlighted with a direction chevron.
- **Clear Results Button**: A "Clear" button in the sort bar allows quickly resetting the search without navigating away.
- **About Section in Settings**: Displays app version, author name, contact email link, and the new app icon. The entire Settings modal is now scrollable to accommodate smaller screens and dismissible by tapping the backdrop.
- **MFA / 2FA On-Demand**: The OTP code field in the Login screen is now hidden by default and only appears when the server requires two-factor authentication, matching the original DS Get behavior.
- **Smart Foreground Service**: Live 3-second polling speedometer for active downloads, implemented via `@notifee/react-native`. Android 14 compatible.
- **Background Notifications**: App now uses a modern background task service (`expo-background-task`) to check the Download Station state every 15 minutes while the app is closed, sending a local notification if a task finishes or fails.
- **Custom App Icon**: Added a sleek, bespoke app icon featuring green (download) and red (upload) arrows spanning the screen.

### Changed
- **Search Timeout & Limits**: Reduced network timeout to 30 seconds with retry logic. Increased search result fetching from 100 to **300** items to capture more results from slower NAS search plugins (like 1337x) in a single poll.
- **Non-Blocking UI**: Eliminated all blocking `Alert.alert` dialogs in favor of native Android Toasts for success messages (adding tasks, uploading torrents).
- **Task Detail: Merged "Info" Tab**: The "General" and "Transfer" tabs have been merged into a single flat "Info" tab with logical ordering — no dividers or duplicated fields.
- **Task Detail: Smart ETA Display**: "Time Left" now shows "Unknown" instead of "Calculating..." when a torrent is stalled with 0 speed.
- **Task Detail: Piece Count for Finished Tasks**: Shows "All complete" instead of "0 / N" for finished torrents (DSM doesn't populate this field once complete).
- **Task Detail: Piece Count for Stalled Tasks**: Shows "Unknown (DSM quirk)" instead of "0 / N" when download has data but API reports 0 pieces.
- **Task Detail: "Clear" vs "Delete"**: The action button for finished tasks now shows "Clear" (x-circle icon) instead of "Delete" (trash icon) to avoid alarming users.
- **Task Detail: Scrollable Tracker & Peers Tabs**: Fixed lists being cut off — both tabs now scroll correctly.
- **Add Task: Intent-Aware Modal**: Opening a magnet link from an external app now hides the unrelated "Upload .torrent File" button.
- **Back Button**: Pressing Android Back on the main screen now exits the app to the home screen rather than doing nothing.

### Fixed
- **Unknown Status**: Mapped the Synology `unknown_14` status code explicitly to "extracting".
- **Repeated Search Degradation**: Searching the same query multiple times progressively returned fewer results (down to 0). Root cause: `btSearchClean` was fire-and-forgotten concurrently with `btSearchStart`, causing a NAS-side race. Cleanup is now `await`-ed before starting a new search.
- **Per-Engine Progress Always "0/N done"**: A field-name mismatch — the app looked up engines by `name`, but the NAS uses `id` (e.g. `the_pirate_bay`). Fixed with `id → name → displayname` fallback.
- **Engine Status Synthesis**: For NAS versions that don't return per-engine status, the app now synthesizes it by counting `module_id` occurrences in results. An engine is marked "Finished" as soon as it returns ≥1 result.
- **Search Race Condition — Invalid task ID**: Rewrote the search polling loop with a proper abort-ref pattern (`isPollingActive` + `pollTimerId` refs). Eliminated the double-poll bug that caused "Invalid task ID" errors and results resetting from 57 to 0.
- **Search Status Row Overflow**: The "Stop" button was cut off the right edge of the screen due to a missing `flex: 1` on the status info container.
- **Expo Dev URL Triggering "Add Task"**: The app was treating Expo Go's own `exp://…` startup URL as a magnet link intent, opening the Add Task modal on every launch in development mode.
- **Total Peers "Not Available"**: The Total Peers field now falls back to the sum of connected seeders + leechers when the API doesn't provide a dedicated total.
- **Delete Confirmation**: Removed the dangerous "Delete Task AND Data" option from the removal confirmation dialog. The only option is now "Remove" which always keeps the downloaded file on the NAS.
- **Hardware Back Button (Exit App)**: Explicitly call `BackHandler.exitApp()` on the root navigation screen so the Android back button reliably minimizes/exits the app instead of doing nothing.
- **Hardware Back Button (Popups)**: Made the "Remove Task" alert `{ cancelable: true }` so the Android back button successfully dismisses the popup instead of ignoring it.

## [1.3.0] - 2026-02-25

### Added
- **Native Intent Filters**: The app now officially intercepts `magnet:` links and `.torrent` files from third-party apps like Firefox and Chrome.
- **Deep Linking**: Incoming URL support for "opening" links into the app from the browser or other platforms.
- **Safe Content Handlers**: Implemented a native Android plugin to safely copy protected `content://` URIs (like from Firefox) to a readable cache before processing.

## [1.2.0] - 2026-02-24

### Added
- **Selective Download (Polling API v2)**: Finalize torrent file selection before adding to queue, using the robust `SYNO.DownloadStation2.Task.List.Polling` (v2) API found in the official WebUI.
- **Torrent Upload Upgrade**: Enhanced `.torrent` file submission using `SYNO.DownloadStation2.Task.create` (v2) with explicit file size parameters and strict multipart ordering.
- **Real-Time Task Monitoring**: 5-second background polling in the Task Detail screen for live speed, progress, and seeder updates.
- **"Time Left" (ETA)**: Integrated time-to-completion estimates in the Transfer tab.
- **Estimated Wait Time**: General tab now shows the position/time in queue for waiting tasks.
- **"Tech Nerd" Tracker Tab**: Advanced tracker metadata including geolocation flags, protocol badges (UDP/HTTPS/HTTP), port numbers, and seed/peer icons.
- **Intelligent Tracker Sorting**: Trackers are now automatically sorted by status (Working first) and then by seed count.
- **Visual Progress Bars**: Sleek, status-colored progress bars in the main task list.
- **Peer Geolocation**: Country flags in the peer list based on IP addresses (using ip-api.com).
- **Target Folder Selection**: Choose a download destination at the time of task creation across all screens (Search, URL, File).
- **Recent Folders History**: The app remembers your last 5 used destinations for 1-tap access using local storage.
- **Android Back Button Support**: Added hardware back button support to all modals (Add Task, Settings, Folder Picker, etc.) for better platform parity.

### Changed
- **Layout Optimization**: Eliminated 60px of redundant header padding to maximize screen space using global `SafeAreaView`.

### Fixed
- **Deprecation Clean-up**: Migrated from `SafeAreaView` to `react-native-safe-area-context` to resolve build warnings.

## [1.1.0] - 2026-02-23

### Added
- **Integrated BT Search**: Directly search for torrents from the app using NAS-configured search engines.
- **QuickConnect Support**: Resolve Synology QuickConnect IDs to IP addresses automatically.
- **Connection Details Overlay**: Technical popup showing resolved URLs, SSL status, and session metadata.
- **Password Persistence**: Option to remember the login password for faster sessions.
- **Soft Logout**: Disconnect without wiping "Remember Me" credentials.
- **Improved UI**: Monospaced font for technical details, better layout for long URLs, and background search persistence.

### Fixed
- **API Error 120**: Fixed multipart field scrambling in torrent uploads using a custom-ordered raw byte builder.
- **Smart Fallback**: Automatic fallback to V1 API if V2 createTask fails with reserved error codes.
- **Session Timeouts**: Implemented periodic keep-alive pings to prevent annoying logouts.

## [1.0.0] - 2026-02-20

### Added
- Initial release with core Download Station functionality.
- Task listing, pausing, resuming, and deletion.
- Magnet link and URL task creation.
- File listing inside tasks with priority support (skip/unskip).
- Destination folder selection and persistence.
- Robust Synology API client with session management.
