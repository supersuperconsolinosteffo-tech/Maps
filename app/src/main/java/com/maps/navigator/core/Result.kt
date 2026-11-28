package com.maps.navigator.core

/**
 * Categorized failure reasons used across network, location, and routing layers
 * so UI components always present localized, user-friendly status messages
 * instead of raw exceptions or stack traces.
 */
enum class ErrorKind {
    NO_NETWORK,
    TIMEOUT,
    SERVER_ERROR,
    INVALID_RESPONSE,
    NOT_FOUND,
    NO_ROUTE,
    GPS_UNAVAILABLE,
    PERMISSION_DENIED,
    RATE_LIMITED,
    CANCELLED,
    UNKNOWN
}

/**
 * Lightweight domain result wrapper avoiding collisions with [kotlin.Result].
 */
sealed class AppResult<out T> {
    data class Success<T>(val data: T) : AppResult<T>()

    data class Error(
        val kind: ErrorKind,
        val userMessage: String,
        val httpCode: Int? = null,
        val cause: Throwable? = null
    ) : AppResult<Nothing>()

    val isSuccess: Boolean get() = this is Success
    val isError: Boolean get() = this is Error

    fun getOrNull(): T? = when (this) {
        is Success -> data
        is Error -> null
    }

    inline fun <R> map(transform: (T) -> R): AppResult<R> = when (this) {
        is Success -> Success(transform(data))
        is Error -> this
    }
}
