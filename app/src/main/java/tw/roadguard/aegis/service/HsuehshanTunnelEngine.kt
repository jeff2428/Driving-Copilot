package tw.roadguard.aegis.service

import tw.roadguard.aegis.model.HsuehshanAdvice
import tw.roadguard.aegis.model.TunnelObservationStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 國道 5 號雪山隧道進階引擎（M2）
 *
 * 1. 進洞前雙階段（2.2–1.0 km 初報、500 m 確認）＋雙門檻（時間差 >= 30s 且速差 >= 8% 或 >= 6 km/h）
 *    ＋ 500 m 遲滯防抖（僅事故或時間差反轉 >= 60s 才改口）＋ 出洞 2 km 交流道感知（頭城／坪林）。
 * 2. 隧道內混合位置推估：進洞車速 40% ＋ 即時該車道 VD 車速 60%，並維護誤差帶 [minPosM, maxPosM]；
 *    發生急煞時拉寬誤差帶，並以 maxPosM 提早觸發執法點提示；同時提供免 GPS 最早合法出口時間。
 */
internal class HsuehshanTunnelEngine {

    enum class ApproachStage { NONE, INITIAL, CONFIRM }

    data class LaneDecision(
        val stage: ApproachStage,
        val shouldSpeak: Boolean,
        val speechText: String,
        val recommendedLane: String, // "inner", "outer", or ""
        val exitInterchangeNote: String?
    )

    data class HybridTunnelPosition(
        val direction: String,
        val nominalPosM: Double,
        val minPosM: Double,
        val maxPosM: Double,
        val blendedSpeedKmh: Int,
        val tunnelLengthMeters: Double,
        val entryTimeMs: Long,
        val earliestLegalExitTimeMs: Long,
        val remainingLegalSeconds: Int
    ) {
        val earliestExitClockText: String
            get() = SimpleDateFormat("HH:mm:ss", Locale.TAIWAN).format(Date(earliestLegalExitTimeMs))
    }

    private var activeTunnelKey: String? = null
    private var initialRecommendedLane: String? = null
    private var initialTravelDiffSec: Double = 0.0
    private var lastAnnouncedStage: ApproachStage = ApproachStage.NONE

    // 隧道內混合位置推估狀態
    private var inTunnelDir: String? = null
    private var tunnelLengthM: Double = SOUTH_LENGTH_METERS
    private var entryTimeMs: Long = 0L
    private var entrySpeedKmh: Int = 70
    private var lastStepTimeMs: Long = 0L
    private var nominalPosM: Double = 0.0
    private var minPosM: Double = 0.0
    private var maxPosM: Double = 0.0
    private var lastBlendedSpeedKmh: Int = 70

    fun evaluateApproach(advice: HsuehshanAdvice, distanceMeters: Double): LaneDecision? {
        val stage = when {
            distanceMeters in 1000.0..2200.0 -> ApproachStage.INITIAL
            distanceMeters in 250.0..550.0 -> ApproachStage.CONFIRM
            else -> return null
        }

        val tunnelKey = "${advice.tunnelId}:${advice.direction}"
        if (activeTunnelKey != tunnelKey) {
            activeTunnelKey = tunnelKey
            initialRecommendedLane = null
            initialTravelDiffSec = 0.0
            lastAnnouncedStage = ApproachStage.NONE
        }

        if (stage == lastAnnouncedStage) return null
        if (stage == ApproachStage.CONFIRM && lastAnnouncedStage == ApproachStage.CONFIRM) return null

        // 非雪山隧道（其餘 9 座國道中長隧道）：採用 FreewayTunnelRepository 已計算好的動態門檻（2~3 車道 + 警廣單車道事故融合）
        if (advice.tunnelId != "hsuehshan") {
            return evaluateGeneralFreewayTunnel(advice, stage)
        }

        val hasBothSpeeds = advice.observationStatus == TunnelObservationStatus.VALID &&
            advice.innerSpeedKmh != null && advice.outerSpeedKmh != null &&
            advice.innerSpeedKmh > 0 && advice.outerSpeedKmh > 0
        val isSingleSideValid = advice.observationStatus == TunnelObservationStatus.VALID &&
            advice.hasLaneRecommendation && !hasBothSpeeds

        if (isSingleSideValid) {
            return evaluateGeneralFreewayTunnel(advice, stage)
        }

        if (!hasBothSpeeds) {
            lastAnnouncedStage = stage
            val fallbackText = if (stage == ApproachStage.INITIAL) {
                "前方雪山隧道禁止變換車道，請依序行駛。"
            } else {
                ""
            }
            return LaneDecision(
                stage = stage,
                shouldSpeak = fallbackText.isNotBlank(),
                speechText = fallbackText,
                recommendedLane = "",
                exitInterchangeNote = null
            )
        }

        val innerSpd = advice.innerSpeedKmh!!
        val outerSpd = advice.outerSpeedKmh!!
        val lenKm = if (advice.direction == "N") NORTH_LENGTH_METERS / 1000.0 else SOUTH_LENGTH_METERS / 1000.0
        val innerSec = (advice.innerTravelMin ?: (lenKm / innerSpd * 60.0)) * 60.0
        val outerSec = (advice.outerTravelMin ?: (lenKm / outerSpd * 60.0)) * 60.0

        val travelDiffSec = abs(innerSec - outerSec)
        val fasterLane = if (innerSec <= outerSec) "inner" else "outer"
        val speedDiffKmh = abs(innerSpd - outerSpd)
        val slowerSpd = minOf(innerSpd, outerSpd).coerceAtLeast(1)
        val speedDiffPct = speedDiffKmh.toDouble() / slowerSpd.toDouble()

        val meetsDualThreshold = travelDiffSec >= MIN_TRAVEL_DIFF_SEC &&
            (speedDiffPct >= MIN_SPEED_DIFF_PCT || speedDiffKmh >= MIN_SPEED_DIFF_KMH)

        var chosenLane = if (meetsDualThreshold) fasterLane else ""
        val hasIncident = !advice.alertEvent.isNullOrBlank()

        if (stage == ApproachStage.INITIAL) {
            initialRecommendedLane = chosenLane
            initialTravelDiffSec = if (fasterLane == "inner") (outerSec - innerSec) else (innerSec - outerSec)
            lastAnnouncedStage = stage

            if (chosenLane.isBlank()) {
                return LaneDecision(
                    stage = stage,
                    shouldSpeak = true,
                    speechText = "前方雪山隧道兩線車速相當，禁止變換車道，請依序行駛。",
                    recommendedLane = "",
                    exitInterchangeNote = null
                )
            }

            val note = exitNoteIfNeeded(advice.direction, chosenLane)
            val laneName = if (chosenLane == "inner") "內側車道" else "外側車道"
            val sb = StringBuilder()
            sb.append("即將進入雪山隧道${advice.directionLabel}，目前${laneName}較順暢，建議行駛${laneName}。")
            if (hasIncident) {
                sb.append("請注意，隧道內有路況通報：${advice.alertEvent}。")
            }
            if (note != null) {
                sb.append(note)
            }
            sb.append("隧道內全線禁止變換車道。")
            return LaneDecision(
                stage = stage,
                shouldSpeak = true,
                speechText = sb.toString(),
                recommendedLane = chosenLane,
                exitInterchangeNote = note
            )
        }

        // CONFIRM stage (500 m)：遲滯防抖
        lastAnnouncedStage = stage
        val prevLane = initialRecommendedLane
        if (prevLane.isNullOrBlank()) {
            return LaneDecision(
                stage = stage,
                shouldSpeak = false,
                speechText = "",
                recommendedLane = "",
                exitInterchangeNote = null
            )
        }

        val signedDiffNow = if (prevLane == "inner") (outerSec - innerSec) else (innerSec - outerSec)
        val reversedEnough = signedDiffNow <= -REVERSAL_HYSTERESIS_SEC
        val shouldSwitch = hasIncident || (chosenLane.isNotBlank() && chosenLane != prevLane && reversedEnough)

        if (!shouldSwitch) {
            chosenLane = prevLane
            val laneName = if (chosenLane == "inner") "內側車道" else "外側車道"
            val note = exitNoteIfNeeded(advice.direction, chosenLane)
            val confirmMsg = if (note != null) {
                "即將進洞，請維持${laneName}，${note}"
            } else {
                "即將進洞，請維持${laneName}行駛。"
            }
            return LaneDecision(
                stage = stage,
                shouldSpeak = true,
                speechText = confirmMsg,
                recommendedLane = chosenLane,
                exitInterchangeNote = note
            )
        }

        val newLane = if (chosenLane.isNotBlank() && chosenLane != prevLane) chosenLane else prevLane
        val newLaneName = if (newLane == "inner") "內側車道" else "外側車道"
        val note = exitNoteIfNeeded(advice.direction, newLane)
        val switchMsg = buildString {
            append("隧道車流變化，改建議行駛${newLaneName}。")
            if (hasIncident) append("前方有路況：${advice.alertEvent}。")
            if (note != null) append(note)
        }
        return LaneDecision(
            stage = stage,
            shouldSpeak = true,
            speechText = switchMsg,
            recommendedLane = newLane,
            exitInterchangeNote = note
        )
    }

    fun startTunnel(direction: String, entrySpeedKmh: Int, nowMs: Long) {
        val dir = if (direction.equals("N", ignoreCase = true)) "N" else "S"
        if (inTunnelDir == dir && entryTimeMs > 0L) return
        inTunnelDir = dir
        tunnelLengthM = if (dir == "N") NORTH_LENGTH_METERS else SOUTH_LENGTH_METERS
        entryTimeMs = nowMs
        this.entrySpeedKmh = entrySpeedKmh.coerceIn(30, 110)
        lastStepTimeMs = nowMs
        nominalPosM = 0.0
        minPosM = 0.0
        maxPosM = 0.0
        lastBlendedSpeedKmh = this.entrySpeedKmh
    }

    fun stepTunnel(
        vdLaneSpeedKmh: Int?,
        nowMs: Long,
        hardBrakeDetected: Boolean = false
    ): HybridTunnelPosition? {
        val dir = inTunnelDir ?: return null
        val dtSec = ((nowMs - lastStepTimeMs).coerceIn(0L, 5_000L)) / 1000.0
        lastStepTimeMs = nowMs

        val blended = computeBlendedSpeedKmh(entrySpeedKmh, vdLaneSpeedKmh)
        lastBlendedSpeedKmh = blended

        if (dtSec > 0.0) {
            val deltaM = (blended / 3.6) * dtSec
            nominalPosM = (nominalPosM + deltaM).coerceAtMost(tunnelLengthM)
            val baseDrift = deltaM * 0.06
            val brakeExtra = if (hardBrakeDetected) 45.0 else 0.0
            minPosM = (minPosM + (deltaM - baseDrift - brakeExtra).coerceAtLeast(0.0)).coerceAtMost(nominalPosM)
            maxPosM = (maxPosM + deltaM + baseDrift + (if (hardBrakeDetected) 15.0 else 0.0))
                .coerceAtMost(tunnelLengthM)
        }

        val earliestLegalExitTimeMs = computeEarliestLegalExitTimeMs(entryTimeMs, tunnelLengthM, LEGAL_MAX_SPEED_KMH)
        val remainingLegalSec = ((earliestLegalExitTimeMs - nowMs) / 1000L).toInt().coerceAtLeast(0)

        return HybridTunnelPosition(
            direction = dir,
            nominalPosM = nominalPosM,
            minPosM = minPosM,
            maxPosM = maxPosM,
            blendedSpeedKmh = blended,
            tunnelLengthMeters = tunnelLengthM,
            entryTimeMs = entryTimeMs,
            earliestLegalExitTimeMs = earliestLegalExitTimeMs,
            remainingLegalSeconds = remainingLegalSec
        )
    }

    fun currentTunnelPosition(nowMs: Long): HybridTunnelPosition? {
        val dir = inTunnelDir ?: return null
        val earliestLegalExitTimeMs = computeEarliestLegalExitTimeMs(entryTimeMs, tunnelLengthM, LEGAL_MAX_SPEED_KMH)
        val remainingLegalSec = ((earliestLegalExitTimeMs - nowMs) / 1000L).toInt().coerceAtLeast(0)
        return HybridTunnelPosition(
            direction = dir,
            nominalPosM = nominalPosM,
            minPosM = minPosM,
            maxPosM = maxPosM,
            blendedSpeedKmh = lastBlendedSpeedKmh,
            tunnelLengthMeters = tunnelLengthM,
            entryTimeMs = entryTimeMs,
            earliestLegalExitTimeMs = earliestLegalExitTimeMs,
            remainingLegalSeconds = remainingLegalSec
        )
    }

    private fun evaluateGeneralFreewayTunnel(
        advice: HsuehshanAdvice,
        stage: ApproachStage
    ): LaneDecision {
        lastAnnouncedStage = stage
        val laneDisplay = when (advice.recommendedLane) {
            "inner" -> "內側車道"
            "middle" -> "中線車道"
            "outer" -> "外側車道"
            else -> ""
        }
        val hasIncident = !advice.alertEvent.isNullOrBlank()

        if (advice.observationStatus != TunnelObservationStatus.VALID) {
            val fallbackText = if (stage == ApproachStage.INITIAL && advice.prohibitsLaneChange) {
                "前方${advice.tunnelName}禁止變換車道，請依序行駛。"
            } else {
                ""
            }
            return LaneDecision(
                stage = stage,
                shouldSpeak = fallbackText.isNotBlank(),
                speechText = fallbackText,
                recommendedLane = "",
                exitInterchangeNote = null
            )
        }

        if (stage == ApproachStage.INITIAL) {
            initialRecommendedLane = advice.recommendedLane
            if (laneDisplay.isBlank()) {
                val sameMsg = if (advice.prohibitsLaneChange) {
                    "前方${advice.tunnelName}各車道車速相當，禁止變換車道，請依序行駛。"
                } else {
                    ""
                }
                return LaneDecision(
                    stage = stage,
                    shouldSpeak = sameMsg.isNotBlank(),
                    speechText = sameMsg,
                    recommendedLane = "",
                    exitInterchangeNote = null
                )
            }
            val msg = buildString {
                append("即將進入${advice.directionLabel}，目前${laneDisplay}較順暢，建議行駛${laneDisplay}。")
                if (hasIncident) append("注意：${advice.alertEvent}。")
                if (advice.prohibitsLaneChange) append("隧道內禁止變換車道。")
            }
            return LaneDecision(
                stage = stage,
                shouldSpeak = true,
                speechText = msg,
                recommendedLane = advice.recommendedLane,
                exitInterchangeNote = null
            )
        }

        // CONFIRM (500 m)
        val prevLane = initialRecommendedLane
        if (prevLane.isNullOrBlank()) {
            return LaneDecision(stage, false, "", "", null)
        }
        val finalLane = if (hasIncident && advice.recommendedLane.isNotBlank()) advice.recommendedLane else prevLane
        val finalLaneName = when (finalLane) {
            "inner" -> "內側車道"
            "middle" -> "中線車道"
            "outer" -> "外側車道"
            else -> ""
        }
        if (finalLaneName.isBlank()) {
            return LaneDecision(stage, false, "", "", null)
        }
        val msg = if (finalLane != prevLane) {
            "隧道車流變化，改建議行駛${finalLaneName}。"
        } else {
            "即將進入${advice.tunnelName}，請維持${finalLaneName}行駛。"
        }
        return LaneDecision(
            stage = stage,
            shouldSpeak = true,
            speechText = msg,
            recommendedLane = finalLane,
            exitInterchangeNote = null
        )
    }

    fun resetApproach() {
        activeTunnelKey = null
        initialRecommendedLane = null
        initialTravelDiffSec = 0.0
        lastAnnouncedStage = ApproachStage.NONE
    }

    fun resetTunnel() {
        inTunnelDir = null
        entryTimeMs = 0L
        lastStepTimeMs = 0L
        nominalPosM = 0.0
        minPosM = 0.0
        maxPosM = 0.0
    }

    companion object {
        const val SOUTH_LENGTH_METERS = 12_946.0
        const val NORTH_LENGTH_METERS = 12_967.0
        const val LEGAL_MAX_SPEED_KMH = 90
        const val MIN_TRAVEL_DIFF_SEC = 30.0
        const val MIN_SPEED_DIFF_PCT = 0.08
        const val MIN_SPEED_DIFF_KMH = 6
        const val REVERSAL_HYSTERESIS_SEC = 60.0

        fun computeBlendedSpeedKmh(entrySpeedKmh: Int, vdLaneSpeedKmh: Int?): Int {
            val cleanEntry = entrySpeedKmh.coerceIn(20, 120)
            val cleanVd = vdLaneSpeedKmh?.takeIf { it in 10..120 } ?: return cleanEntry
            return (0.4 * cleanEntry + 0.6 * cleanVd).roundToInt()
        }

        fun computeEarliestLegalExitTimeMs(
            entryTimeMs: Long,
            tunnelLengthMeters: Double,
            speedLimitKmh: Int = LEGAL_MAX_SPEED_KMH
        ): Long {
            val mps = speedLimitKmh / 3.6
            val minTravelMs = ((tunnelLengthMeters / mps) * 1000.0).roundToInt().toLong()
            return entryTimeMs + minTravelMs
        }

        fun exitNoteIfNeeded(direction: String, recommendedLane: String): String? {
            if (recommendedLane != "inner") return null
            return if (direction.equals("S", ignoreCase = true)) {
                "若要下頭城請走外側。"
            } else {
                "若要下坪林請走外側。"
            }
        }
    }
}
