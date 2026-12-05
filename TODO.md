# Night — TODO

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
- [x] CF handling: visible `DialogFragment` solve using CloudStream `USER_AGENT`, per-host cookie cache (15m TTL, evicted on challenge), `WebViewResolver` for kwik. `CloudflareKiller` removed because its constructor wiped the global WebView cookie jar and pinned stale cookies.
- [x] Fix round: WebView/retry UA now match; dialog only accepts the solved target URL and rejects interstitial titles; persistent challenges return `null` instead of a 403 body parsed as zero results.
- [x] Build: `./gradlew AnimePahe:make --no-daemon` → BUILD SUCCESSFUL; artifact `AnimePahe/build/AnimePahe.cs3` (27,941 bytes, 2026-12-05).
- [x] Commits: `ad93ee5` (initial provider), `0aba923` (CI SDK fix); CF solve fix committed after this record.
- [ ] Runtime verification inside CloudStream (not yet done).

### [ ] Miruro — https://www.miruro.tv
- [ ] Recon search / metadata / episode / video endpoints.
- [ ] Scaffold `Miruro/` module and implement provider.
- [ ] Build `./gradlew Miruro:make --no-daemon` and verify `Miruro/build/Miruro.cs3`.
- [ ] README row + commit.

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

## Close-out (after every extension is built)

- [ ] `./gradlew make makePluginsJson` — build all plugins + regenerate `plugins.json`.
- [ ] Verify `repo.json` / generated `plugins.json` list every new plugin.
- [ ] Runtime smoke-test each plugin inside CloudStream; record gaps here.
