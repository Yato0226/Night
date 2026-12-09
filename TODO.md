# Night — TODO

> Versioning: each plugin change increments the integer `version` in that module's `build.gradle.kts` by 1 (1 -> 2 -> 3), mirrored in `description`. CloudStream auto-updates when the integer increases. This supersedes the earlier rejected 101/103 encoding. Current: AnimePahe v12, CinemaBZ v7, Miruro v2. ExampleProvider template stays at 1.

CloudStream3 plugin repo. Each new site = one module cloned from `ExampleProvider/` (see `CinemaBZ/` and `AnimePahe/` for full providers: `build.gradle.kts`, `AndroidManifest.xml`, `*Plugin.kt` registration, provider implementation). `settings.gradle.kts` auto-includes any directory with a `build.gradle.kts`.

## Per-extension checklist (repeat for every site)

1. Recon: find search / metadata / episode APIs and the video-source flow (real HTTP responses, no guessing).
2. Scaffold module from `ExampleProvider/`: `build.gradle.kts`, `AndroidManifest.xml`, `*Plugin.kt`, `*Provider.kt`.
3. Implement `search`, `load` (or `getMainPage` if the site has a home feed), and `loadLinks`.
4. Build: `ANDROID_HOME="$HOME/android-sdk" ./gradlew <Module>:make --no-daemon`; confirm `BUILD SUCCESSFUL` and `<Module>/build/<Module>.cs3`.
5. Add a row to `README.md`, update this file, commit with a descriptive message.
6. Verify in CloudStream; record any runtime gaps.

## Extensions

### [x] AnimePahe — https://animepahe.pw
- [x] Recon: `/api?m=search&q=`, `/api?m=release&id=&sort=episode_asc&page=`, `/anime/{session}`, `/play/{session}/{episode}`; kwik host is separately CF-protected.
- [x] Scaffold + implement provider.
- [x] CF handling v7: one persistent, invisible WebView owns the CF session; all `animepahe.pw` traffic is same-origin JS XHR from that WebView (no OkHttp, no cookie replay, no dialog, default WebView UA). WebView is built from the provider `context` and, when a plugin Activity exists, attached to the decor as a 300x65 alpha-0 view so Turnstile has a rendered widget area while staying invisible; no Activity falls back to detached. Logs report `cf_clearance` presence on clear/timeout. `WebViewResolver(userAgent = null, useOkhttp = false)` only for kwik media. `AnimePaheCfDialog.kt` removed. Cookie replay was proven unworkable: `cf_clearance` is TLS/HTTP2-fingerprint bound as well as cookie+UA bound.
- [x] CF handling v8: full-viewport alpha-0 WebView (click/focus disabled) so Turnstile gets a real layout; stale `cf_clearance`/`__cf_bm` cleared before each solve and third-party cookies enabled. Real-app log showed `cookie=true` while the page still read `Just a moment...`, so cookie presence alone did not prove the pass.
- [x] Build: `./gradlew AnimePahe:make --no-daemon` → BUILD SUCCESSFUL; artifact `AnimePahe/build/AnimePahe.cs3` (2026-12-06). D8 Kotlin-metadata warnings are pre-existing toolchain noise, not errors.
- [x] Earlier commits: `ad93ee5` (provider), `0aba923` (CI SDK fix), `6fc713b` (cookie replay), `a76086c` (hidden WebView), `358d547` (persistent session), `d63f970`, `7c07236`. v3 replaces those CF paths; changes are uncommitted in the working tree.
- [x] Recon 2026-12-06: no non-CF target-owned front door for `/api`, `/play`, feeds, or static; kwik is also CF-fronted. Public "bypass" repos are browser-side solves, not origin leaks. WebView solve is the only route with current evidence.
- [ ] Verify `cf_clearance` in logcat inside the real CloudStream app. Plugin tester has no Activity, so its failure does not prove the app path fails.
- [x] CF handling v9: `waitClear` was double-encoding its state — `evaluateJavascript` already returns a JSON string, so `JSON.stringify(...)` made `JSONObject(state)` throw on every poll and the clear was never observed. It now evaluates an object literal directly. Real-app log proved the page was already cleared (`animepahe :: okay-ish anime website`) when timeout fired.
- [x] CF handling v10: same-origin XHR interpolated `JSONObject().put("p", path)` as a JS object literal, so `x.open()` received `[object Object]` and the API returned 404 `{"message": ""}`. It now uses `JSONObject.quote(path)`; the same query returns 200 JSON from the cleared browser.
- [x] Publishing: raw `builds` branch URL serves stale cached artifacts; plugin repo uses `refs/tags/builds-v12/...` URLs. Note: `repo.json` on master must be updated too — CI copies it onto `builds` and otherwise silently reverts the repo to v7.
- [x] AnimePahe v11: Jackson rejected the site's new `next_page_url`/`prev_page_url` fields, so successful search JSON never parsed. Mappers now ignore unknown fields. The alpha-0 WebView also swallowed touches; its holder goes INVISIBLE once CF clears, so the app is clickable again.
- [x] AnimePahe v12: media URLs only work with `Referer: https://kwik.cx/` (verified on vault host), so links now carry that referer. `i.animepahe.pw` poster/snapshots are CF-gated and cookie replay is refuted; posters are fetched same-origin in a second hidden WebView and passed to Coil as data URIs (Coil 3.3.0 has DataUriFetcher). Runtime verification pending.
- [ ] Runtime verification inside CloudStream (not yet done).

### [x] Miruro — https://www.miruro.tv
- [x] Recon search / metadata / episode / video endpoints.
- [x] Scaffold `Miruro/` module and implement provider.
- [x] Build `./gradlew Miruro:make --no-daemon` and verify `Miruro/build/Miruro.cs3`.
- [x] Miruro v2: navigate waits for the requested URL before reading the DOM; search no longer returns the previous query's cards.
- [ ] README row + commit.
- Runtime verification still pending; stream requires Referer: https://strm.cx/ and Origin: https://strm.cx (m3u8 returns 403 with Referer or UA alone).

### [ ] Aether — https://aether.st
- [x] Recon: SPA assets on `cdn.jsdelivr.net/gh/elusvian/aether-release@main`; search/details via TMDB with the public read JWT baked into the bundle (`Authorization: Bearer`, `accept: application/json`); `search/multi`, `/movie/{id}`, `/tv/{id}`, `/tv/{id}/season/{n}` verified 200.
- [x] Playback: provider `https://gh.raccoonunbutteredbagel.zip/{tv|movie}/{id}[/{season}/{episode}]` with `Referer: https://aether.st/` → JSON `.url`. Verified live HLS master + variant playlists + `video/MP2T` segment for Stranger Things S1E1; no `Referer` → 404 on every stream request. No Turnstile/X-Token on this provider. Breaking Bad S1E1 provider URL is NXDOMAIN — provider data is stale for some titles, so no cosmetic fallback.
- [x] Subtitles: `https://sub.vdrk.site/v1/{tv|movie}/{id}[/{season}/{episode}]` → array of `{label, file}`; `file` VTTs return 200 with no headers. Emit all labels containing "English", numbered.
- [x] Scaffold `Aether/` module + implement provider (plain HTTP, no WebView; `hasMainPage = false` because no home feed endpoint was verified).
- [x] Build `./gradlew Aether:make --no-daemon` → BUILD SUCCESSFUL; `Aether/build/Aether.cs3` sha256 `3045f370b8f44ee90f4e5a57d711da0b6a5572ebc1e4f19818f4b64d75aed902`.
- [x] Publish: master `806d750b4f77a232c2eedcb0095ae04e7f77b57e`, builds + tag `builds-aether-v1` = `f51445c2732434110db9838a8eab051f5b20a71b`; raw repo.json/plugins.json/Aether.cs3 all HTTP 200, remote cs3 sha256 matches local `3045f370...` and plugins.json has 5 entries on the immutable tag.
- [x] README row + runtime verification in CloudStream: Resident Evil 2026 (`movie/1423191`) played in the real app with the verified HLS manifest and two English VTT tracks; position 36.2 min confirmed. The stop at exit was the known ExoPlayer/Waydroid `surfaceDestroyed` race after `popFragment`, not a stream error — no `InvalidResponseCodeException` or 403/404 in the log, and curl still returns 200 for the manifest with `Referer: https://aether.st/` (404 without). Plugin tester `tv/45013` failure was the provider returning 404 `{"error":"episode stream not found"}`; `loadLinks()` correctly returned false rather than faking a link.
- [x] Aether v2: fan out across `gh` → `lil` → `lul` → `meridian` → `rock` (both `/tv` and `/show` shapes), parse `.stream` alongside `.url`, and add `Origin: https://cinema.army` beside `Referer: https://aether.st/` — the winning planetaryodyssey host rejects aether.st as Origin, and the combined header set keeps homechefrecipes at 200. Build BUILD SUCCESSFUL, cs3 `ae7879c684e9e55eb1cf1ebe0c0e68115242ca401301212c836825ba940c8781`.
- [x] Published v2: master `ca46733eb56edd9c75c1f3c66443424fd4e086d7`, builds + tag `builds-aether-v2` = `397bf6ba835f3615269111a2b52ecbf3a83a3a4e`; raw repo.json/plugins.json/Aether.cs3 all 200 and remote cs3 hash matches local.
- [ ] Runtime verify v2 in CloudStream — retry title 45013 (Wander Over Yonder S1E1), expect a link from `rock`.
- Recon artifacts: `.night-recon/aether/DIGEST.md`.

### [ ] ReAnime — https://reanime.cz
- [ ] Recon search / metadata / episode / video endpoints.
- [ ] Scaffold `ReAnime/` module and implement provider.
- [ ] Build `./gradlew ReAnime:make --no-daemon` and verify `ReAnime/build/ReAnime.cs3`.
- [ ] README row + commit.

### [ ] 1Waves — https://www.1waves.gd
- [ ] Recon search / metadata / episode / video endpoints.
- [ ] Scaffold `1Waves/` module and implement provider. Module/directory name cannot start with a digit — pick a safe module name (e.g. `OneWaves`) and use it in gradle/module paths.
- [ ] Build `./gradlew OneWaves:make --no-daemon` and verify `OneWaves/build/OneWaves.cs3`.
- [ ] README row + commit.

### [ ] SweetFox — https://sweetfox.st
- [ ] Recon search / metadata / episode / video endpoints.
- [ ] Scaffold `SweetFox/` module and implement provider.
- [ ] Build `./gradlew SweetFox:make --no-daemon` and verify `SweetFox/build/SweetFox.cs3`.
- [ ] README row + commit.

### [ ] HydraHD — https://hydrahd.gd
- [ ] Recon search / metadata / episode / video endpoints.
- [ ] Scaffold `HydraHD/` module and implement provider.
- [ ] Build `./gradlew HydraHD:make --no-daemon` and verify `HydraHD/build/HydraHD.cs3`.
- [ ] README row + commit.

### [ ] ShioPa — https://shiopa.com
- [ ] Recon search / metadata / episode / video endpoints.
- [ ] Scaffold `ShioPa/` module and implement provider.
- [ ] Build `./gradlew ShioPa:make --no-daemon` and verify `ShioPa/build/ShioPa.cs3`.
- [ ] README row + commit.

## CinemaBZ domain migration — DONE (commit 64ab835)

Scope confirmed: only `mainUrl` and the README link reference the old domain. Plugin class (`CinemaBZPlugin.kt`) and `build.gradle.kts` need no change unless the site rebrands.

- [x] Recon `cinema.army` vs `cinema.bz`: `.bz` 301→`.army`; HMAC `/api/{tcloud,ipcloud}/...` + `X-Stream-Token` and `/movie|tv/{id}` routes unchanged; speedrace dead (522), videasy.to unresolved; subtitle host renamed.
- [x] Change `mainUrl` in `CinemaBZ/src/main/kotlin/com/cinemabz/CinemaBZ.kt:73` → `https://cinema.army`.
- [x] Subtitle host `subs.1shows.app` → `rezesubs.com` (`CinemaBZ.kt:528`).
- [x] Update the `cinema.bz` link in `README.md:9`.
- [x] `./gradlew CinemaBZ:make` — BUILD SUCCESSFUL (3m 8s, 9 tasks), output `CinemaBZ/build/CinemaBZ.cs3` (38667 bytes); D8 Kotlin metadata warnings only. SDK installed at `~/android-sdk`.
- [x] Commit `64ab835` — "Point CinemaBZ at cinema.army and update subtitle host".

Not applied (optional): `dcloud` / `cookiebakers` stream servers now in the site's JS; dead speedrace fallback left in place (embed fallbacks still work, videasy is `.net` now).

CinemaBZ v3: live player uses `ngcloud` (not in static JS server set); add it first to `getStreamUrl` server list. Verified `/api/ngcloud/tv/62560/1/1` 200 → XOR decrypt → `planetaryodyssey.xyz/.../bigtits.m3u8` 200 `#EXTM3U`. Static `dcloud` CDN is systemically 502. Publishing tag `builds-cinemabz-v3`.

CinemaBZ v4: player got 403 on the decrypted m3u8 because it sent only `Referer`. Fresh-URL matrix: no headers 403, Referer cinema.army 403, `Origin: https://cinema.army` 200 on both master and variant. Set `headers = mapOf("Origin" to mainUrl)` on the extractor. Publishing tag `builds-cinemabz-v4`.

CinemaBZ v5: subtitles were missing because the plugin probed `/data/subs/<path>.vtt|.srt`, which returns `400 bad season/episode`. Current rezesubs flow is a JSON manifest at `/data/subs/<path>` whose `subtitles[]` entries carry hashed `/subs/...` URLs; select the first `english` entry and pass `newSubtitleFile` with both `Referer` and `Origin` = `https://cinema.army`. Publishing tag `builds-cinemabz-v5`.

CinemaBZ v6: v5 emitted only one English track while the browser showed 10+ subtitle options. Mr. Robot S1E1 (TMDB 62560) manifest has 203 tracks across 31 languages. Emit one track per distinct manifest `lang` (first entry wins) instead of only English; keep both headers. Publishing tag `builds-cinemabz-v6`.
CinemaBZ v7: user only needs English subtitles, but wants every English variant the manifest lists. Filter to `lang == english` and emit all of them with numbered labels (`English 1`, `English 2`, ...) plus the proven headers; keep the JSON-manifest discovery. Publishing tag `builds-cinemabz-v7`.

## Close-out (after every extension is built)

- [ ] `./gradlew make makePluginsJson` — build all plugins + regenerate `plugins.json`.
- [ ] Verify `repo.json` / generated `plugins.json` list every new plugin.
- [ ] Runtime smoke-test each plugin inside CloudStream; record gaps here.
