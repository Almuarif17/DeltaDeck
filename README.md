# DeltaDeck — phone Release & Repository Manager (your remote control for GitHub)

**What it is:** native Kotlin Android app. Creates repos, pushes code/workflows/tags, sets encrypted signing secrets, triggers + watches builds, manages releases + fleet. **What it is NOT:** it never compiles, never signs, never holds keys after upload.

## Stack (2026-current, boring = reliable)

- Kotlin 2.x, Jetpack Compose (Material 3), Hilt, Retrofit+OkHttp, DataStore, WorkManager (polling), Room (fleet cache mirror only — truth is `fleet.yml` on GitHub).
- Secrets crypto: **Lazysodium-Android** (`crypto_box_seal` to GitHub's Actions public key). Wipe plaintext bytes after seal.
- Zip upload: java.util.zip streaming + Git Data API (blobs→trees→commits→refs). No `git` binary on phone.
- Auth: **OAuth Device Flow** (no backend, free) + optional PAT paste as fallback. Scopes: `repo` + `workflow` (workflow scope is mandatory to push `.github/workflows/*`, else 403).

## Screen map (MVP → full)

```
MVP (Phase 2):
[Login: Device Flow code + poll] → [Fleet list from fleet.yml] → [Repo detail: secrets status, latest release, runs]
 → [Publish: version bump + tag + dispatch] → [Run watch: live steps, failed step RED] → [Release: notes edit, patch-vs-full card, copy links]

Full (Phase 3-4):
 + [Create repo: (a) from Template 1-tap | (b) upload .zip | (c) connect existing]
 + [UDU Setup wizard: push workflow + vars + fleet entry, show Dart/Kotlin snippet for custom repos]
 + [Secrets: pick .p12/.jks → local alias+password check → seal → PUT to GitHub Secrets]
 + [Fleet bulk: multi-select → setup-all / release-check-all / audit-on-GitHub → one report]
 + [Asset Packs: versions, upload trigger, per-device status]
 + [Self-update via UDU]
```

## API cheat-sheet (exact endpoints — full table is plan §31)

| Action | Call |
|---|---|
| Device Flow start | `POST https://github.com/login/device/code` {client_id, scope:`repo workflow`} |
| Device Flow poll | `POST https://github.com/login/oauth/access_token` {device_code, grant_type:`urn:ietf:params:oauth:grant-type:device_code`} |
| Create from template | `POST /repos/{tpl}/generate` {owner, name, private:false} |
| Create blank | `POST /user/repos` or `POST /orgs/{org}/repos` |
| Push small file | `PUT /repos/{o}/{r}/contents/{path}` {message, content:b64, sha?} |
| Push many files | `POST /git/blobs` → `POST /git/trees` → `POST /git/commits` → `PATCH /git/refs/heads/main` |
| Tag release | `POST /repos/{o}/{r}/git/refs` {ref:`refs/tags/vX.Y.Z`, sha} |
| Trigger build | `POST /repos/{o}/{r}/actions/workflows/{id}/dispatches` {ref, inputs} |
| Watch runs | `GET .../actions/runs?per_page=5` → `GET .../runs/{id}/jobs` (conclusion per step) |
| Secrets: get key | `GET /repos/{o}/{r}/actions/secrets/public-key` |
| Secrets: put | `PUT /repos/{o}/{r}/actions/secrets/{NAME}` {encrypted_value, key_id} |
| Fleet file | `GET/PUT /repos/{o}/delta-kit/contents/fleet.yml` |
| Release notes | `PATCH /repos/{o}/{r}/releases/{id}` |

Secret names (frozen): `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. Vars: `EXPECTED_SIGNER_CERT_SHA256`, `PACKAGE_NAME`.

## Safety rails (non-negotiable)

1. Tag reuse blocked (GET ref first; if exists → refuse, suggest next version).
2. versionCode must be > latest manifest's (fetch `update.json` from latest release first).
3. Secrets screen: never logs values, never writes plaintext to disk, screenshot-blocked (`FLAG_SECURE`).
4. Bulk ops: queue ≤3 req/s, per-repo retry×3, progress UI survives rotation + weak network.
5. Rate limit: read `X-RateLimit-Remaining` headers; pause + show “resumes in N min” before hitting 5,000/hr wall.

## MVP Definition of Done (DeltaDeck)

Login → see fleet → publish demo v1.0.1 → watch green → open release link → patch-savings card visible — all from a budget phone on mobile data, no PC.
