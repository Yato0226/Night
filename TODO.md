# Night — TODO

CloudStream3 plugin repo. Each new site = one module cloned from `ExampleProvider/` (see `CinemaBZ/` for a full provider: `build.gradle.kts`, `AndroidManifest.xml`, `*Plugin.kt` registration, `*Provider.kt` implementation). `settings.gradle.kts` auto-includes any directory with a `build.gradle.kts`.

## New extensions

For each site: find its search/metadata API and video-source flow → scaffold module → implement `search` / `getMainPage` / `load` / `loadLinks` → build and smoke-test → add a row to `README.md`.

- [x] **AnimePahe** — https://animepahe.pw — search/release APIs, kwik via WebViewResolver; `CloudflareKiller` for managed CF + visible `DialogFragment` fallback for interactive Turnstile with per-host cookie cache (1h TTL). Build: `./gradlew AnimePahe:make` → BUILD SUCCESSFUL, `AnimePahe/build/AnimePahe.cs3` (28213 bytes). Runtime behavior not yet verified in CloudStream.
- [ ] **Miruro** — https://www.miruro.tv
- [ ] **ReAnime** — https://reanime.cz
- [ ] **1Waves** — https://www.1waves.gd
- [ ] **SweetFox** — https://sweetfox.st
- [ ] **HydraHD** — https://hydrahd.gd
- [ ] **ShioPa** — https://shiopa.com

## CinemaBZ domain migration — DONE (commit 64ab835)

Scope confirmed: only `mainUrl` and the README link reference the old domain. Plugin class (`CinemaBZPlugin.kt`) and `build.gradle.kts` need no change unless the site rebrands.

- [x] Recon `cinema.army` vs `cinema.bz`: `.bz` 301→`.army`; HMAC `/api/{tcloud,ipcloud}/...` + `X-Stream-Token` and `/movie|tv/{id}` routes unchanged; speedrace dead (522), videasy.to unresolved; subtitle host renamed.
- [x] Change `mainUrl` in `CinemaBZ/src/main/kotlin/com/cinemabz/CinemaBZ.kt:73` → `https://cinema.army`.
- [x] Subtitle host `subs.1shows.app` → `rezesubs.com` (`CinemaBZ.kt:528`).
- [x] Update the `cinema.bz` link in `README.md:9`.
- [x] `./gradlew CinemaBZ:make` — BUILD SUCCESSFUL (3m 8s, 9 tasks), output `CinemaBZ/build/CinemaBZ.cs3` (38667 bytes); D8 Kotlin metadata warnings only. SDK installed at `~/android-sdk`.
- [x] Commit `64ab835` — "Point CinemaBZ at cinema.army and update subtitle host".

Not applied (optional): `dcloud` / `cookiebakers` stream servers now in the site's JS; dead speedrace fallback left in place (embed fallbacks still work, videasy is `.net` now).

## Close-out

- [ ] `./gradlew make makePluginsJson` — build all plugins + regenerate `plugins.json`.
- [ ] Verify `repo.json` / generated `plugins.json` list every new plugin.
