package com.maps.navigator.search

import com.maps.navigator.core.AppResult
import com.maps.navigator.util.GeoPoint

/**
 * Interchangeable geocoding contract.
 *
 * - [PhotonSearchClient] is used for live autocomplete while typing.
 * - [NominatimSingleSearchClient] is available strictly for explicit single-shot
 *   fallback searches, never for per-keystroke autocomplete.
 */
interface GeocodingProvider {
    val supportsAutocomplete: Boolean

    suspend fun search(
        query: String,
        biasLocation: GeoPoint? = null,
        limit: Int = 6,
        languageCode: String = "it"
    ): AppResult<List<SearchResult>>
}
