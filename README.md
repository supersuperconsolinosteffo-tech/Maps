# Maps — Navigatore Stradale GPS Android

Applicazione Android nativa leggera per la navigazione stradale turn-by-turn basata su **Kotlin**, **Jetpack Compose**, **MapLibre Native Android SDK**, **OpenStreetMap**, **Photon** e **OSRM**, senza dipendenze da Google Play Services né chiavi API proprietarie.

## Download APK

I file `.apk` compilati sono pubblicati direttamente su GitHub:

1. **GitHub Releases (download diretto `.apk` senza `.zip`)**:
   - Pagina Release: [`https://github.com/supersuperconsolinosteffo-tech/Maps/releases/tag/v1.0.0`](https://github.com/supersuperconsolinosteffo-tech/Maps/releases/tag/v1.0.0)
   - Release pronta da installare (R8 minified, test-signed): `MapsNavigator-v1.0.0-release-signed.apk`
   - Debug pronta da installare: `MapsNavigator-v1.0.0-debug.apk`
   - Release non firmata (per firma con keystore proprio): `MapsNavigator-v1.0.0-release-unsigned.apk`
2. **GitHub Actions Artifacts**:
   - Scheda **Actions** → workflow **Android CI & APK Build** → artefatti `maps-release-apk` e `maps-debug-apk`.

## Architettura

Modulo singolo `:app` (`com.maps.navigator`) strutturato in layer disaccoppiati e privi di cicli:

- `core/` — `AppConfig` centralizzata, `AppResult<T>` tipizzato, `DispatcherProvider`, trasporto HTTP leggero su `HttpURLConnection` con supporto gzip e cancellazione cooperativa Coroutines.
- `location/` — `LocationManagerProvider` nativo (`LocationManager.GPS_PROVIDER` primario), `LocationFilter` (validazione fix, EMA sulla velocità km/h, interpolazione circolare bussola 359°↔1° e blocco deriva da fermo), `LocationRepository` adattivo per batteria, `SpeedLimitProvider` / `MapFeatureSpeedLimitProvider` (`maxspeed` OSM reale, mai inventato).
- `search/` — `GeocodingProvider`, `PhotonSearchClient` (`https://photon.komoot.io/api/` con bias geografico e retry automatico se `lang` non è supportato dall'istanza), `NominatimSingleSearchClient` (solo ricerca esplicita singola, mai autocomplete), `SearchRepository` con cache LRU in memoria.
- `routing/` — `RoutingProvider`, `RoutingRequestOptions`, `OsrmRoutingClient` (`/route/v1/driving/...` con `alternatives=3`, vincolo direzionale `bearings=` in ricalcolo e fallback automatico non vincolato quando un'inversione è realmente necessaria), `RouteParser` (`org.json`).
- `navigation/` — `RouteGeometry` (indice spaziale dei segmenti e interpolazione metrica O(log N)), `RouteProgress` (avanzamento monotono e allineamento direzionale agli incroci), `RouteDeviationDetector` (rilevamento deviazione spaziale e contromano basato su bearing GPS affidabile in movimento, tolleranza dinamica al rumore e isteresi), `AdaptiveRouteSelector` (valutazione multi-fattore dei percorsi candidati per continuità stradale, assenza di inversioni a U superflue, assenza di loop e tempi di percorrenza), `ManeuverInterpreter`, `NavigationEngine`.
- `voice/` — `VoiceAnnouncementScheduler` (soglie adattive 500 m / 200 m / 50 m / imminente senza ripetizioni) e `VoiceGuidanceManager` (`android.speech.tts.TextToSpeech` `it-IT`).
- `map/` — `MapLibreController`, `MapStyleConfig` (OpenFreeMap vector tiles + attribuzione `© OpenStreetMap contributors`), `RouteLayerManager` (`GeoJsonSource` e `LineLayer`/`SymbolLayer` inizializzati una sola volta e aggiornati via `setGeoJson`), `LocationMarkerManager`, `CameraController` (camera 3D 55° con auto-follow e pausa su drag).
- `service/` — `NavigationLocationService` (`foregroundServiceType="location"`) attivo esclusivamente durante la navigazione in corso con azione rapida `"Termina"`.
- `ui/` — `NavigationViewModel` (`StateFlow`), `NavigationScreenHost`, componenti Compose Material 3 ad alto contrasto (`ManeuverBanner`, `NextManeuverBanner`, `ManeuverIconCanvas`, `Speedometer`, `SearchBar`, `RouteSummaryPanel`, `RouteAlternativeLabel`, `MapControls`).

## Requisiti di Build

- **JDK 17** (`sourceCompatibility = VERSION_17`, `jvmTarget = 17`)
- **Android SDK Platform 36** (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`)

## Comandi Gradle

```bash
./gradlew clean
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
./gradlew assembleRelease
```

Output APK generati da Android Gradle Plugin:
- Debug: `app/build/outputs/apk/debug/app-debug.apk`
- Release (R8 minify + shrinkResources): `app/build/outputs/apk/release/app-release-unsigned.apk` (o firmato se configurato un `signingConfig` release)

## Endpoint Configurabili

Tutti gli endpoint usano servizi open di default e possono essere sovrascritti a tempo di build tramite proprietà Gradle (`-P`) o a runtime tramite `AppContainer.updateConfig(...)`:

```bash
./gradlew assembleRelease \
  -PMAP_STYLE_URL="https://tiles.openfreemap.org/styles/liberty" \
  -PDARK_MAP_STYLE_URL="https://tiles.openfreemap.org/styles/dark" \
  -PPHOTON_BASE_URL="https://photon.komoot.io/api/" \
  -POSRM_BASE_URL="https://router.project-osrm.org"
```

## Continuous Integration (GitHub Actions)

Il workflow `.github/workflows/android-ci.yml` esegue automaticamente su runner `ubuntu-latest` con JDK 17 e Android SDK 36:
1. `./gradlew clean`
2. `./gradlew testDebugUnitTest`
3. `./gradlew lintDebug`
4. `./gradlew assembleDebug` → artefatto `maps-debug-apk` (`app-debug.apk`)
5. `./gradlew assembleRelease` (con R8 minify + resource shrinking) → artefatto `maps-release-apk` (`app-release-unsigned.apk`)
6. Validazione strumentata su emulatore Android 14 (`API 34` x86_64 KVM) tramite `./gradlew connectedDebugAndroidTest` → artefatto `device-validation-results`.

## Attribuzione

Dati cartografici e stradali **© OpenStreetMap contributors** (ODbL). Per distribuzioni ad alto volume di traffico in produzione si raccomanda di configurare istanze self-hosted o dedicate di tile vector, Photon e OSRM tramite i parametri sopra indicati.

## Road intelligence (traffic, speed limits, cameras, traffic lights)

These layers extend the navigator. Navigation, GPS, voice guidance and adaptive rerouting work
without them, and each layer degrades to "unavailable" instead of blocking navigation.

| Feature | Source | Setup |
|---|---|---|
| Live traffic colours on roads | TomTom Traffic Flow Segment Data v4 | Requires a TomTom API key (see below) |
| Speed limit under live speed | OpenStreetMap `maxspeed` (incl. `:forward`/`:backward`, `mph`, `IT:urban`) | None |
| Fixed speed cameras (icons, voice warnings) | OpenStreetMap `highway=speed_camera` | None |
| Traffic signal icons | OpenStreetMap `highway=traffic_signals` | None |

### TomTom API key (traffic only)

1. Create a free TomTom developer account and generate an API key with the Traffic Flow product.
2. Add it to your **local** `~/.gradle/gradle.properties` (never commit it):

   ```properties
   TOMTOM_API_KEY=your_key_here
   ```

   Alternatively, export `TOMTOM_API_KEY` as an environment variable before building.
3. Without a key the traffic layer shows "not configured" and no traffic requests are made.

The app caps traffic requests per UTC day (`trafficDailyRequestBudget`, default 600), caches results
for 3 minutes, and stops requests after an invalid key (403) or rate limiting (429). Check TomTom's
current pricing and quota terms before you deploy; free quotas change.

### OpenStreetMap data (speed limits, cameras, signals)

- Data is fetched from an Overpass API instance (`OVERPASS_BASE_URL`, default
  `https://overpass.private.coffee/api/interpreter`). The public `overpass-api.de` server is not used
  by default because its usage policy excludes app traffic. Point `OVERPASS_BASE_URL` at your own
  instance for heavy use.
- Requests are serialised, spaced at least 1.5 s apart, cached per map cell for 24 h, and back off
  after errors.
- Attribution: © OpenStreetMap contributors (ODbL), shown in the layers panel.

### Limitations

- Speed-camera and traffic-light data comes from volunteer OpenStreetMap mapping. It is **not a complete
  database**, and locations or directions may be missing or outdated. Always follow posted signage.
- Speed limits are only shown when OSM has a usable `maxspeed` for the matched road. Italian
  defaults (`IT:urban` 50, `IT:rural` 90, `IT:motorway` 130) are labelled "Limite generale", not map data.
  Conditional, variable or ambiguous limits are not shown.
- Traffic colours depend on TomTom coverage and are not shown when the service returns no data.
- Layers can be switched off in **Livelli**. Camera voice warnings have their own switch.
