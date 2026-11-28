package com.maps.navigator.search

import com.maps.navigator.util.GeoPoint

/**
 * Normalized geocoding / autocomplete suggestion produced by Photon or an
 * interchangeable single-query geocoder.
 */
data class SearchResult(
    val id: String,
    val title: String,
    val subtitle: String,
    val city: String?,
    val street: String?,
    val houseNumber: String?,
    val postcode: String?,
    val country: String?,
    val categoryLabel: String?,
    val latitude: Double,
    val longitude: Double,
    val distanceFromUserMeters: Double? = null
) {
    val point: GeoPoint
        get() = GeoPoint(latitude, longitude)

    val fullLabel: String
        get() = if (subtitle.isNotBlank()) "$title, $subtitle" else title
}
