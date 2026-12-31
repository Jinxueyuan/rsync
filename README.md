# rsync (KMP + Compose Multiplatform client)

Cross-platform terminal for the **rsync** zero-knowledge realtime file sync system, covering **Windows (Desktop JVM)** and **Android** with shared business logic, E2EE engine, network layer, local Room database, and Compose UI.

## Modules

```text
rsync/
├── shared/
│   └── src/
│       ├── commonMain/      # crypto (Argon2id, BLAKE2b, SHA-256/HKDF, libsodium XChaCha20), REST DTOs, ApiClient, controller contract
│       ├── jvmCommonMain/   # SyncEngine state machine, FolderWatcher, WsClient, Room DB, platform implementations shared by JVM/Android
│       ├── desktopMain/     # Ktor CIO, DPAPI secure store, desktop entry
│       ├── androidMain/     # Ktor OkHttp, Android Keystore secure store, context init
│       ├── commonTest/      # crypto vectors, E2EE round trip, API/URL tests
│       └── desktopTest/     # sync-engine tests + opt-in two-device integration test
├── composeApp/
│   ├── src/commonMain/      # Compose Material 3 UI (Login/Register, Vaults, Sync, Sessions)
│   ├── src/desktopMain/     # Compose Desktop window entry
│   └── src/androidMain/     # MainActivity + manifest
└── docs/                    # protocol & architecture references
```

## Implemented features

- **E2EE crypto**: pure-Kotlin Argon2id (RFC 9106, 64 MiB / 3 iterations / p=1, accepts the protocol's 32-byte salt), BLAKE2b/SHA-256/HMAC/HKDF-SHA256, HKDF subkeys (`sync.v1.content`, `sync.v1.path`, `sync.v1.path_mac`), XChaCha20-Poly1305 via `ionspin/kotlin-multiplatform-libsodium` for chunks, paths, metadata, and Vault key envelopes; 2 MiB fixed chunking with `[0x01 | nonce(24) | ciphertext | tag(16)]` wire format and exact AAD bindings.
- **Auth & tokens**: login/register with Turnstile fetched from the server's public `GET /api/v1/config`: Android embeds the widget in a WebView on the server origin; desktop has no embeddable WebView (and a localhost page would fail Turnstile's hostname binding), so it opens the server sign-in page in the browser and pastes the token; a server reporting no site key needs no token, and manual paste remains as an advanced fallback (tokens are single-use and cleared on submit). Registration on servers with email verification returns `verification_required` and the app prompts to verify before signing in, access-token refresh on 401, refresh rotation persistence, session list/revoke, secure storage (Windows DPAPI via JNA / Android Keystore AES-GCM + SharedPreferences).
- **Sync engine**: local disk + Room snapshot + remote change deltas; 400ms debounced recursive directory watcher (WatchService with polling fallback for Android), startup full scan, missing-blob batching, 4-way concurrent chunk uploads, cross-version chunk dedup at the same chunk index, optimistic commit with `stale_revision`/`missing_blobs`/`path_conflict` handling, three-way line merge for text files, deterministic `<stem>.conflict-<device_id>-<timestamp><ext>` conflict copies, atomic temp-dir writes, and 500ms write suppression loop prevention.
- **Realtime channel**: WebSocket Hibernation client with `sync.v1, sync.auth.<token>` subprotocol handshake, `hello`/`hello_ack`, exact 30s heartbeat frames with 10s ack timeout, 840s `reauthenticate`, close-code handling (`1000/1001`, `1012`, `4401/4403`), and exponential backoff `1s→2s→4s→8s→16s→30s` with ±20% jitter.
- **Local storage**: Room KMP database with `local_sync_state`, `pending_transfers`, `vault_cursors`; ancestor text snapshots stored encrypted for three-way merge.
- **UI**: Compose Multiplatform Material 3 UI with platform-adaptive navigation (Windows left rail, Android bottom bar): auth, vault dashboard with quota bar and create/unlock/policy/purge/delete actions, realtime sync view with folder switch/file list/events, device session management.

## Build & test

Requirements: JDK 17+ (JDK 21 recommended), Android SDK platform 36 / build-tools 36 for the Android target.

The build uses Kotlin 2.3.21, Compose Multiplatform 1.10.3 (compatible with AGP 8.13.2 / compileSdk 36), Ktor 3.4.5, Room 2.8.5, and `kotlin-multiplatform-libsodium` 0.9.6.

```bash
./gradlew :composeApp:compileKotlinDesktop        # desktop JVM compile
./gradlew :composeApp:run                         # launch desktop UI
./gradlew :composeApp:createReleaseDistributable  # desktop app image (what releases ship, zipped)
./gradlew :composeApp:assembleDebug               # Android debug APK
./gradlew :shared:desktopTest                     # crypto / E2EE / merge unit tests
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
keytool -genkeypair -v -keystore rsync-release.keystore -alias rsync   -keyalg RSA -keysize 2048 -validity 10000 -storepass change-me -keypass change-me
```

The GitHub Actions workflow accepts repository secrets `ANDROID_KEYSTORE_BASE64` (base64 of the
keystore file), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.
Release signing fails closed: without a configured release keystore, `assembleRelease`
refuses to build instead of silently falling back to the debug key. For a local trial only,
`-PallowDebugSignedRelease=true` explicitly opts into a debug-signed release APK (never
distribute it).

Tagged releases publish a signed Android APK and a **Windows zip** of the desktop app image
(not an MSI), plus `SHA256SUMS.txt` covering both artifacts.

### End-to-end sync test (needs local server)

Start `rsync-server` locally (default `http://127.0.0.1:8787`) then run:

```bash
RSYNC_TEST_SERVER=http://127.0.0.1:8787 ./gradlew :shared:desktopTest --tests "com.rsync.shared.SyncIntegrationTest"
```

The test registers a user, creates a Vault with a real key envelope, unlocks it on a second device, syncs realtime file create/edit/multi-chunk 2 MiB+ binary, performs a three-way text merge, verifies delete propagation and dashboard stats.

## Notes

- The E2EE master passphrase is independent from the server login password. Only ciphertext envelopes and encrypted metadata leave the device.
- Default vault root is `~/RsyncVaults/<vaultId>` (on Android under the app files directory); it can be changed per space from the Spaces screen. The new root must be an absolute path and must not overlap/nest with another space's root, the home directory, a system directory, or the app data directory (`~/.rsync`).
- **Recovery key**: creating a space generates a recovery key (shown once; store it offline). It can recover the space and reset the master passphrase from the Spaces tab. Existing spaces can enroll/replace a recovery key and change the master passphrase in the space's key section. Recovery keys shown by very old versions were never bound to the VaultKey and cannot recover anything. Requires a server with recovery-envelope support; the app warns explicitly if the server did not store the recovery envelope.
- **Empty directories are not synced**: only files are tracked, so an empty folder is not created on other devices, and deleting the last file in a folder leaves the empty folder behind locally.
- **Symlinks are not preserved** and are not a supported sync item: directory links are not followed by the watcher, and a file link may be read through and synced as regular file content. Do not rely on link structure surviving sync.
- **Desktop credential storage is Windows-only** (DPAPI). On Linux/macOS there is no OS keystore integration yet (libsecret/Keychain are future work), and the app refuses to persist secrets in plaintext there, so credentials cannot be saved on those platforms. Android uses the Android Keystore.
- Licensed under the GNU Affero General Public License v3.0 (AGPL-3.0); see [`LICENSE`](LICENSE). If you run a modified version as a network service, you must offer its source code to users of that service.
