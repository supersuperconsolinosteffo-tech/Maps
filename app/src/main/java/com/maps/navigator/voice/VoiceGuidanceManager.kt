package com.maps.navigator.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import com.maps.navigator.core.AppConfig
import com.maps.navigator.navigation.ManeuverInterpreter
import com.maps.navigator.navigation.ManeuverType
import com.maps.navigator.navigation.NavigationInstruction
import com.maps.navigator.navigation.RouteProgressSnapshot
import com.maps.navigator.navigation.VoiceAnnouncementStage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class VoiceEngineAvailability {
    INITIALIZING,
    READY_OFFLINE,
    READY_NETWORK_REQUIRED,
    LANGUAGE_UNSUPPORTED,
    UNAVAILABLE
}

data class ScheduledSpeech(
    val dedupKey: String,
    val text: String,
    val flushQueue: Boolean
)

/**
 * Pure, deterministic voice-announcement scheduler decoupled from [TextToSpeech]
 * so announcement thresholds, speed adaptation, mute behavior, and per-maneuver
 * deduplication can be unit-tested thoroughly on the JVM.
 */
class VoiceAnnouncementScheduler(
    private val configProvider: () -> AppConfig = { AppConfig() }
) {
    private val announcedKeys = LinkedHashSet<String>()

    fun reset() {
        announcedKeys.clear()
    }

    /**
     * Evaluates current route progress and vehicle speed to decide whether a new
     * Italian spoken instruction should be announced now.
     *
     * Never repeats an already announced `(maneuverId, stage)` pair.
     */
    fun evaluate(
        progress: RouteProgressSnapshot,
        speedKmh: Double,
        isMuted: Boolean
    ): ScheduledSpeech? {
        val instruction = progress.upcomingInstruction
        if (instruction.type == ManeuverType.DEPART || instruction.isTrivialContinuation) {
            return null
        }

        val cfg = configProvider()
        // Adapt lookahead thresholds gently at higher road speeds so speech finishes before turn
        val speedScale = when {
            speedKmh >= 95.0 -> 1.35
            speedKmh >= 65.0 -> 1.15
            else -> 1.0
        }

        val farThreshold = cfg.voiceFarThresholdMeters * speedScale
        val midThreshold = cfg.voiceMidThresholdMeters * speedScale
        val nearThreshold = cfg.voiceNearThresholdMeters * speedScale
        val imminentThreshold = (cfg.voiceImminentThresholdMeters * speedScale).coerceAtLeast(15.0)

        val dist = progress.distanceToNextManeuverMeters

        val stage: VoiceAnnouncementStage = when {
            progress.hasArrived || (isArrivalType(instruction.type) && dist <= imminentThreshold) ->
                VoiceAnnouncementStage.IMMINENT

            dist <= imminentThreshold && !isArrivalType(instruction.type) ->
                VoiceAnnouncementStage.IMMINENT

            dist in (imminentThreshold + 1.0)..nearThreshold ->
                VoiceAnnouncementStage.NEAR

            // Announce 200m stage when inside [nearThreshold + 25m .. midThreshold]
            dist in (nearThreshold + 25.0)..midThreshold && instruction.stepDistanceMeters >= 120.0 ->
                VoiceAnnouncementStage.MID

            // Announce 500m stage on longer road segments when inside [midThreshold + 80m .. farThreshold]
            dist in (midThreshold + 80.0)..farThreshold &&
                (dist >= 360.0 || instruction.stepDistanceMeters >= 400.0) ->
                VoiceAnnouncementStage.FAR

            else -> null
        } ?: return null

        val dedupKey = "${instruction.maneuverId}_${stage.name}"
        if (announcedKeys.contains(dedupKey)) {
            return null
        }

        // If muted, do NOT play speech; if unmuted later before a closer stage, closer stage can still play
        if (isMuted) {
            return null
        }

        recordKey(dedupKey)
        // Also mark earlier stages of this same maneuver as superseded so a late GPS lock
        // at 45 m never subsequently speaks the 200 m or 500 m prompt
        markEarlierStagesSuperseded(instruction.maneuverId, stage)

        val primarySpeech = ManeuverInterpreter.buildItalianVoiceInstruction(
            instruction = instruction,
            distanceMeters = dist,
            stage = stage
        )

        // Append brief anticipation if a tight secondary turn immediately follows at NEAR stage
        val fullSpeech = if (stage == VoiceAnnouncementStage.NEAR &&
            progress.secondaryInstruction != null &&
            (progress.secondaryInstructionDistanceMeters ?: Double.MAX_VALUE) <= 120.0
        ) {
            "$primarySpeech ${progress.secondaryInstruction.secondaryShortText}."
        } else {
            primarySpeech
        }

        val highPriorityFlush = stage == VoiceAnnouncementStage.IMMINENT || stage == VoiceAnnouncementStage.NEAR
        return ScheduledSpeech(
            dedupKey = dedupKey,
            text = fullSpeech,
            flushQueue = highPriorityFlush
        )
    }

    private fun markEarlierStagesSuperseded(maneuverId: String, reached: VoiceAnnouncementStage) {
        when (reached) {
            VoiceAnnouncementStage.IMMINENT -> {
                recordKey("${maneuverId}_${VoiceAnnouncementStage.FAR.name}")
                recordKey("${maneuverId}_${VoiceAnnouncementStage.MID.name}")
                recordKey("${maneuverId}_${VoiceAnnouncementStage.NEAR.name}")
            }
            VoiceAnnouncementStage.NEAR -> {
                recordKey("${maneuverId}_${VoiceAnnouncementStage.FAR.name}")
                recordKey("${maneuverId}_${VoiceAnnouncementStage.MID.name}")
            }
            VoiceAnnouncementStage.MID -> {
                recordKey("${maneuverId}_${VoiceAnnouncementStage.FAR.name}")
            }
            VoiceAnnouncementStage.FAR -> Unit
        }
    }

    private fun recordKey(key: String) {
        announcedKeys.add(key)
        while (announcedKeys.size > MAX_TRACKED_ANNOUNCEMENTS) {
            val iterator = announcedKeys.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun isArrivalType(type: ManeuverType): Boolean =
        type == ManeuverType.ARRIVE ||
            type == ManeuverType.ARRIVE_LEFT ||
            type == ManeuverType.ARRIVE_RIGHT

    companion object {
        private const val MAX_TRACKED_ANNOUNCEMENTS = 128
    }
}

/**
 * Native Android [TextToSpeech] voice guidance controller.
 *
 * Uses `it-IT` (`Locale.ITALY`), inspects installed voice features to truthfully
 * report offline vs network-dependent synthesis, handles mute/unmute immediately
 * without interfering with visual maneuver updates, and releases engine resources cleanly.
 */
class VoiceGuidanceManager(
    context: Context,
    configProvider: () -> AppConfig = { AppConfig() }
) {
    private val appContext = context.applicationContext
    private val scheduler = VoiceAnnouncementScheduler(configProvider)

    private var tts: TextToSpeech? = null
    private var isInitialized = false

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _availability = MutableStateFlow(VoiceEngineAvailability.INITIALIZING)
    val availability: StateFlow<VoiceEngineAvailability> = _availability.asStateFlow()

    fun ensureInitialized() {
        if (tts != null) return
        _availability.value = VoiceEngineAvailability.INITIALIZING
        try {
            tts = TextToSpeech(appContext) { status ->
                onTtsInit(status)
            }
        } catch (_: Throwable) {
            _availability.value = VoiceEngineAvailability.UNAVAILABLE
        }
    }

    private fun onTtsInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            isInitialized = false
            _availability.value = VoiceEngineAvailability.UNAVAILABLE
            return
        }

        val targetLocale = Locale.ITALY
        val langResult = engine.setLanguage(targetLocale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
            langResult == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            val fallbackIt = engine.setLanguage(Locale.ITALIAN)
            if (fallbackIt == TextToSpeech.LANG_MISSING_DATA ||
                fallbackIt == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                isInitialized = false
                _availability.value = VoiceEngineAvailability.LANGUAGE_UNSUPPORTED
                return
            }
        }

        engine.setSpeechRate(1.02f)
        engine.setPitch(1.0f)
        isInitialized = true

        // Prefer an offline Italian voice package if one is installed on the device
        val offlineVoice = runCatching {
            engine.voices?.firstOrNull { voice ->
                voice.locale.language.equals("it", ignoreCase = true) &&
                    !voice.isNetworkConnectionRequired &&
                    voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
            }
        }.getOrNull()

        if (offlineVoice != null) {
            runCatching { engine.voice = offlineVoice }
            _availability.value = VoiceEngineAvailability.READY_OFFLINE
        } else {
            val currentVoiceNeedsNet = runCatching {
                engine.voice?.isNetworkConnectionRequired ?: true
            }.getOrDefault(true)
            _availability.value = if (currentVoiceNeedsNet) {
                VoiceEngineAvailability.READY_NETWORK_REQUIRED
            } else {
                VoiceEngineAvailability.READY_OFFLINE
            }
        }
    }

    fun setMuted(muted: Boolean) {
        _isMuted.value = muted
        if (muted) {
            runCatching { tts?.stop() }
        }
    }

    fun toggleMute(): Boolean {
        val next = !_isMuted.value
        setMuted(next)
        return next
    }

    private var lastRerouteAnnouncementAtMs: Long = 0L

    fun onRouteChanged() {
        scheduler.reset()
        runCatching { tts?.stop() }
    }

    /**
     * Immediately halts any pending spoken instruction from the abandoned route and
     * announces recalculation at most once per cooldown window.
     */
    fun onReroutingStarted() {
        scheduler.reset()
        if (_isMuted.value) {
            runCatching { tts?.stop() }
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastRerouteAnnouncementAtMs >= REROUTE_SPEECH_COOLDOWN_MS) {
            lastRerouteAnnouncementAtMs = now
            speakInternal(
                text = "Ricalcolo del percorso.",
                utteranceId = "reroute_${now / REROUTE_SPEECH_COOLDOWN_MS}",
                flushQueue = true
            )
        } else {
            runCatching { tts?.stop() }
        }
    }

    /**
     * Resets announcement deduplication for the newly installed route without clipping
     * the in-progress recalculation notice unless an urgent near turn immediately flushes it.
     */
    fun onRerouteCompleted() {
        scheduler.reset()
    }

    fun onProgressUpdated(progress: RouteProgressSnapshot, speedKmh: Double) {
        val scheduled = scheduler.evaluate(
            progress = progress,
            speedKmh = speedKmh,
            isMuted = _isMuted.value
        ) ?: return

        speakInternal(scheduled.text, scheduled.dedupKey, scheduled.flushQueue)
    }

    fun announceRerouting() {
        onReroutingStarted()
    }

    /**
     * Speaks a road-hazard warning (for example a speed camera) without flushing the
     * navigation queue. Honours the mute setting and never repeats the same utterance key.
     */
    fun announceHazard(text: String) {
        if (_isMuted.value) return
        val key = "hazard_${System.currentTimeMillis()}"
        speakInternal(text = text, utteranceId = key, flushQueue = false)
    }

    private fun speakInternal(text: String, utteranceId: String, flushQueue: Boolean) {
        if (_isMuted.value) return
        if (!isInitialized) {
            ensureInitialized()
            return
        }
        val engine = tts ?: return
        val queueMode = if (flushQueue) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        runCatching {
            engine.speak(text, queueMode, null, utteranceId)
        }
    }

    fun stopSpeaking() {
        scheduler.reset()
        runCatching { tts?.stop() }
    }

    fun shutdown() {
        scheduler.reset()
        isInitialized = false
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        _availability.value = VoiceEngineAvailability.INITIALIZING
    }

    companion object {
        private const val REROUTE_SPEECH_COOLDOWN_MS = 8_000L
    }
}
