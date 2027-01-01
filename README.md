# rsync (KMP + Compose Multiplatform client)

Cross-platform terminal for the **rsync** end-to-end-encrypted realtime file sync system, covering **Windows (Desktop JVM)** and **Android** (minSdk 26) with shared business logic, E2EE engine, network layer, local Room database, and Compose UI. File contents, paths, and the master passphrase never leave the device; the server still sees account email, space names, device name/platform, file/version counts, ciphertext sizes, and sync activity times.

## Usage

1. Deploy or get access to a `rsync-server` (see that repo's `docs/deployment.md`). The default address is `https://rsync-server.<your-subdomain>.workers.dev` (no custom domain required) or your custom domain.
2. On first launch, replace the pre-filled local development address (`http://127.0.0.1:8787`) with the full server origin, e.g. `https://rsync-server.<subdomain>.workers.dev`. Enter only the origin — do **not** append `/api/v1` (the client adds it) and do not use a sub-path reverse proxy (root-path deployment only).
3. Remote servers must be `https://`; plain `http://` is accepted only for loopback development (`127.0.0.1`/`localhost`/`[::1]`). LAN addresses such as `http://192.168.x.x:8787` are rejected. For the Android emulator against a host server, use `adb reverse tcp:8787 tcp:8787` and enter `http://127.0.0.1:8787` (`10.0.2.2` is rejected by the address validator).
4. Register/login. Changing the server address clears the previous server's tokens and requires signing in again. If the deployer moves to a custom domain and disables `workers.dev`, add the new hostname to the Turnstile widget first, then update the address in the app and sign in again.

**Deployer notes (client-visible configuration):** production requires all of `TURNSTILE_SECRET` (secret), `TURNSTILE_SITE_KEY` (wrangler var, served to native clients via `GET /api/v1/config`), and the dashboard build's `VITE_TURNSTILE_SITE_KEY`, all from the same widget with hostnames covering the actual domain. A `null` site key from `/config` only means the client cannot embed the widget — it does **not** mean Turnstile is off; the server still verifies tokens (and fails closed with 500 if the secret is missing). Email verification/password reset are enabled only when the deployer configures both `RESEND_API_KEY` and `EMAIL_FROM`; without them registration is immediately usable and login passwords cannot be recovered by email. Apply all D1 migrations before deploying a new Worker build (recovery envelopes and email verification need the newer schema).

## Modules

```text
rsync/
├── shared/
│   └── src/
│       ├── commonMain/      # crypto (Argon2id, BLAKE2b, SHA-256/HMAC/HKDF, libsodium XChaCha20), REST DTOs, ApiClient, controller contract
│       ├── jvmCommonMain/   # SyncEngine state machine, FolderWatcher, WsClient, Room DB, platform implementations shared by JVM/Android
│       ├── desktopMain/     # Ktor CIO, DPAPI secure store (entry is in composeApp)
│       ├── androidMain/     # Ktor OkHttp, Android Keystore secure store, context init
│       ├── commonTest/      # crypto vectors, E2EE round trip, API/URL tests
│       └── desktopTest/     # sync-engine tests + opt-in two-device integration test
├── composeApp/
│   ├── src/commonMain/      # Compose Material 3 UI (Login/Register, Vaults, Sync, Sessions, Settings)
│   ├── src/desktopMain/     # Compose Desktop window entry
│   └── src/androidMain/     # MainActivity, Turnstile WebView widget, SAF picker + background-sync settings UI, manifest/res
└── docs/                    # protocol, architecture, key-envelope-v2 references
```

## Implemented features

- **E2EE crypto**: pure-Kotlin Argon2id (RFC 9106, 64 MiB / 3 iterations / p=1, accepts the protocol's 32-byte salt), BLAKE2b/SHA-256/HMAC/HKDF-SHA256, HKDF-Expand-only subkeys (PRK = VaultKey, no Extract; `sync.v1.content`, `sync.v1.path`, `sync.v1.path_mac` — see protocol §1.3), XChaCha20-Poly1305 via `ionspin/kotlin-multiplatform-libsodium` for chunks, paths, metadata, and Vault key envelopes; 2 MiB fixed chunking with `[0x01 | nonce(24) | ciphertext | tag(16)]` wire format and exact AAD bindings.
- **Auth & tokens**: login/register with Turnstile fetched from the server's public `GET /api/v1/config`: Android embeds the widget in a WebView on the server origin; desktop has no embeddable WebView (and a localhost page would fail Turnstile's hostname binding), so it opens the server sign-in page in the browser and pastes the token; if the server reports no site key the widget cannot be embedded and login will fail in production (deployers must set `TURNSTILE_SITE_KEY`; only a local dev-bypass server accepts the placeholder token), manual paste is the desktop main path and an advanced fallback on Android (tokens are single-use and cleared on submit; on desktop, complete the widget on the server sign-in page without submitting the web login, then paste the unused token). Registration on servers with email verification returns `verification_required` and the app prompts to verify before signing in (the app has no resend/forgot-password entry — use the email links / server pages), access-token refresh on 401, refresh rotation persistence, session list/revoke, secure storage (Windows DPAPI via JNA / Android Keystore AES-GCM + SharedPreferences).
- **Sync engine**: local disk + Room snapshot + remote change deltas; 400ms debounced recursive directory watcher (WatchService + 45s reconcile fallback; on Android an opt-in foreground service keeps sync running with the UI closed — see the Android note below), startup full scan, missing-blob batching, 4-way concurrent chunk uploads/downloads, cross-version chunk dedup at the same chunk index, optimistic commit with `stale_revision`/`missing_blobs`/`path_conflict` handling, three-way line merge for strict-UTF-8 text files ≤2 MiB with an ancestor snapshot, timestamped `<stem>.conflict-<device_id>-<timestamp><ext>` conflict copies, directory-rename fileId preservation (single-file renames are delete+create), atomic temp-dir writes, and write-suppression loop prevention. Version history / recycle-bin restore exist in the API client but have no UI yet (purge only).
- **Realtime channel**: WebSocket Hibernation client with `sync.v1, sync.auth.<token>` subprotocol handshake, `hello`/`hello_ack`, exact 30s heartbeat frames with 10s ack timeout, `reauthenticate` before the server-advertised socket-auth expiry (protocol default ~840s; current client reauthenticates roughly every 108s — known deviation), close-code handling per protocol §6.4, and exponential backoff `1s→2s→4s→8s→16s→30s` with ±20% jitter.
- **Local storage**: Room KMP database with `local_sync_state`, `vault_cursors`; ancestor text snapshots stored encrypted for three-way merge.
- **UI**: Compose Multiplatform Material 3 UI with platform-adaptive navigation (Windows left rail, Android bottom bar): auth, vault dashboard with quota bar and create/unlock/policy/purge/delete actions, realtime sync view with folder switch/file list/events, device session management.

## Build & test

Requirements: JDK 21 (CI/release-verified; bytecode target 17), Android SDK platform 36 for the Android target with `ANDROID_HOME` set or `sdk.dir` in `local.properties`. Gradle wrapper 8.14.3. On Windows use `.\gradlew.bat` instead of `./gradlew`.

The build uses Kotlin 2.3.21, Compose Multiplatform 1.10.3 (compatible with AGP 8.13.2 / compileSdk 36), Ktor 3.4.5, Room 2.8.5, and `kotlin-multiplatform-libsodium` 0.9.6.

```bash
./gradlew :composeApp:compileKotlinDesktop        # desktop JVM compile
./gradlew :composeApp:run                         # launch desktop UI
./gradlew :composeApp:createReleaseDistributable  # desktop app image (what releases ship, zipped)
./gradlew :composeApp:assembleDebug               # Android debug APK
./gradlew :shared:desktopTest                     # crypto/E2EE/merge/sync/Turnstile unit tests (integration test auto-skips without RSYNC_TEST_SERVER)
./gradlew :composeApp:assembleRelease -PappVersionName=1.2.3   # signed release APK (version injected; default 1.0.0/code 1)
# Artifacts: composeApp/build/outputs/apk/{debug,release}/, desktop image under composeApp/build/compose/binaries/
```

### Android Release signing

Release APK signing reads credentials from environment variables or a gitignored `key.properties`
(copy `key.properties.example`):

- `ANDROID_KEYSTORE_PATH` / `storeFile`
- `ANDROID_KEYSTORE_PASSWORD` / `storePassword`
- `ANDROID_KEY_ALIAS` / `keyAlias`
- `ANDROID_KEY_PASSWORD` / `keyPassword`

Create a keystore example:

```bash
keytool -genkeypair -v -keystore rsync-release.keystore -alias rsync -keyalg RSA -keysize 2048 -validity 10000  # prompts for passwords; back up the keystore — losing it means no in-place upgrades
```

The GitHub Actions workflow requires all four repository secrets (missing any fails the build before compiling): `ANDROID_KEYSTORE_BASE64` (base64 of the
keystore file), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.
Release signing fails closed: without a configured release keystore, `assembleRelease`
refuses to build instead of silently falling back to the debug key. For a local trial only,
`-PallowDebugSignedRelease=true` explicitly opts into a debug-signed release APK (never
distribute it).

Tagged releases publish a signed Android APK and a **Windows zip** of the desktop app image
(not an MSI), plus `SHA256SUMS.txt` covering both artifacts.

### End-to-end sync test (needs local server)

Start `rsync-server` locally per that repo's local-development guide: apply local D1 migrations, build the dashboard, set `.dev.vars` with `JWT_SECRET` (≥32 chars) and `ALLOW_DEV_BYPASS=1` (local only, never production), keep email verification unconfigured, and run `wrangler dev --port 8787`. The test writes real data to that server. Then run:

```bash
RSYNC_TEST_SERVER=http://127.0.0.1:8787 ./gradlew :shared:desktopTest --tests "com.rsync.shared.SyncIntegrationTest"
```

The test registers a user (dev-bypass token), creates a Vault with a v1 key envelope (not the recovery-key creation sequence), unlocks it on a second device, syncs realtime file create/edit/multi-chunk 2 MiB+ binary, performs a three-way text merge, verifies delete propagation and dashboard stats.

## Notes

- Three different secrets: the **login password** (server account; resettable by email only if the deployer configured Resend), the **E2EE master passphrase** (server never sees it), and the per-space **recovery key**. Unlocked VaultKeys are stored in the OS secure store by default so restarts don't prompt; Settings can require the master passphrase on every launch and clears stored keys.
- Default vault root is `~/RsyncVaults/<vaultId>`; on Android it is inside the app-private files directory (invisible to other apps/file managers, deleted on uninstall/clear-data, `allowBackup=false`). On desktop it can be changed per space from the Spaces screen. The new root must be an absolute path and must not overlap/nest with another space's root, the home directory, a system directory, or the app data directory (`~/.rsync`).
- **Android SAF folder + background sync** (opt-in, Settings → Background sync; SAF binding per space on the Sync tab): picking a folder through the Storage Access Framework binds that tree to the space. The sync engine itself keeps running against the private mirror directory above, and a bridge reconciles mirror <-> SAF tree in both directions, so other apps can read/edit the real files. Consequences: **files are stored twice on the device** (mirror + SAF tree — budget storage accordingly), and SAF-side changes are picked up by the bridge's observer/periodic reconciliation rounds, not by the desktop watcher's sub-second path, so "realtime" on Android means seconds-to-a-reconcile-round, and a change made while the process is dead syncs on the next start/round. Unbinding a SAF folder deletes nothing on either side; a mass disappearance on one side trips a guard that pauses that folder's sync instead of propagating deletions. Background sync runs as a `dataSync` foreground service with a persistent notification (pause/resume/sync-now actions), can start after boot, and reopens unlocked spaces with their stored keys — so it does nothing for spaces that need the master passphrase (locking all spaces, signing out, or "require passphrase on every launch" all stop/prevent it; the toggles themselves are kept). Grant the notification permission and exempt the app from battery optimization, or OEM power saving may delay/kill it. **Android 15 cap:** `dataSync` foreground services may run at most 6 hours per 24-hour window; at the cap the system stops the service and sync resumes on the next app open or after the window resets — background sync is therefore best-effort, not a 24/7 guarantee.
- **Recovery key**: one per space, shown once at creation and again only when enrolling/replacing (replacing invalidates the old key; changing the master passphrase keeps the recovery key valid). Store it offline. Recovery still requires signing in to the same server/account to fetch the envelope — it does not recover the login password or work if the server/account is gone. If both master passphrase and recovery key are lost, the space is unrecoverable. Recovery keys shown by very old versions were never bound to the VaultKey and cannot recover anything. Requires a server with recovery-envelope support (all D1 migrations applied); the app warns explicitly if the server did not store the recovery envelope.
- **Empty directories are not synced**: only files are tracked, so an empty folder is not created on other devices, and deleting the last file in a folder leaves the empty folder behind locally.
- **Symlinks are never synced**: link files are skipped and link directories are not entered; a remote file landing exactly on a link path replaces the link itself. `.sync-tmp/` and `.rsync-state/` are reserved directory names and are not synced. Paths differing only by case are rejected on the client even though the server could store both.
- **Desktop support is Windows-only** (DPAPI credential storage). On Linux/macOS there is no OS keystore integration yet, so credential persistence is fail-closed and sign-in cannot complete there — development builds only. (The auth `platform` field maps every native desktop OS to the server's `windows` terminal class; `web` sessions are barred from the sync data plane.) Android uses the Android Keystore. Note `encrypted_meta` size limits cap syncable files at roughly 1.4 GiB (see protocol §1.4).

## License

Licensed under the GNU Affero General Public License v3.0; see [`LICENSE`](LICENSE). In short: distributing this client (modified or not) requires offering the corresponding source under the same license, and letting users interact with a modified version over a network requires offering them its source as well.
