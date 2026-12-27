package com.maps.navigator

import android.app.Application
import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.DefaultDispatcherProvider
import com.maps.navigator.core.DispatcherProvider
import com.maps.navigator.core.UrlConnectionHttpTransport
import com.maps.navigator.road.RoadDataRepository
import com.maps.navigator.road.RoadIntelligenceCoordinator
import com.maps.navigator.road.RoadDiagnostics
import com.maps.navigator.road.RoadIntelligenceSettings
import com.maps.navigator.road.RoadLogSink
import com.maps.navigator.road.TrafficManager
import com.maps.navigator.road.TrafficRequestBudget
import com.maps.navigator.location.AndroidLocationRepository
import com.maps.navigator.location.LocationFilter
import com.maps.navigator.location.LocationManagerProvider
import com.maps.navigator.location.LocationRepository
import com.maps.navigator.navigation.NavigationEngine
import com.maps.navigator.routing.OsrmRoutingClient
import com.maps.navigator.routing.RouteParser
import com.maps.navigator.routing.RoutingProvider
import com.maps.navigator.search.NominatimSingleSearchClient
import com.maps.navigator.search.PhotonSearchClient
import com.maps.navigator.search.SearchRepository
import com.maps.navigator.voice.VoiceGuidanceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.maplibre.android.MapLibre

/**
 * Lightweight manual dependency container avoiding heavyweight DI frameworks
 * (Hilt, Dagger, Koin) to minimize startup time, APK size, and RAM overhead.
 */
class AppContainer(application: Application) {

    private val _config = MutableStateFlow(
        AppConfig(
            mapStyleLightUrl = BuildConfig.DEFAULT_MAP_STYLE_URL,
            mapStyleDarkUrl = BuildConfig.DEFAULT_DARK_MAP_STYLE_URL,
            photonBaseUrl = BuildConfig.DEFAULT_PHOTON_BASE_URL,
            osrmBaseUrl = BuildConfig.DEFAULT_OSRM_BASE_URL,
            overpassBaseUrl = BuildConfig.DEFAULT_OVERPASS_BASE_URL,
            tomTomApiKey = BuildConfig.TOMTOM_API_KEY
        )
    )
    val configFlow: StateFlow<AppConfig> = _config.asStateFlow()

    val currentConfig: AppConfig
        get() = _config.value

    fun updateConfig(transform: (AppConfig) -> AppConfig) {
        _config.value = transform(_config.value)
    }

    val dispatchers: DispatcherProvider = DefaultDispatcherProvider()

    private val httpTransport = UrlConnectionHttpTransport(
        dispatchers = dispatchers,
        defaultUserAgent = _config.value.httpUserAgent
    )

    val locationManagerProvider = LocationManagerProvider(application)
    private val locationFilter = LocationFilter(_config.value)

    val locationRepository: LocationRepository = AndroidLocationRepository(
        provider = locationManagerProvider,
        filter = locationFilter,
        config = _config.value
    )

    private val photonClient = PhotonSearchClient(httpTransport) { _config.value }
    private val nominatimFallbackClient = NominatimSingleSearchClient(httpTransport) { _config.value }

    val searchRepository = SearchRepository(
        autocompleteProvider = photonClient,
        explicitSearchFallbackProvider = nominatimFallbackClient,
        configProvider = { _config.value }
    )

    private val routeParser = RouteParser { _config.value }
    val routingProvider: RoutingProvider = OsrmRoutingClient(
        httpTransport = httpTransport,
        routeParser = routeParser,
        configProvider = { _config.value }
    )

    val navigationEngine = NavigationEngine { _config.value }

    val voiceGuidanceManager = VoiceGuidanceManager(
        context = application,
        configProvider = { _config.value }
    )

    // Road intelligence: application-scoped so cached road data survives ViewModel recreation.
    private val roadScope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val roadSettings = RoadIntelligenceSettings(application)
    private val roadRepository = RoadDataRepository(
        httpTransport = httpTransport,
        configProvider = { _config.value },
        dispatchers = dispatchers
    )
    private val trafficManager = TrafficManager(
        httpTransport = httpTransport,
        configProvider = { _config.value },
        budget = TrafficRequestBudget(
            store = roadSettings,
            dailyLimit = { _config.value.trafficDailyRequestBudget }
        )
    )

    init {
        // Road diagnostics go to logcat only in debug builds; release builds emit nothing.
        RoadDiagnostics.sink = if (BuildConfig.DEBUG) {
            RoadLogSink { tag, message -> android.util.Log.d(tag, message) }
        } else {
            null
        }
    }

    val roadIntelligence = RoadIntelligenceCoordinator(
        scope = roadScope,
        dispatchers = dispatchers,
        configProvider = { _config.value },
        settings = roadSettings,
        repository = roadRepository,
        traffic = trafficManager,
        onCameraWarning = { text -> voiceGuidanceManager.announceHazard(text) }
    )
}

class MapsApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Initialize MapLibre Native singleton once at process startup
        MapLibre.getInstance(this)
        container = AppContainer(this)
    }
}
