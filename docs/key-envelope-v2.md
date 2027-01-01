# Key envelope v2: recovery key, AAD binding, passphrase rotation

Implements protocol §1.3 / §3.2–3.3 (server repo `Realtime File Sync
Protocol.md`) on the client. Core code: `shared/src/commonMain/kotlin/com/rsync/shared/crypto/RecoveryKey.kt`,
`.../crypto/E2ee.kt`, `.../app/KeyEnvelopeService.kt`,
`shared/src/jvmCommonMain/kotlin/com/rsync/shared/app/AppController.kt` flows.

## Wire facts (verified against server code)

- `vault_id` is **server-assigned** in `POST /vaults` (the request carries
  no id), so the AAD — which binds `vault_id` — cannot be computed for the
  create request itself.
- `user_id` comes from the auth response `user.id`; the controller persists
  it in the secure store next to the tokens (JWT `sub` is the fallback for
  sessions stored by older builds).
- `PUT /vaults/{id}/key-envelope` is a whole-envelope CAS:
  `key_envelope.key_version == expected_key_version + 1`, 409 `conflict`
  on mismatch, and **recovery fields omitted from the PUT are cleared**
  server-side. Every rotation must fresh-wrap or verbatim-carry them.
- AAD (key_version ≥ 2):
  - passphrase wrap: `UTF8("sync.v1.vault-key-wrap:") || UTF8(vault_id) || 0x00 || UTF8(user_id) || 0x00 || uint64_be(key_version)`
  - recovery wrap: same with prefix `sync.v1.recovery-key-wrap:`
  - key_version 1: empty AAD (legacy).
- Recovery fields are optional, both-or-neither, 48B / 24B decoded.

## Creation sequence

1. Generate VaultKey + 256-bit recovery key.
2. `POST /vaults` with a v1 envelope containing both wraps (empty AAD).
   - Any POST 400: retry once without the recovery fields; the user is
     told the recovery key is **not** enrolled (`recoveryEnrolled=false`,
     warning key).
3. `GET key-envelope` and verify the server stored the recovery fields
   byte-for-byte (old servers silently drop unknown fields — that must
   never pass unnoticed).
4. `PUT` CAS to key_version 2 with fresh AAD-bound wraps (only when
   `user_id` is known; if the GET read-back failed or recovery was not
   confirmed stored, the v2 PUT fresh-wraps the passphrase side only and
   omits recovery, clearing any stored recovery fields).
   - 404/405/409/other failure (old server or race): vault stays v1,
     warning surfaced, next passphrase unlock retries the upgrade.
     Creation/unlock upgrades do not retry on 409; the generic rotate
     path re-GETs and retries once.

## Recovery key format

```
payload = 0x01 || rawKey(32B) || checksum(2B)     checksum =
  SHA-256(UTF8("sync.v1.recovery-key-checksum:") || 0x01 || rawKey)[0..2)
text = Base32-RFC4648(payload), 56 chars, grouped by 4 with hyphens
KEK  = HKDF-SHA256(IKM=rawKey, salt=32 zero bytes,
                   info=UTF8("sync.v1.recovery-kek"), L=32)   (full RFC 5869)
wrap = XChaCha20-Poly1305(KEK, VaultKey, recovery AAD, 24B nonce)
```

Decoding tolerates case, hyphens, whitespace, and `0`→`O` / `1`→`I`
transcription confusion; the checksum catches typos before any
server round-trip.

## Rotation rules and the carried-wrap compromise

Every rotation bumps `key_version`, but a rotation only holds one of the
two secrets:

| flow | passphrase wrap | recovery wrap |
|---|---|---|
| create → v2 upgrade | fresh | fresh |
| unlock auto-upgrade (v1 / carried) | fresh | carried verbatim |
| change passphrase | fresh | carried (fresh only if recovery key supplied via API; current UI never supplies it, so UI rotations always carry) |
| enroll recovery (no passphrase, v≥2) | carried verbatim (whole envelope incl. kdf_salt/params copied, only key_version+1 and recovery fields change) | fresh |
| enroll recovery (with passphrase) | fresh (passphrase verified) | fresh |
| recover with recovery key | fresh | fresh (same recovery key, which remains valid; enroll replaces it and invalidates the old one) |

A carried wrap keeps the AAD of the key_version it was created at, so
unwrap tries AAD for the envelope's key_version, then descending versions
down to 2. The recovery side additionally accepts empty AAD (a v1
recovery wrap carried into v2); the passphrase side does **not**, so a v1
wrap transplanted from another vault sharing the passphrase cannot open —
consequently enrolling a recovery key on a still-v1 vault requires the
passphrase (or a prior passphrase unlock, which auto-upgrades).

Residual risks and mitigations:

- AAD still binds `vault_id + user_id`, so cross-vault / cross-account
  transplant is detected by AEAD verification.
- Whole-envelope rollback by the server (replaying an older envelope to
  resurrect an old passphrase/recovery key) is countered by a local
  monotonic pin of the highest `key_version` seen per vault
  (`err_key_envelope_rollback`). A brand-new device has no pin and
  necessarily trusts the first envelope shown.
- A fallback-AAD match on passphrase unlock triggers a self-healing
  rewrap at `key_version+1`, bounding how long carried wraps live.

A cleaner long-term fix would be a protocol change (AAD without
`key_version`, or separate version fields per wrap); that needs server
coordination and is out of scope here.

## Controller API for the UI

- `createVault(name, passphrase): CreatedVaultInfo?` — also sets
  `state.pendingRecoveryKey`; check `recoveryEnrolled` before telling the
  user the key works. Call `acknowledgeRecoveryKey(vaultId)` after the
  user saved it.
- `recoverWithRecoveryKey(vaultId, recoveryKey, newPassphrase)` — stores
  the vault key locally; does not auto-open.
- `enrollRecoveryKey(vaultId, passphrase?)` — new key in
  `state.pendingRecoveryKey` (replaces any previous recovery key).
- `changePassphrase(vaultId, old, new, recoveryKey?)`.
- `unlockAndOpen` auto-upgrades v1/carried envelopes; upgrade failure is
  a non-blocking warning in `state.error`.
- `state.vaultKeyInfo[vaultId]` — last known `keyVersion` /
  `hasRecoveryEnvelope`; `state.userId`.

Localization keys for these flows are implemented in `Strings.kt`.
