# ==============================================================================
# ProGuard / R8 configuration for MapsNavigator Release builds
# Ensures MapLibre Native JNI callbacks, GeoJSON models, and Android services
# remain intact under R8 full minification and resource shrinking.
# ==============================================================================

-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses

# MapLibre Native Android SDK JNI & reflection entry points
-keep class org.maplibre.android.** { *; }
-keep interface org.maplibre.android.** { *; }
-keep enum org.maplibre.android.** { *; }
-keep class org.maplibre.geojson.** { *; }
-keep class org.maplibre.turf.** { *; }
-keep class com.google.gson.** { *; }

-dontnote com.google.gson.**
-dontwarn com.google.auto.value.**
-dontnote org.maplibre.android.**

# Preserve Foreground Service & Application entry points
-keep class com.maps.navigator.MapsApplication { *; }
-keep class com.maps.navigator.MainActivity { *; }
-keep class com.maps.navigator.service.NavigationLocationService { *; }
