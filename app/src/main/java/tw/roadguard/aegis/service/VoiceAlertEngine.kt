package tw.roadguard.aegis.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.ToneGenerator
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.EventSeverity
import tw.roadguard.aegis.model.RoadEvent
import tw.roadguard.aegis.model.SpeedCamera
import tw.roadguard.aegis.model.VoiceAlertMode
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class ProximityBeepStage(
    val maxDistanceMeters: Double,
    val minDistanceMeters: Double,
    val intervalMs: Long,
    val isDoubleTone: Boolean
) {
    STAGE_FAR(150.0, 100.0, 1000L, false),      // 150m ~ 100m: 1.0秒單音
    STAGE_MID(100.0, 50.0, 500L, false),        // 100m ~ 50m: 0.5秒單音
    STAGE_NEAR(50.0, 0.0, 250L, false),         // 50m ~ 通過點: 0.25秒急促單音
    STAGE_NEAR_OVERSPEED(50.0, 0.0, 200L, true),// 50m ~ 通過點且超速: 0.20秒急促雙音
    NONE(Double.MAX_VALUE, 150.0, 0L, false)
}

class VoiceAlertEngine(context: Context) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences("roadguard_voice_prefs", Context.MODE_PRIVATE)

    var isVoiceEnabled: Boolean
        get() = prefs.getBoolean("voice_enabled", true)
        set(value) = prefs.edit().putBoolean("voice_enabled", value).apply()

    var isPassChimeEnabled: Boolean
        get() = prefs.getBoolean("pass_chime_enabled", true)
        set(value) = prefs.edit().putBoolean("pass_chime_enabled", value).apply()

    var overspeedToleranceKmh: Int
        get() = prefs.getInt("overspeed_tol", 10)
        set(value) = prefs.edit().putInt("overspeed_tol", value).apply()

    var isHotspotAlertEnabled: Boolean
        get() = prefs.getBoolean("hotspot_alert_enabled", true)
        set(value) = prefs.edit().putBoolean("hotspot_alert_enabled", value).apply()

    var isTunnelLaneAlertEnabled: Boolean
        get() = prefs.getBoolean("tunnel_lane_alert_enabled", true)
        set(value) = prefs.edit().putBoolean("tunnel_lane_alert_enabled", value).apply()

    var inCallAlertMode: InCallAlertMode
        get() {
            val modeStr = prefs.getString("in_call_alert_mode", InCallAlertMode.MUTE_VISUAL.name)
            return try {
                InCallAlertMode.valueOf(modeStr ?: InCallAlertMode.MUTE_VISUAL.name)
            } catch (_: Exception) {
                InCallAlertMode.MUTE_VISUAL
            }
        }
        set(value) = prefs.edit().putString("in_call_alert_mode", value.name).apply()

    var voiceAlertMode: VoiceAlertMode
        get() {
            val modeStr = prefs.getString("voice_alert_mode", VoiceAlertMode.CONCISE.name)
            return try {
                VoiceAlertMode.valueOf(modeStr ?: VoiceAlertMode.CONCISE.name)
            } catch (_: Exception) {
                VoiceAlertMode.CONCISE
            }
        }
        set(value) = prefs.edit().putString("voice_alert_mode", value.name).apply()

    @Volatile
    private var externalNavGuidanceActive: Boolean = false
    @Volatile
    private var isSelfSpeaking: Boolean = false
    private var playbackCallbackRegistered: Boolean = false

    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val hasNav = configs?.any {
                it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            } == true
            externalNavGuidanceActive = hasNav && !isSelfSpeaking
        }
    }

    var onVisualAlertCallback: ((isUrgent: Boolean) -> Unit)? = null
    private var lastProximityBeepTimeMs: Long = 0L

    // 紀錄已播報過的階段 (1=遠距初報, 2=近距提醒)
    private val announcedEventStages = ConcurrentHashMap<String, Int>()
    private val cameraAlertTracker = CameraAlertTracker()
    private var announcedTunnelDirection: String? = null
    private var lastOverspeedBeepTime = 0L

    private val toneThread = HandlerThread("RoadGuardToneThread").apply { start() }
    private val toneHandler = Handler(toneThread.looper)
    private var toneGenerator: ToneGenerator? = null

    private val audioFocusRequest: AudioFocusRequest = AudioFocusRequest.Builder(
        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
    ).setAudioAttributes(
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    ).build()

    init {
        try {
            tts = TextToSpeech(appContext, this)
        } catch (e: Exception) {
            e.printStackTrace()
        }
        try {
            audioManager.registerAudioPlaybackCallback(audioPlaybackCallback, mainHandler)
            playbackCallbackRegistered = true
        } catch (_: Throwable) {
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.TAIWAN)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.setLanguage(Locale.TRADITIONAL_CHINESE)
            }
            tts?.setSpeechRate(1.06f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isSelfSpeaking = true
                }
                override fun onDone(utteranceId: String?) {
                    isSelfSpeaking = false
                    abandonAudioFocus()
                }

                override fun onError(utteranceId: String?) {
                    isSelfSpeaking = false
                    abandonAudioFocus()
                }
            })
            isTtsReady = true
        }
    }

    fun isInCall(): Boolean {
        return try {
            val mode = audioManager.mode
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Exception) {
            false
        }
    }

    private fun requestDuckingFocus() {
        try {
            audioManager.requestAudioFocus(audioFocusRequest)
        } catch (_: Exception) {
        }
    }

    private fun abandonAudioFocus() {
        try {
            audioManager.abandonAudioFocusRequest(audioFocusRequest)
        } catch (_: Exception) {
        }
    }

    fun getProximityStage(distanceMeters: Double, isOverspeed: Boolean): ProximityBeepStage {
        return when {
            distanceMeters > 150.0 -> ProximityBeepStage.NONE
            distanceMeters > 100.0 -> ProximityBeepStage.STAGE_FAR
            distanceMeters > 50.0 -> ProximityBeepStage.STAGE_MID
            isOverspeed -> ProximityBeepStage.STAGE_NEAR_OVERSPEED
            else -> ProximityBeepStage.STAGE_NEAR
        }
    }

    fun checkAndPlayProximityBeep(distanceMeters: Double, isOverspeed: Boolean, now: Long = System.currentTimeMillis()) {
        if (!isVoiceEnabled) return
        val stage = getProximityStage(distanceMeters, isOverspeed)
        if (stage == ProximityBeepStage.NONE) return

        if (isInCall() && inCallAlertMode == InCallAlertMode.MUTE_VISUAL) {
            onVisualAlertCallback?.invoke(isOverspeed)
            return
        }

        if (now - lastProximityBeepTimeMs >= stage.intervalMs) {
            lastProximityBeepTimeMs = now
            if (stage.isDoubleTone) {
                playToneSequence(intArrayOf(ToneGenerator.TONE_PROP_ACK, ToneGenerator.TONE_PROP_BEEP2), 80)
            } else {
                playSingleTone(ToneGenerator.TONE_PROP_BEEP, 70)
            }
        }
    }

    fun isExternalNavigationPlaying(): Boolean {
        if (isSelfSpeaking) return false
        if (externalNavGuidanceActive) return true
        return try {
            audioManager.activePlaybackConfigurations.any {
                it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun playAlertToneOnly(urgentTone: Boolean = false) {
        if (!isVoiceEnabled) return
        if (isInCall() && inCallAlertMode == InCallAlertMode.MUTE_VISUAL) {
            onVisualAlertCallback?.invoke(urgentTone)
            return
        }
        if (urgentTone) {
            playToneSequence(intArrayOf(ToneGenerator.TONE_PROP_ACK, ToneGenerator.TONE_PROP_BEEP2), 140)
        } else {
            playSingleTone(ToneGenerator.TONE_PROP_BEEP, 130)
        }
    }

    fun speakNow(text: String, urgentTone: Boolean = false, flushQueue: Boolean = false, retryCount: Int = 0) {
        if (!isVoiceEnabled) return

        if (voiceAlertMode == VoiceAlertMode.BEEP_ONLY) {
            playAlertToneOnly(urgentTone)
            return
        }

        if (isInCall()) {
            when (inCallAlertMode) {
                InCallAlertMode.MUTE_VISUAL -> {
                    onVisualAlertCallback?.invoke(urgentTone)
                    return
                }
                InCallAlertMode.DUCKING -> {}
                InCallAlertMode.NORMAL -> {}
            }
        }

        // Google 地圖 / 外部導航語音防疊音：非緊急播報偵測到導航語音播放中時自動延後 1.5 秒
        if (!urgentTone && retryCount < 2 && isExternalNavigationPlaying()) {
            mainHandler.postDelayed({
                speakNow(text, urgentTone, flushQueue, retryCount + 1)
            }, 1500L)
            return
        }

        if (!isInCall() || inCallAlertMode == InCallAlertMode.DUCKING) {
            requestDuckingFocus()
        }

        if (urgentTone) {
            playToneSequence(intArrayOf(ToneGenerator.TONE_PROP_ACK, ToneGenerator.TONE_PROP_BEEP2), 140)
        } else {
            playSingleTone(ToneGenerator.TONE_PROP_BEEP, 130)
        }
        mainHandler.postDelayed({
            if (isTtsReady) {
                isSelfSpeaking = true
                val queueMode = if (flushQueue || urgentTone) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val result = tts?.speak(text, queueMode, null, "UTT-${System.currentTimeMillis()}")
                if (result != TextToSpeech.SUCCESS) {
                    isSelfSpeaking = false
                    abandonAudioFocus()
                }
            } else {
                isSelfSpeaking = false
                abandonAudioFocus()
            }
        }, 280L)
    }

    /** 區間測速專用預警播報 */
    fun announceIntervalStart(camera: SpeedCamera) {
        if (!isVoiceEnabled) return
        speakNow("注意，前方進入區間測速起點，速限 ${camera.speedLimit} 公里，請維持等速行駛", urgentTone = false)
    }

    fun announceIntervalEnd(camera: SpeedCamera, avgSpeedKmh: Int) {
        if (!isVoiceEnabled) return
        val isOver = avgSpeedKmh > camera.speedLimit
        val statusText = if (!isOver) "安全通過" else "平均時速已超速"
        speakNow("通過區間測速終點，區間平均時速 $avgSpeedKmh 公里，$statusText", urgentTone = isOver)
    }

    fun announceIntervalOverspeed(avgSpeedKmh: Int, speedLimit: Int) {
        if (!isVoiceEnabled) return
        speakNow("警告！目前區間均速 $avgSpeedKmh 公里，已超出速限 $speedLimit，請放慢車速！", urgentTone = true)
    }

    /** 多重警報智慧融合播報 (Alert Fusion) */
    fun announceFusedAlert(camera: SpeedCamera, cameraDist: Double, event: RoadEvent, isOver: Boolean) {
        if (!isVoiceEnabled) return
        val camMeters = ((cameraDist / 50).toInt() * 50).coerceAtLeast(50)
        val prefix = if (isOver) "警告！前方 $camMeters 公尺測速照相，您目前已超速！" else "注意，前方 $camMeters 公尺有測速照相，"
        val tail = if (event.severity == EventSeverity.CLOSURE) "，同時該路段有道路封閉，請減速準備改道。" else "，同時前方有${event.voiceSummary}，請減速小心行駛。"
        speakNow(prefix + tail, urgentTone = isOver || event.severity == EventSeverity.CLOSURE, flushQueue = true)
    }

    private var lastNavSpokenText: String = ""
    private var lastNavSpokenTime: Long = 0L

    fun speakNavigation(text: String) {
        if (!isVoiceEnabled) return
        val now = System.currentTimeMillis()
        if (text == lastNavSpokenText && now - lastNavSpokenTime < 4000L) {
            return
        }
        lastNavSpokenText = text
        lastNavSpokenTime = now

        requestDuckingFocus()
        if (isTtsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "NAV-${System.currentTimeMillis()}")
        } else {
            abandonAudioFocus()
        }
    }

    /**
     * 神盾測速照相兩階段語音預警（依道路速限與車速動態調整預警距離，並檢查是否正在接近中）
     */
    fun checkAndAnnounceCamera(
        camera: SpeedCamera,
        distanceMeters: Double,
        currentSpeedKmh: Int,
        isConfirmedOverspeed: Boolean? = null
    ) {
        val group = tw.roadguard.aegis.model.CameraAlertGroup(
            primaryCamera = camera,
            memberIds = listOf(camera.id),
            distanceMeters = distanceMeters,
            relativeAngleDeg = 0.0,
            speedLimit = camera.speedLimit,
            typeLabel = CameraAlertQueue.displayTypeLabel(camera.type)
        )
        checkAndAnnounceCameraGroups(listOf(group), currentSpeedKmh, isConfirmedOverspeed)
    }

    /**
     * TASK-MULTI-03：支援單支與連續兩支測速群組的語音播報與第二組階段記憶連動。
     */
    fun checkAndAnnounceCameraGroups(
        groups: List<tw.roadguard.aegis.model.CameraAlertGroup>,
        currentSpeedKmh: Int,
        isConfirmedOverspeed: Boolean? = null
    ) {
        if (!isVoiceEnabled) return
        val first = groups.firstOrNull() ?: return
        val camera = first.primaryCamera
        if (camera.type == CameraType.HOTSPOT && !isHotspotAlertEnabled) return

        val second = groups.getOrNull(1)?.takeIf {
            it.primaryCamera.type != CameraType.HOTSPOT || isHotspotAlertEnabled
        }
        val wasFirstUnannounced = cameraAlertTracker.currentStage(camera.id) == 0
        val stage = cameraAlertTracker.update(camera, first.distanceMeters, currentSpeedKmh) ?: return
        val effectiveLimit = CameraAlertQueue.effectiveSpeedLimit(groups, currentSpeedKmh) ?: first.speedLimit
        val isOver = isConfirmedOverspeed ?: (currentSpeedKmh > (effectiveLimit + overspeedToleranceKmh))
        val overspeedBeepDist = CameraAlertPolicy.thresholds(camera, currentSpeedKmh).beepMeters

        if (stage > 0) {
            val fullMsg = if (wasFirstUnannounced && second != null) {
                second.memberIds.forEach { id ->
                    cameraAlertTracker.markStage1Announced(id, second.distanceMeters)
                }
                CameraAlertPolicy.combinedMessage(first, second, isOver)
            } else {
                CameraAlertPolicy.message(camera.copy(speedLimit = first.speedLimit), stage, first.distanceMeters, isOver)
            }
            val action = CameraAlertPolicy.resolveVoiceAction(
                mode = voiceAlertMode,
                camera = camera,
                stage = stage,
                distanceMeters = first.distanceMeters,
                isOver = isOver,
                fullMessage = fullMsg
            )
            if (action.speechText != null) {
                speakNow(action.speechText, urgentTone = action.urgentTone, flushQueue = action.urgentTone)
            } else if (action.playTone) {
                playAlertToneOnly(urgentTone = action.urgentTone)
            }
        }

        // 若持續超速且在近距離內，每 4.5 秒發出神盾急促超速音
        val now = System.currentTimeMillis()
        if (isOver &&
            first.distanceMeters <= overspeedBeepDist &&
            now - lastOverspeedBeepTime > 4500L
        ) {
            lastOverspeedBeepTime = now
            playToneSequence(
                intArrayOf(
                    ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD,
                    ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
                ),
                160
            )
        }
    }

    /**
     * 通過測速照相桿時的「叮咚」解除音
     */
    fun playCameraPassedChime() {
        if (!isVoiceEnabled || !isPassChimeEnabled) return
        playToneSequence(
            intArrayOf(ToneGenerator.TONE_PROP_BEEP, ToneGenerator.TONE_PROP_ACK),
            150
        )
    }

    /**
     * 道路施工與封閉管制兩階段語音預警
     */
    fun checkAndAnnounceRoadEvent(event: RoadEvent, distanceMeters: Double) {
        if (!isVoiceEnabled || event.isCleared || !event.isActiveNow) return
        val stage = when {
            distanceMeters <= 550.0 -> 2
            distanceMeters <= 1800.0 -> 1
            else -> 0
        }
        if (stage == 0) return

        val prevStage = announcedEventStages[event.uid] ?: 0
        if (stage > prevStage) {
            announcedEventStages[event.uid] = stage
            val distStr = if (distanceMeters >= 1000.0) {
                String.format(Locale.TAIWAN, "%.1f 公里", distanceMeters / 1000.0)
            } else {
                "${((distanceMeters / 50).toInt() * 50).coerceAtLeast(100)} 公尺"
            }

            val prefix = when (event.severity) {
                EventSeverity.CLOSURE -> "道路封閉警告！前方 $distStr，"
                EventSeverity.CONSTRUCTION -> "注意施工！前方 $distStr，"
                EventSeverity.HAZARD -> "路況注意！前方 $distStr，"
                EventSeverity.CONGESTION -> "前方 $distStr，"
            }
            val tail = if (event.severity == EventSeverity.CLOSURE) "，請提早準備改道。" else "，請小心駕駛。"
            speakNow(
                text = prefix + event.voiceSummary + tail,
                urgentTone = event.severity == EventSeverity.CLOSURE
            )
        }
    }

    /**
     * 雪山隧道進洞前車道建議播報 (內側 vs 外側即時車速與推薦)
     */
    fun announceHsuehshanTunnel(advice: tw.roadguard.aegis.model.HsuehshanAdvice, force: Boolean = false) {
        if (!advice.hasLaneRecommendation) return
        if (!isVoiceEnabled) return
        if (!force && !isTunnelLaneAlertEnabled) return

        val speed = if (advice.recommendedLane == "inner") advice.innerSpeedKmh else advice.outerSpeedKmh
        val tunnelMin = advice.tunnelTravelMin?.let { kotlin.math.round(it).toInt() }

        val builder = StringBuilder()
        builder.append("即將進入雪山隧道${advice.directionLabel}。")

        if (advice.diffKmh >= 3) {
            builder.append("目前${advice.recommendedLaneName}較順暢，時速快 ${advice.diffKmh} 公里，建議行駛${advice.recommendedLaneName}！")
        } else if (advice.reason.isNotBlank() && !advice.reason.contains("雙白線") && !advice.reason.contains("連線中")) {
            builder.append("建議行駛${advice.recommendedLaneName}，${advice.reason}。")
        } else {
            builder.append("目前兩線車速相當，建議行駛${advice.recommendedLaneName}。")
        }

        if (speed != null && speed > 0 && tunnelMin != null) {
            builder.append("平均時速約 $speed 公里，預估 $tunnelMin 分鐘通過。")
        }

        if (!advice.alertEvent.isNullOrBlank()) {
            builder.append("請注意！雪隧內有路況通報：${advice.alertEvent}，請提前減速。")
        }

        builder.append("雪隧內全線禁止變換車道，請在進洞前選定車道。")

        speakNow(builder.toString(), urgentTone = false)
    }

    fun checkAndAnnounceHsuehshanTunnel(advice: tw.roadguard.aegis.model.HsuehshanAdvice) {
        if (!advice.hasLaneRecommendation) return
        if (!isVoiceEnabled || !isTunnelLaneAlertEnabled) return
        if (!advice.isApproachingEntrance) return

        // 一次進洞只播報一次
        if (announcedTunnelDirection == advice.direction) return
        announcedTunnelDirection = advice.direction

        announceHsuehshanTunnel(advice)
    }

    fun hasAnnouncedTunnel(direction: String): Boolean = announcedTunnelDirection == direction

    fun resetTunnelAnnounced() {
        announcedTunnelDirection = null
    }

    internal fun speakTunnelDecision(decision: HsuehshanTunnelEngine.LaneDecision) {
        if (!isVoiceEnabled || !isTunnelLaneAlertEnabled) return
        if (!decision.shouldSpeak || decision.speechText.isBlank()) return
        speakNow(decision.speechText, urgentTone = false)
    }

    /** 清除單一測速點的播報記憶，下次接近會重新完整提醒（TASK-CURVE-03／VOICE-01）。 */
    fun forgetCamera(cameraId: String) {
        cameraAlertTracker.forget(cameraId)
    }

    fun resetMemory() {
        cameraAlertTracker.clear()
        announcedEventStages.clear()
        resetTunnelAnnounced()
        lastProximityBeepTimeMs = 0L
    }

    private fun getOrCreateToneGenerator(): ToneGenerator? {
        if (toneGenerator == null) {
            toneGenerator = try {
                ToneGenerator(AudioManager.STREAM_MUSIC, 92)
            } catch (_: Throwable) {
                null
            }
        }
        return toneGenerator
    }

    private fun playSingleTone(toneType: Int, durationMs: Int) {
        toneHandler.post {
            try {
                getOrCreateToneGenerator()?.startTone(toneType, durationMs)
            } catch (_: Throwable) {
            }
        }
    }

    private fun playToneSequence(tones: IntArray, eachDurationMs: Int) {
        tones.forEachIndexed { index, tone ->
            val delayMs = index * (eachDurationMs + 90L)
            toneHandler.postDelayed({
                try {
                    getOrCreateToneGenerator()?.startTone(tone, eachDurationMs)
                } catch (_: Throwable) {
                }
            }, delayMs)
        }
    }

    fun shutdown() {
        try {
            if (playbackCallbackRegistered) {
                audioManager.unregisterAudioPlaybackCallback(audioPlaybackCallback)
                playbackCallbackRegistered = false
            }
        } catch (_: Throwable) {
        }
        try {
            toneHandler.removeCallbacksAndMessages(null)
            toneHandler.post {
                try {
                    toneGenerator?.release()
                    toneGenerator = null
                } catch (_: Throwable) {
                }
                try {
                    toneThread.quitSafely()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
    }
}
