# Night

CloudStream3 plugin repository.

## Plugins

| Plugin | Description | Status |
|--------|-------------|--------|
| CinemaBZ | Movies & TV shows from [cinema.army](https://cinema.army) | ✅ Active |
| AnimePahe | Anime from [animepahe.pw](https://animepahe.pw) | ✅ Active |
| Miruro | Anime from [miruro.tv](https://www.miruro.tv) | ✅ Active |
| Aether | Movies & TV shows from [aether.st](https://aether.st) | ✅ Active |

## Installation

Add the repository URL in CloudStream3:

```
https://raw.githubusercontent.com/Yato0226/Night/builds/repo.json
```

## Building

```bash
./gradlew CinemaBZ:make       # Build plugin
./gradlew CinemaBZ:deployWithAdb  # Build & deploy to device
./gradlew make makePluginsJson    # Build all plugins
```

## Granting All Files Access

Required for local plugin testing on Android 11+.

### Via ADB

```bash
adb shell appops set --uid PACKAGE_NAME MANAGE_EXTERNAL_STORAGE allow
```

Replace `PACKAGE_NAME`:
- Debug: `com.lagradost.cloudstream3.prerelease.debug`
- Prerelease: `com.lagradost.cloudstream3.prerelease`
- Stable: `com.lagradost.cloudstream3`

### Manually

Settings → Apps → Special app access → All files access → Enable for CloudStream3.

## License

Public domain.
