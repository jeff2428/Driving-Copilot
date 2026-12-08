package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.GeoUtils
import tw.roadguard.aegis.model.ScoredCamera
import tw.roadguard.aegis.model.SpeedCamera

/**
 * TASK-MULTI-01：驗證 HANDOFF-2 第 10.4 節「兩支測速同時提醒」契約情境 1–6。
 */
class CameraAlertQueueTest {

    private val baseLat = 25.00000
    private val baseLng = 121.50000
    private val metersPerDegLat = 111194.9266

    private fun freewayCameraAt(
        id: String,
        distMetersNorth: Double,
        limit: Int = 110,
        type: CameraType = CameraType.FIXED,
        direct: String = "北上"
    ): ScoredCamera {
        val lat = baseLat + distMetersNorth / metersPerDegLat
        val cam = SpeedCamera(
            id = id,
            city = "國道",
            region = "",
            address = "國道一號北向100公里",
            dept = "國道警局",
            lat = lat,
            lng = baseLng,
            directText = direct,
            speedLimit = limit,
            type = type
        )
        return ScoredCamera(cam, distMetersNorth, 0.0)
    }

    @Test
    fun scenario1_twoCamerasBothWithinStage1_returnsTwoGroups() {
        // 情境 1：A 國道固定測速 400 m（限 110）、B 國道警察點 700 m（限 110），車速 105
        val a = freewayCameraAt("C-00000001", 400.0, 110, CameraType.FIXED)
        val b = freewayCameraAt("C-00000002", 700.0, 110, CameraType.HOTSPOT)

        val groups = CameraAlertQueue.selectAlertGroups(listOf(a, b), speedKmh = 105)
        assertEquals(2, groups.size)
        assertEquals("C-00000001", groups[0].primaryCamera.id)
        assertEquals("固定測速", groups[0].typeLabel)
        assertEquals(110, groups[0].speedLimit)
        assertEquals("C-00000002", groups[1].primaryCamera.id)
        assertEquals("警察駐點", groups[1].typeLabel)
        assertEquals(110, groups[1].speedLimit)
    }

    @Test
    fun scenario2_secondCameraBeyondItsStage1FarThreshold_returnsOnlyFirstGroup() {
        // 情境 2：A 400 m、B 1,600 m（超出國道第一階段 1,000 m） -> 只有 A
        val a = freewayCameraAt("C-00000001", 400.0, 110, CameraType.FIXED)
        val b = freewayCameraAt("C-00000002", 1600.0, 110, CameraType.HOTSPOT)

        val groups = CameraAlertQueue.selectAlertGroups(listOf(a, b), speedKmh = 105)
        assertEquals(1, groups.size)
        assertEquals("C-00000001", groups[0].primaryCamera.id)
    }

    @Test
    fun scenario3_camerasWithin60MetersMergeIntoSingleGroupWithLowerSpeedLimit() {
        // 情境 3：A 固定測速（400 m, 限 110）與 B 科技執法（440 m, 相距 40 m, 限 90） -> 合併為 1 組「固定測速＋科技執法」，速限取 90
        val a = freewayCameraAt("C-00000001", 400.0, 110, CameraType.FIXED)
        val b = freewayCameraAt("C-00000002", 440.0, 90, CameraType.TECH)

        val groups = CameraAlertQueue.selectAlertGroups(listOf(a, b), speedKmh = 105)
        assertEquals(1, groups.size)
        val g = groups[0]
        assertEquals("固定測速＋科技執法", g.typeLabel)
        assertEquals(90, g.speedLimit)
        assertEquals(listOf("C-00000001", "C-00000002"), g.memberIds)
    }

    @Test
    fun scenario4_passingFirstCameraPromotesSecondToPrimaryWithoutRepeatingStage1() {
        // 情境 4：情境 1 中車輛通過 A 後，B 成為第一組，且因先前合併播報已標記第一階段，B 不重播第一階段
        val a = freewayCameraAt("C-00000001", 400.0, 110, CameraType.FIXED)
        val b = freewayCameraAt("C-00000002", 700.0, 110, CameraType.HOTSPOT)
        val groupsBefore = CameraAlertQueue.selectAlertGroups(listOf(a, b), speedKmh = 105)
        assertEquals(2, groupsBefore.size)

        val alertTracker = CameraAlertTracker()
        // 首次播報時標記 B 已播過第一階段
        val stA = alertTracker.update(groupsBefore[0].primaryCamera, groupsBefore[0].distanceMeters, 105)
        assertNotNull(stA)
        alertTracker.markStage1Announced(groupsBefore[1].primaryCamera.id, groupsBefore[1].distanceMeters)

        // 車輛前進 350m，A 已通過被移除，B 剩餘 350m（進入第二階段 400m 內）並成為第一組
        val bAt500 = freewayCameraAt("C-00000002", 500.0, 110, CameraType.HOTSPOT)
        val groupsAt500 = CameraAlertQueue.selectAlertGroups(listOf(bAt500), speedKmh = 105)
        assertEquals(1, groupsAt500.size)
        assertEquals("C-00000002", groupsAt500[0].primaryCamera.id)
        // 在 500m（第一階段範圍）時，B 不應重播第一階段（回傳 0）
        assertEquals(0, alertTracker.update(bAt500.camera, 500.0, 105))

        // 進入 350m（第二階段範圍 <= 400m）時，B 正常播報第二階段（回傳 2）
        val bAt350 = freewayCameraAt("C-00000002", 350.0, 110, CameraType.HOTSPOT)
        assertEquals(2, alertTracker.update(bAt350.camera, 350.0, 105))
    }

    @Test
    fun scenario5_oppositeDirectionCameraFilteredOutLeavesOnlyFirst() {
        // 情境 5：B 在對向車道（南下，車頭朝北 0°） -> 經方向過濾後只有 A
        val a = freewayCameraAt("C-00000001", 400.0, 110, CameraType.FIXED, direct = "北上")
        val bOpposite = freewayCameraAt("C-00000002", 700.0, 110, CameraType.HOTSPOT, direct = "南下")

        val filtered = listOf(a, bOpposite).filter {
            GeoUtils.isCameraDirectionCompatible(0f, it.camera.address, it.camera.directText)
        }
        val groups = CameraAlertQueue.selectAlertGroups(filtered, speedKmh = 105)
        assertEquals(1, groups.size)
        assertEquals("C-00000001", groups[0].primaryCamera.id)
    }

    @Test
    fun scenario6_secondCameraWithLowerSpeedLimitTriggersOverspeedOnlyWhenEnteringStage2() {
        // 情境 6：A 300 m（限 110）、B 700 m（限 90），車速 105，容許值 10
        val a = freewayCameraAt("C-00000001", 300.0, 110, CameraType.FIXED)
        val bFar = freewayCameraAt("C-00000002", 700.0, 90, CameraType.HOTSPOT)

        val groupsFar = CameraAlertQueue.selectAlertGroups(listOf(a, bFar), speedKmh = 105)
        assertEquals(2, groupsFar.size)
        // B 尚未進入 400m 第二階段，當下生效速限為 A 的 110 -> 車速 105（容許 10）不算超速
        val limitWhenBFar = CameraAlertQueue.effectiveSpeedLimit(groupsFar, speedKmh = 105)!!
        assertEquals(110, limitWhenBFar)
        assertFalse(105 > limitWhenBFar + 10)

        // 當 B 進入 400m 第二階段（例如 A 100m、B 380m），生效速限取兩者中較低者 90 -> 車速 105 > 90 + 10 判定超速！
        val aNear = freewayCameraAt("C-00000001", 100.0, 110, CameraType.FIXED)
        val bStage2 = freewayCameraAt("C-00000002", 380.0, 90, CameraType.HOTSPOT)
        val groupsStage2 = CameraAlertQueue.selectAlertGroups(listOf(aNear, bStage2), speedKmh = 105)
        val limitWhenBInStage2 = CameraAlertQueue.effectiveSpeedLimit(groupsStage2, speedKmh = 105)!!
        assertEquals(90, limitWhenBInStage2)
        assertTrue(105 > limitWhenBInStage2 + 10)
    }
}
