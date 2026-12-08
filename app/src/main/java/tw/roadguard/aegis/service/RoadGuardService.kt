package tw.roadguard.aegis.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.*
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import tw.roadguard.aegis.data.FreewayTunnelRegistry
import tw.roadguard.aegis.data.FreewayTunnelRepository
import tw.roadguard.aegis.data.TaiwanOpenDataRepository
import tw.roadguard.aegis.model.*
import tw.roadguard.aegis.ui.MainActivity
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class RoadGuardService : Service(), LocationListener, SensorEventListener {

    companion object {
        const val ACTION_BT_AUTO_START = "tw.roadguard.aegis.ACTION_BT_AUTO_START"
        const val ACTION_BT_DISCONNECTED = "tw.roadguard.aegis.ACTION_BT_DISCONNECTED"
        const val HSUEHSHAN_SOUTH_ENTRANCE_LAT = 24.9365
        const val HSUEHSHAN_SOUTH_ENTRANCE_LNG = 121.7142
        const val HSUEHSHAN_NORTH_ENTRANCE_LAT = 24.8512
        const val HSUEHSHAN_NORTH_ENTRANCE_LNG = 121.7960
    }

    inner class LocalBinder : Binder() {
        fun getService(): RoadGuardService = this@RoadGuardService
    }

    private val binder = LocalBinder()
    lateinit var repository: TaiwanOpenDataRepository
        private set
    lateinit var voiceEngine: VoiceAlertEngine
        private set
    lateinit var tripTraceRecorder: TripTraceRecorder
        private set
    val intervalTracker = IntervalSpeedTracker()
    private var currentZoneStatus: IntervalSpeedTracker.ZoneStatus? = null

    private var locationManager: LocationManager? = null
    private var windowManager: WindowManager? = null
    private var floatingRootView: View? = null
    private var floatingMainPill: FloatingOverlayView? = null
    private var floatingParams: WindowManager.LayoutParams? = null

    // 懸浮視窗內部元件
    private var floatSpeedLimitTv: TextView? = null
    private var floatCurrentSpeedTv: TextView? = null
    private var floatCameraTitleTv: TextView? = null
    private var floatCameraDistanceTv: TextView? = null
    private var floatRoadAlertTv: TextView? = null
    private var floatContainerBg: GradientDrawable? = null
    private var floatToggleHintTv: TextView? = null
    private var floatMuteBtnIv: android.widget.ImageView? = null
    private var actionsBarView: View? = null
    private var overlayAnimator: ValueAnimator? = null

    enum class DockSide {
        NONE,
        LEFT,
        RIGHT
    }

    var dockState: DockSide = DockSide.NONE
        private set

    var autoExpandedForAlert: Boolean = false
        private set

    private val servicePrefs by lazy {
        getSharedPreferences("roadguard_service_prefs", Context.MODE_PRIVATE)
    }

    var isEdgeDockingEnabled: Boolean
        get() = servicePrefs.getBoolean("edge_docking_enabled", true)
        set(value) {
            servicePrefs.edit().putBoolean("edge_docking_enabled", value).apply()
            if (!value && dockState != DockSide.NONE) {
                restoreFloatingOverlayFromDock()
            }
        }

    fun getOverlayWidth(): Int {
        val root = floatingRootView ?: return 0
        if (root.width > 0) return root.width
        val dm = resources.displayMetrics
        root.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST)
        )
        return if (root.measuredWidth > 0) root.measuredWidth else (dm.density * 260).toInt()
    }

    fun animateOverlayX(targetX: Int, durationMs: Long = 240L, onEnd: (() -> Unit)? = null) {
        val params = floatingParams ?: return
        val root = floatingRootView ?: return
        overlayAnimator?.cancel()
        if (params.x == targetX) {
            onEnd?.invoke()
            return
        }
        val anim = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                params.x = va.animatedValue as Int
                try {
                    windowManager?.updateViewLayout(root, params)
                } catch (_: Exception) {}
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onEnd?.invoke()
                }
            })
        }
        overlayAnimator = anim
        anim.start()
    }

    fun dockFloatingOverlay(side: DockSide) {
        val root = floatingRootView ?: return
        val dm = resources.displayMetrics
        val minHandle = (46 * dm.density).toInt()
        val measuredW = getOverlayWidth()

        actionsBarView?.visibility = View.GONE
        dockState = side
        autoExpandedForAlert = false
        root.alpha = 0.85f

        when (side) {
            DockSide.LEFT -> {
                floatToggleHintTv?.text = " ▶ "
                val targetX = -(measuredW - minHandle)
                animateOverlayX(targetX)
            }
            DockSide.RIGHT -> {
                floatToggleHintTv?.text = " ◀ "
                val targetX = dm.widthPixels - minHandle
                animateOverlayX(targetX)
            }
            DockSide.NONE -> {
                restoreFloatingOverlayFromDock()
            }
        }
    }

    fun restoreFloatingOverlayFromDock() {
        val root = floatingRootView ?: return
        val dm = resources.displayMetrics
        val prevSide = dockState
        dockState = DockSide.NONE
        autoExpandedForAlert = false
        root.alpha = 1.0f
        floatToggleHintTv?.text = " ▾ "
        actionsBarView?.visibility = View.GONE

        val measuredW = getOverlayWidth()
        val margin16 = (16 * dm.density).toInt()
        val targetX = if (prevSide == DockSide.LEFT) {
            margin16
        } else {
            (dm.widthPixels - measuredW - margin16).coerceAtLeast(margin16)
        }
        animateOverlayX(targetX)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(RadarSnapshot) -> Unit>()

    // 行車雷達設定與狀態
    var forwardConeOnly: Boolean = true
    var alertRadiusMeters: Double = 2500.0
    var currentLat: Double = 24.1605
    var currentLng: Double = 120.6311
    private var hasMeasuredSpeed = false
    var currentSpeedKmh: Int = 0
    var currentBearingDeg: Float = 0f
    private var hasValidBearing: Boolean = false
    private var lastAccurateFixTime: Long = 0L
    private var lastLocationElapsedMs: Long? = null
    private var locationTrackingStarted = false

    // 測速點鎖定追蹤（TASK-CURVE-03）：鎖定後維持到確認通過才叮咚，彎道上不再中斷、不再「轉回來又提醒」
    private val lockTracker = CameraLockTracker()
    private val overspeedDebouncer = OverspeedDebouncer(3_000L)
    private val hsuehshanEngine = HsuehshanTunnelEngine()
    private val headingFusion = HeadingFusionEngine()
    private val barometerTracker = BarometerElevationTracker()
    private var sensorManager: SensorManager? = null
    private var lastCompassPublishMs: Long = 0L
    private var lastPublishedDisplayBearing: Float = 0f
    private var wasInsideHsuehshan: Boolean = false
    private var prevSpeedForBrakeKmh: Int = 0
    private var lastTunnelRecommendedLane: String = "inner"

    // 追蹤雪山隧道進洞提醒是否已完成並進洞（進洞後不再顯示或播報車道建議）
    private var completedTunnelApproachDir: String? = null

    // 區間測速累計狀態
    private var intervalStartTimestamp: Long = 0L
    private var intervalSpeedSum: Double = 0.0
    private var intervalSampleCount: Int = 0

    // 行車模式狀態（預設待命靜音，按下開始行車後啟用）
    var isDrivingActive: Boolean = false
        private set

    // 實境模擬試駕狀態
    var isSimulating: Boolean = false
        private set
    private var simScenarioIndex: Int = 0
    private var simStep: Int = 0
    private var simRouteName: String = ""
    private data class DrivingPosition(val lat: Double, val lng: Double, val speed: Int, val bearing: Float, val hasBearing: Boolean)
    private var positionBeforeDemo: DrivingPosition? = null
    private var drivingBeforeDemo = false

    private val intervalTick = object : Runnable {
        override fun run() {
            val zone = intervalTracker.tickDeadReckoning()
            currentZoneStatus = zone
            if (zone.isDeadReckoning || zone.state == IntervalSpeedTracker.State.IDLE) {
                if (zone.state == IntervalSpeedTracker.State.IDLE) intervalTracker.clearSnapshot(this@RoadGuardService)
                val progress = if (zone.zoneLengthMeters > 0.0) {
                    (zone.distanceTraveledMeters / zone.zoneLengthMeters).toFloat().coerceIn(0f, 1f)
                } else 0f
                publishSnapshot(latestSnapshot.copy(
                    inIntervalZone = intervalTracker.isZoneActive(),
                    intervalAvgSpeedKmh = zone.averageSpeedKmh,
                    intervalRemainingSec = zone.remainingSeconds,
                    isDeadReckoning = zone.isDeadReckoning,
                    intervalProgressFraction = progress,
                    intervalSpeedLimit = zone.camera?.speedLimit ?: 0
                ))
            }
            if (intervalTracker.isZoneActive()) mainHandler.postDelayed(this, 1000L)
        }
    }

    @Volatile
    var latestSnapshot: RadarSnapshot = RadarSnapshot()
        private set

    private val isCheckingRoadEvents = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 主動確認即時道路封閉與施工（直連警廣 OpenData 優先，失敗退回 GitHub CDN），
     * 並同步刷新國道隧道即時車道快取。
     */
    fun requestFreshRoadEventsAsync(force: Boolean = false) {
        FreewayTunnelRepository.shared.refreshAsync(force = force)
        if (!isCheckingRoadEvents.compareAndSet(false, true)) return
        Thread {
            try {
                // 先推播 CHECKING 狀態讓 UI 顯示「正在確認即時路況…」
                if (force || repository.roadEventsSyncState != RoadEventsSyncState.FRESH) {
                    mainHandler.post { recomputeRadarState() }
                }
                repository.ensureFreshRoadEvents(force = force)
            } finally {
                isCheckingRoadEvents.set(false)
                mainHandler.post { recomputeRadarState() }
            }
        }.start()
    }

    private val periodicSyncRunnable = object : Runnable {
        override fun run() {
            if (isDrivingActive || repository.autoDailyUpdateEnabled) {
                requestFreshRoadEventsAsync(force = false)
            }
            mainHandler.postDelayed(this, 180_000L)
        }
    }

    private val simulationTickRunnable = object : Runnable {
        override fun run() {
            if (!isSimulating) return
            advanceSimulationStep()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = TaiwanOpenDataRepository(this)
        voiceEngine = VoiceAlertEngine(this).apply {
            onVisualAlertCallback = { isUrgent ->
                floatingMainPill?.triggerVisualAlertFlash(isUrgent)
            }
        }
        tripTraceRecorder = TripTraceRecorder(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        try {
            sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
            sensorManager?.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        } catch (_: Throwable) {
        }

        Thread {
            repository.initializeFromLocalAssets()
            mainHandler.post { recomputeRadarState() }
            // 每次冷啟動立即直連確認最新道路封閉與施工，並預熱國道隧道即時車道
            requestFreshRoadEventsAsync(force = true)
            if (repository.autoDailyUpdateEnabled) {
                repository.syncAllCloudData(forceCameras = false)
                mainHandler.post { recomputeRadarState() }
            }
        }.start()

        mainHandler.postDelayed(periodicSyncRunnable, 180_000L)
    }

    private val btDisconnectStopRunnable = Runnable {
        isDrivingActive = false
        hideFloatingOverlay()
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_BT_DISCONNECTED) {
            mainHandler.removeCallbacks(btDisconnectStopRunnable)
            mainHandler.postDelayed(btDisconnectStopRunnable, BluetoothAutoStartReceiver.DISCONNECT_STOP_DELAY_MS)
            return START_STICKY
        }
        mainHandler.removeCallbacks(btDisconnectStopRunnable)
        if (!startForegroundNotification()) return START_NOT_STICKY
        if (intent?.action == ACTION_BT_AUTO_START) {
            isDrivingActive = true
            requestFreshRoadEventsAsync(force = false)
            if (Settings.canDrawOverlays(this)) {
                showFloatingOverlay()
            }
        }
        if (!locationTrackingStarted) {
            locationTrackingStarted = true
            if (!isSimulating && intervalTracker.restoreFromSnapshot(this)) {
                mainHandler.post(intervalTick)
                recomputeRadarState()
            }
            startGpsTracking()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun addSnapshotListener(listener: (RadarSnapshot) -> Unit) {
        listeners.add(listener)
        listener(latestSnapshot)
    }

    fun removeSnapshotListener(listener: (RadarSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun startForegroundNotification(): Boolean {
        val channelId = "tw_roadguard_aegis_channel"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "神盾測速與施工封路雷達常駐服務",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "於導航期間持續監測前方測速照相、道路施工與封閉管制"
            }
            nm.createNotificationChannel(ch)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setContentTitle("🛡️ 神盾測速 + 施工封閉雷達運作中")
            .setContentText("正在背景監測前方測速照相與全台即時施工/封路")
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(1001, notification)
            }
            return true
        } catch (e: SecurityException) {
            android.util.Log.w("RoadGuardService", "定位權限不足", e)
        } catch (e: IllegalStateException) {
            android.util.Log.w("RoadGuardService", "系統目前禁止啟動前景服務", e)
        }
        stopSelf()
        return false
    }

    @SuppressLint("MissingPermission")
    fun startGpsTracking() {
        try {
            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 1f, this)
            }
            if (locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 5f, this)
            }
            val lastLoc = locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (lastLoc != null && !isSimulating) {
                onLocationChanged(lastLoc)
            }
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(location: Location) {
        if (isSimulating) return
        val now = System.currentTimeMillis()
        // 過濾精度過差之基地台漂移點 (當已有近期高精度 GPS 點時)
        if (location.hasAccuracy() && location.accuracy > 55f && (now - lastAccurateFixTime < 10_000L)) {
            return
        }
        if (!location.hasAccuracy() || location.accuracy <= 35f) {
            lastAccurateFixTime = now
        }

        lastLocationElapsedMs = location.elapsedRealtimeNanos / 1_000_000
        val prevLat = currentLat
        val prevLng = currentLng
        currentLat = location.latitude
        currentLng = location.longitude
        currentAccuracyMeters = if (location.hasAccuracy()) location.accuracy else 0f
        hasMeasuredSpeed = location.hasSpeed() && location.speed.isFinite() && location.speed >= 0f
        currentSpeedKmh = if (hasMeasuredSpeed) {
            (location.speed * 3.6f).roundToInt().coerceAtLeast(0)
        } else {
            0
        }

        val movedDist = GeoUtils.distanceMeters(prevLat, prevLng, currentLat, currentLng)
        if (location.hasBearing() && location.bearing != 0f && currentSpeedKmh >= 4) {
            currentBearingDeg = location.bearing
            hasValidBearing = true
        } else if (movedDist >= 5.0 && currentSpeedKmh >= 5) {
            currentBearingDeg = GeoUtils.bearingDeg(prevLat, prevLng, currentLat, currentLng).toFloat()
            hasValidBearing = true
        }
        // 低速或停等紅燈時保留最後有效車頭方向，避免方向歸零或亂跳抓到後方測速桿

        recomputeRadarState(newLocation = true)
    }

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    /**
     * 啟動實境模擬試駕：自動挑選或建立真實測速桿 + 道路施工/封閉測試路線
     */
    fun startDemoSimulation(scenarioIdx: Int = 0) {
        if (!isSimulating) {
            positionBeforeDemo = DrivingPosition(currentLat, currentLng, currentSpeedKmh, currentBearingDeg, hasValidBearing)
            drivingBeforeDemo = isDrivingActive
        }
        mainHandler.removeCallbacks(intervalTick)
        intervalTracker.reset()
        isDrivingActive = true
        simScenarioIndex = scenarioIdx % 8
        simStep = 0
        isSimulating = true
        hasValidBearing = true
        voiceEngine.resetMemory()
        lockTracker.reset()
        completedTunnelApproachDir = null

        when (simScenarioIndex) {
            0 -> {
                simRouteName = "模擬路線 1：台中環中路/台74線 (市政路右轉道封閉施工 + 固定測速 60)"
                currentLat = 24.1485
                currentLng = 120.6311
                currentBearingDeg = 0f // 往北行駛
                currentSpeedKmh = 74   // 故意略超速以展示神盾超速紅閃警報
                ensureDemoTargetsExist(
                    camLat = 24.1552, camLng = 120.6311, limit = 60, camType = CameraType.FIXED,
                    camAddr = "臺中市西屯區環中路三段(近朝馬路)固定測速",
                    evLat = 24.1605, evLng = 120.6311, isClosure = true,
                    evRoad = "環中路往台灣大道(市政路前)",
                    evDesc = "右轉專用道封閉施工，請提早變換至內側車道或改道黎明路"
                )
            }
            1 -> {
                simRouteName = "模擬路線 2：國道1號五楊高架南下 (機場系統匝道施工緩撞車 + 國道測速 100)"
                currentLat = 25.0815
                currentLng = 121.4419
                currentBearingDeg = 180f // 往南行駛
                currentSpeedKmh = 108
                ensureDemoTargetsExist(
                    camLat = 25.0745, camLng = 121.4419, limit = 100, camType = CameraType.FIXED,
                    camAddr = "國道一號五楊高架南下 50.2K 固定式測速照相",
                    evLat = 25.0698, evLng = 121.4419, isClosure = false,
                    evRoad = "汐止楊梅-國道1號高架南下",
                    evDesc = "機場系統出口匝道前，外側車道施工緩撞車作業中，請注意減速避讓"
                )
            }
            2 -> {
                simRouteName = "模擬路線 3：台61線西濱快速道路 (區間測速 80 + 半半施工單車道管制)"
                currentLat = 23.8235
                currentLng = 120.2830
                currentBearingDeg = 180f // 往南行駛
                currentSpeedKmh = 86
                ensureDemoTargetsExist(
                    camLat = 23.8168, camLng = 120.2830, limit = 80, camType = CameraType.INTERVAL,
                    camAddr = "台61線西濱快速道路 (區間測速起點)",
                    evLat = 23.8112, evLng = 120.2830, isClosure = true,
                    evRoad = "(西濱快速)-台61線南下 214K",
                    evDesc = "公路設施改善工程半半施工，封閉外側車道僅維持單車道通行，請依工區速限減速"
                )
            }
            3 -> {
                simRouteName = "模擬路線 4：新北坪林/北宜公路 33K (經常出沒移動式測速 40 + 彎道工程)"
                currentLat = 24.9185
                currentLng = 121.6654
                currentBearingDeg = 180f // 往南行駛
                currentSpeedKmh = 52   // 故意超速以展示經常出沒點超速預警
                ensureDemoTargetsExist(
                    camLat = 24.9125, camLng = 121.6654, limit = 40, camType = CameraType.HOTSPOT,
                    camAddr = "台9線北宜公路 33.1K 財茂彎路段【經常出沒移動式測速】",
                    evLat = 24.9085, evLng = 121.6654, isClosure = false,
                    evRoad = "北宜公路坪林段",
                    evDesc = "路面改善工程佔用外側車道，請減速慢行注意安全"
                )
            }
            4 -> {
                simRouteName = "模擬路線 5：國道5號南下 14.5K (進雪隧前車道建議 ➔ 進洞後自動停止並切換雪隧科技執法)"
                currentLat = 24.9415
                currentLng = 121.7090
                currentBearingDeg = 135f // 往東南行駛
                currentSpeedKmh = 85
                ensureDemoTargetsExist(
                    camLat = 24.9330, camLng = 121.7177, limit = 90, camType = CameraType.TECH,
                    camAddr = "國道五號南向15.8公里(雪山隧道內科技執法)",
                    evLat = 24.9295, evLng = 121.7212, isClosure = false,
                    evRoad = "國道5號雪山隧道南下",
                    evDesc = "雪山隧道內雙白線禁止變換車道，請保持安全車距"
                )
            }
            5 -> {
                simRouteName = "模擬路線 6：國道5號北上 28.8K (進雪隧前車道建議 ➔ 進洞後自動停止並切換雪隧科技執法)"
                currentLat = 24.8458
                currentLng = 121.8015
                currentBearingDeg = 318f // 往西北行駛
                currentSpeedKmh = 84
                ensureDemoTargetsExist(
                    camLat = 24.8548, camLng = 121.7924, limit = 90, camType = CameraType.TECH,
                    camAddr = "國道五號北向27.5公里(雪山隧道內科技執法)",
                    evLat = 24.8580, evLng = 121.7892, isClosure = false,
                    evRoad = "國道5號雪山隧道北上",
                    evDesc = "雪山隧道內雙白線禁止變換車道，請保持安全車距"
                )
            }
            6 -> {
                simRouteName = "模擬路線 7：國道一號南下 158.6K (后里避車彎警察駐點與雷射槍 110)"
                currentLat = 24.3400
                currentLng = 120.7185
                currentBearingDeg = 180f // 往南行駛
                currentSpeedKmh = 118   // 超速以展示紅藍警燈警戒與緊急播報
                ensureDemoTargetsExist(
                    camLat = 24.3312, camLng = 120.7185, limit = 110, camType = CameraType.HOTSPOT,
                    camAddr = "臺中市后里區國道一號南下 158.6K 大安溪橋南端避車彎【經常出沒移動式測速】",
                    evLat = 24.3250, evLng = 120.7185, isClosure = false,
                    evRoad = "國道一號南下后里路段",
                    evDesc = "前方常有流動警察駐點雷射槍取締，請減速慢行"
                )
            }
            else -> {
                // TASK-MULTI-05：連續兩支測速（國道一號南下：固定測速 110 -> 警察駐點 110），起始車速 115
                simRouteName = "模擬路線 8：國道一號南下連續兩支（固定測速 110 ➔ 700m 後警察駐點 110）"
                currentLat = 24.3400
                currentLng = 120.7185
                currentBearingDeg = 180f // 往南行駛
                currentSpeedKmh = 115
                ensureDemoTargetsExist(
                    camLat = 24.3368, camLng = 120.7185, limit = 110, camType = CameraType.FIXED,
                    camAddr = "國道一號南向158.0公里固定測速",
                    evLat = 24.3200, evLng = 120.7185, isClosure = false,
                    evRoad = "國道一號南下后里路段",
                    evDesc = "前方路段車流順暢，請保持安全車距"
                )
                repository.editDemoTargets { data ->
                    data.cameras.add(
                        1,
                        SpeedCamera(
                            id = "SIM-CAM-7-SECOND",
                            city = "實境試駕",
                            region = "測試路段",
                            address = "國道一號南下 158.6K 大安溪橋南端避車彎【經常出沒移動式測速】",
                            dept = "國道警局",
                            lat = 24.3312,
                            lng = 120.7185,
                            directText = "往南",
                            speedLimit = 110,
                            type = CameraType.HOTSPOT
                        )
                    )
                }
            }
        }

        voiceEngine.speakNow("開始實境模擬試駕：$simRouteName", urgentTone = false)
        mainHandler.removeCallbacks(simulationTickRunnable)
        mainHandler.post(simulationTickRunnable)
    }

    fun stopDemoSimulation() {
        if (!isSimulating) return
        isSimulating = false
        isDrivingActive = drivingBeforeDemo
        simRouteName = ""
        mainHandler.removeCallbacks(simulationTickRunnable)
        repository.editDemoTargets { data ->
            data.cameras.removeAll { it.id.startsWith("SIM-") }
            data.roadEvents.removeAll { it.uid.startsWith("SIM-") }
        }
        positionBeforeDemo?.let {
            currentLat = it.lat
            currentLng = it.lng
            currentSpeedKmh = it.speed
            currentBearingDeg = it.bearing
            hasValidBearing = it.hasBearing
        }
        positionBeforeDemo = null
        voiceEngine.resetMemory()
        lockTracker.reset()
        completedTunnelApproachDir = null
        intervalTracker.reset()
        if (intervalTracker.restoreFromSnapshot(this)) mainHandler.post(intervalTick)
        recomputeRadarState()
    }

    private fun ensureDemoTargetsExist(
        camLat: Double, camLng: Double, limit: Int, camType: CameraType, camAddr: String,
        evLat: Double, evLng: Double, isClosure: Boolean, evRoad: String, evDesc: String
    ) {
        repository.editDemoTargets { data ->
            data.cameras.removeAll { it.id.startsWith("SIM-") }
            data.roadEvents.removeAll { it.uid.startsWith("SIM-") }

            val dirStr = when {
                currentBearingDeg in 300f..360f || currentBearingDeg in 0f..60f -> "往北"
                currentBearingDeg in 120f..240f -> "往南"
                else -> "雙向"
            }

            data.cameras.add(
                0,
                SpeedCamera(
                    id = "SIM-CAM-$simScenarioIndex",
                    city = "實境試駕",
                    region = "測試路段",
                    address = camAddr,
                    dept = "警政署測速資料",
                    lat = camLat,
                    lng = camLng,
                    directText = dirStr,
                    speedLimit = limit,
                    type = camType
                )
            )

            val sev = if (isClosure) EventSeverity.CLOSURE else EventSeverity.CONSTRUCTION
            data.roadEvents.add(
                0,
                RoadEvent(
                    uid = "SIM-EV-$simScenarioIndex",
                    roadName = evRoad,
                    areaName = evRoad,
                    direction = dirStr,
                    lat = evLat,
                    lng = evLng,
                    rawComment = evDesc,
                    voiceSummary = "$evRoad，${sev.label}：$evDesc",
                    severity = sev,
                    category = if (limit >= 80) RoadCategory.FREEWAY else RoadCategory.LOCAL,
                    isCleared = false,
                    isActiveNow = true,
                    scheduleNote = "目前施工管制中",
                    happenTime = "剛剛通報",
                    sourceDetail = "警廣/養工處即時通報"
                )
            )
        }
    }

    private fun advanceSimulationStep() {
        simStep++
        val rad = Math.toRadians(currentBearingDeg.toDouble())
        // 每秒推進約 22 公尺 (約 80 km/h)
        val deltaDeg = 0.00020
        currentLat += cos(rad) * deltaDeg
        currentLng += sin(rad) * deltaDeg


        // 模擬接近測速桿後自動微調車速
        val maxSteps = if (simScenarioIndex == 7) 56 else 45
        if (simStep in 18..28) {
            currentSpeedKmh = (currentSpeedKmh - 2).coerceAtLeast(36)
        } else if (simStep > maxSteps) {
            simStep = 0
            startDemoSimulation((simScenarioIndex + 1) % 8)
            return
        }
        recomputeRadarState(newLocation = true)
    }

    /** 車輛目前位置相對於某支測速點的距離、夾角與直線車道延伸偏距。 */
    private var currentAccuracyMeters: Float = 0f

    private fun observeCamera(cam: SpeedCamera): CameraLockTracker.Observation {
        val dist = GeoUtils.distanceMeters(currentLat, currentLng, cam.lat, cam.lng)
        val rel = GeoUtils.angleDiff(currentBearingDeg.toDouble(), GeoUtils.bearingDeg(currentLat, currentLng, cam.lat, cam.lng))
        return CameraLockTracker.Observation.straight(dist, rel)
    }

    /**
     * 核心雙雷達運算：找出車頭前方最近的「測速照相」與「施工/封閉事件」並驅動語音與懸浮窗
     */
    fun recomputeRadarState(newLocation: Boolean = false) {
        val data = repository.roadData
        val pathIndex = repository.approachPaths.currentIndex
        val now = System.currentTimeMillis()
        val canAlert = isDrivingActive || isSimulating
        val insideHsuehshan = GeoUtils.isInsideHsuehshanTunnel(currentLat, currentLng)
        val matchedOsmRoad = repository.osmTiles.matchCurrentRoad(currentLat, currentLng, currentBearingDeg)
        val barometerHint = barometerTracker.currentHint()
        val effectiveRoadLevel = matchedOsmRoad?.roadLevel?.takeIf { it != RoadLevel.UNKNOWN } ?: barometerHint

        // 「不重複提醒」記憶到期（10 分鐘或離開 2 公里）時，同步清除該測速點的語音階段記憶
        lockTracker.expireMemory(now, currentLat, currentLng) { id ->
            data.cameras.firstOrNull { it.id == id }
        }.forEach { voiceEngine.forgetCamera(it) }

        // 1. 更新已鎖定的測速點（TASK-CURVE-03 / TASK-OSM-04）：
        //    - 有接近路段時：沿路段更新剩餘距離，離開路段靜默解除，走到路段終點才算通過並響叮咚
        //    - 無接近路段時（退路）：依直線幾何與「確認通過／偏離路線／近距離不在本車道／逾時」結束
        val headingReliable = isSimulating || (hasValidBearing && currentSpeedKmh >= CameraLockTracker.MOVING_SPEED_KMH)
        for (lockedId in lockTracker.lockedIds()) {
            val lock = lockTracker.lockOf(lockedId)
            if (lock?.camera?.type == CameraType.HOTSPOT && !voiceEngine.isHotspotAlertEnabled) {
                lockTracker.dismissDisabledAlert(lockedId)
                voiceEngine.forgetCamera(lockedId)
                continue
            }
            val lockedCam = lock?.camera?.takeIf { locked ->
                data.cameras.any { it.id == locked.id && it.lat == locked.lat && it.lng == locked.lng }
            }
            val matchedPath = lock?.matchedPath
            val ended = if (lockedCam != null && matchedPath != null) {
                if (!newLocation && insideHsuehshan) {
                    lockTracker.advanceDeadReckoning(lockedId, currentSpeedKmh, now)
                    null
                } else {
                    val pathStatus = PathMatcher.evaluatePath(
                        path = matchedPath,
                        lat = currentLat,
                        lng = currentLng,
                        bearingDeg = currentBearingDeg,
                        speedKmh = currentSpeedKmh,
                        accuracyMeters = if (isSimulating) 0f else currentAccuracyMeters
                    )
                    lockTracker.updateOnPath(lockedId, pathStatus, currentSpeedKmh, now)
                }
            } else {
                val obs = lockedCam?.let { observeCamera(it) }
                lockTracker.update(
                    cameraId = lockedId,
                    observation = obs,
                    speedKmh = currentSpeedKmh,
                    isFreewayOrElevated = lockedCam != null && CameraLockTracker.isFreewayOrElevated(lockedCam),
                    corridorMeters = if (lockedCam != null && obs != null) CameraAlertPolicy.maxCrossTrackMeters(lockedCam, obs.distanceMeters) else 0.0,
                    headingReliable = headingReliable,
                    nowMs = now
                )
            }
            if (ended?.reason == CameraLockTracker.EndReason.PASSED && canAlert) {
                voiceEngine.playCameraPassedChime()
            }
        }
        // 確認通過、且已離開 500 m 以上：清除語音階段記憶，下次經過會重新完整提醒
        for (passedId in lockTracker.passedAwaitingStageForget()) {
            val passedCam = data.cameras.firstOrNull { it.id == passedId }
            val away = passedCam == null || GeoUtils.distanceMeters(currentLat, currentLng, passedCam.lat, passedCam.lng) > CameraLockTracker.STAGE_FORGET_DISTANCE
            if (away) {
                voiceEngine.forgetCamera(passedId)
                lockTracker.markStagesForgotten(passedId)
            }
        }

        // 2. 篩選車頭正前方走廊（或 OpenStreetMap 接近路段）內的候選測速照相與地圖全域可見標示
        val useDirectionalFilter = forwardConeOnly && (hasValidBearing || currentSpeedKmh > 3 || isSimulating)
        val pathMatchesByCam = PathMatcher.findCandidateMatches(
            index = pathIndex,
            lat = currentLat,
            lng = currentLng,
            bearingDeg = currentBearingDeg,
            speedKmh = currentSpeedKmh,
            accuracyMeters = if (isSimulating) 0f else currentAccuracyMeters
        ).associateBy { it.cameraKey }
        val candidateCameras = ArrayList<ScoredCamera>()
        val mapVisibleCams = ArrayList<Pair<SpeedCamera, Double>>()

        for (cam in data.cameras) {
            val dLat = kotlin.math.abs(cam.lat - currentLat)
            val dLng = kotlin.math.abs(cam.lng - currentLng)

            // 地圖物理地標採樣（半徑 4.5 公里，不受前向角度或車道方向過濾，忠實呈現真實世界地圖地標對應）
            if (dLat <= 0.05 && dLng <= 0.05) {
                val distMap = GeoUtils.distanceMeters(currentLat, currentLng, cam.lat, cam.lng)
                if (distMap <= 4500.0) {
                    mapVisibleCams.add(cam to distMap)
                }
            }
            if (cam.type == CameraType.HOTSPOT && !voiceEngine.isHotspotAlertEnabled) continue
            val isLockedCam = lockTracker.isLocked(cam.id)
            if (!isLockedCam && CameraAlertPolicy.shouldSuppressByRoadLevel(effectiveRoadLevel, cam.roadLevel)) continue

            if (dLat > 0.035 || dLng > 0.035) continue

            val straightDist = GeoUtils.distanceMeters(currentLat, currentLng, cam.lat, cam.lng)
            if (straightDist > 3000.0) continue

            // 高架／平面重疊道路：依使用者決策「不管車速都提醒」，不再以車速排除平面測速桿
            if (CameraAlertPolicy.excludeAtLowSpeed(cam, currentSpeedKmh, isSimulating,
                    insideHsuehshan, isLockedCam, false)) {
                continue
            }

            // 若該測速點在 OpenStreetMap 接近路段索引中有對應路段，一律以接近路段比對與沿路距離為準
            if (pathIndex.hasPathForCamera(cam.id)) {
                val pathMatch = pathMatchesByCam[cam.id] ?: continue
                val alongDist = pathMatch.remainingAlongRoadMeters
                if (!isLockedCam && !lockTracker.canLock(cam.id, alongDist, now)) continue
                candidateCameras.add(ScoredCamera(cam, alongDist, pathMatch.headingDiffDeg))
                continue
            }

            // 退路（無接近路段的點，如自訂點、模擬點、unmatched 點）：沿用階段 A 幾何規則
            if (!isLockedCam && !lockTracker.canLock(cam.id, straightDist, now)) continue

            val targetBearing = GeoUtils.bearingDeg(currentLat, currentLng, cam.lat, cam.lng)
            val relAngle = GeoUtils.angleDiff(currentBearingDeg.toDouble(), targetBearing)
            val crossTrack = GeoUtils.crossTrackDistanceMeters(straightDist, relAngle)

            if (useDirectionalFilter) {
                // (A) 嚴格比對測速桿地址與拍攝方向
                if (!GeoUtils.isCameraDirectionCompatible(currentBearingDeg, cam.address, cam.directText)) {
                    continue
                }
                // (B) 前向錐形角度與橫向偏距走廊 (Cross-Track Corridor) 過濾，剔除隔壁平行道路（只用於第一次鎖定）
                if (!CameraLockTracker.inForwardCorridor(cam, straightDist, relAngle, crossTrack)) {
                    continue
                }
            }

            candidateCameras.add(ScoredCamera(cam, straightDist, relAngle))
        }

        // 依「前向距離 + 橫向偏距權重」排序，優先鎖定正前方車道上的測速桿
        candidateCameras.sortBy {
            it.distanceMeters + GeoUtils.crossTrackDistanceMeters(it.distanceMeters, it.relativeAngleDeg) * 1.8
        }

        mapVisibleCams.sortBy { it.second }
        val mapVisibleCamerasList = mapVisibleCams.take(75).map { it.first }

        // TASK-MULTI-01 / MULTI-02：把已鎖定（彎道中維持）與候選測速點合流，選出最多 2 個同時提醒群組
        val queueCandidates = ArrayList<ScoredCamera>(candidateCameras.size + 2)
        val seenCandidateIds = HashSet<String>()
        for (lockedId in lockTracker.lockedIds()) {
            val lk = lockTracker.lockOf(lockedId) ?: continue
            queueCandidates.add(ScoredCamera(lk.camera, lk.lastDistanceMeters, lk.lastRelativeAngleDeg))
            seenCandidateIds.add(lockedId)
        }
        for (sc in candidateCameras) {
            if (seenCandidateIds.add(sc.camera.id)) {
                queueCandidates.add(sc)
            }
        }

        val lockedIdSet = lockTracker.lockedIds().toSet()
        val alertGroups = CameraAlertQueue.selectAlertGroups(queueCandidates, currentSpeedKmh, lockedIdSet)

        // 將入選群組的主測速點加入 lockTracker（每支各自追蹤通過、冷卻與叮咚）
        for (group in alertGroups) {
            val cam = group.primaryCamera
            if (!lockTracker.isLocked(cam.id) &&
                group.distanceMeters <= CameraAlertPolicy.lockRadiusMeters(cam, currentSpeedKmh)
            ) {
                val pathMatch = pathMatchesByCam[cam.id]
                if (pathMatch != null) {
                    lockTracker.lockOnPath(cam, pathMatch, now)
                } else {
                    lockTracker.lock(cam, CameraLockTracker.Observation.straight(group.distanceMeters, group.relativeAngleDeg), now)
                }
            }
        }

        val nearestCam = alertGroups.firstOrNull()?.toScoredCamera()
            ?: lockTracker.primary()?.let {
                ScoredCamera(it.camera, it.lastDistanceMeters, it.lastRelativeAngleDeg)
            }
        val effectiveCamLimit = CameraAlertQueue.effectiveSpeedLimit(alertGroups, currentSpeedKmh)
            ?: nearestCam?.camera?.speedLimit
        val effectiveRoadLimit = effectiveCamLimit ?: matchedOsmRoad?.maxspeedKmh
        val rawOverspeed = effectiveRoadLimit != null &&
            currentSpeedKmh > (effectiveRoadLimit + voiceEngine.overspeedToleranceKmh)
        val isOverspeed = overspeedDebouncer.update(rawOverspeed, now, immediate = isSimulating)

        if (canAlert && alertGroups.isNotEmpty()) {
            voiceEngine.checkAndAnnounceCameraGroups(alertGroups, currentSpeedKmh, isConfirmedOverspeed = isOverspeed)
            voiceEngine.checkAndPlayProximityBeep(alertGroups.first().distanceMeters, isOverspeed, now)
        } else if (canAlert && nearestCam != null) {
            voiceEngine.checkAndAnnounceCamera(nearestCam.camera, nearestCam.distanceMeters, currentSpeedKmh, isConfirmedOverspeed = isOverspeed)
            voiceEngine.checkAndPlayProximityBeep(nearestCam.distanceMeters, isOverspeed, now)
        }

        // TASK-CURVE-05：若開啟行車軌跡記錄（除錯用），每秒寫入一列 CSV
        if (newLocation && canAlert && ::tripTraceRecorder.isInitialized) {
            val primaryLock = lockTracker.primary()
            val obs = primaryLock?.camera?.let { observeCamera(it) }
            tripTraceRecorder.recordIfEnabled(
                nowMs = now,
                lat = currentLat,
                lng = currentLng,
                speedKmh = currentSpeedKmh,
                bearingDeg = currentBearingDeg,
                accuracyM = currentAccuracyMeters,
                lockedCameraId = primaryLock?.camera?.id,
                lockState = if (primaryLock != null) "LOCKED" else "IDLE",
                distanceM = primaryLock?.lastDistanceMeters,
                residualM = obs?.residualMeters
            )
        }

        // 區間測速生命週期引擎更新
        val intervalCandidate = candidateCameras.firstOrNull { it.camera.type == CameraType.INTERVAL }
        val zoneStatus = if (newLocation) intervalTracker.onLocationUpdate(
            lat = currentLat,
            lng = currentLng,
            speedKmh = currentSpeedKmh,
            nearestIntervalCamera = intervalCandidate?.camera,
            distanceToCameraMeters = intervalCandidate?.distanceMeters ?: Double.MAX_VALUE,
            now = now
        ) else intervalTracker.getStatus(now)
        currentZoneStatus = zoneStatus

        // 區間測速快照持久化 (Snapshot Persistence)
        if (newLocation && !isSimulating && intervalTracker.isZoneActive()) {
            intervalTracker.saveSnapshotToPrefs(this)
            mainHandler.removeCallbacks(intervalTick)
            mainHandler.postDelayed(intervalTick, 3000L)
        } else if (!isSimulating && zoneStatus.state == IntervalSpeedTracker.State.COMPLETED) {
            intervalTracker.clearSnapshot(this)
        }

        if (canAlert) {
            if ((zoneStatus.state == IntervalSpeedTracker.State.APPROACHING_START || zoneStatus.state == IntervalSpeedTracker.State.IN_ZONE) && !intervalTracker.hasAnnouncedStart) {
                intervalTracker.markStartAnnounced()
                zoneStatus.camera?.let { voiceEngine.announceIntervalStart(it) }
            } else if (zoneStatus.state == IntervalSpeedTracker.State.COMPLETED && !intervalTracker.hasAnnouncedEnd) {
                intervalTracker.markEndAnnounced()
                zoneStatus.camera?.let { voiceEngine.announceIntervalEnd(it, zoneStatus.averageSpeedKmh) }
            } else if (intervalTracker.shouldTriggerOverspeedVoice(now)) {
                zoneStatus.camera?.let { voiceEngine.announceIntervalOverspeed(zoneStatus.averageSpeedKmh, it.speedLimit) }
            }
        }

        val inInterval = zoneStatus.state == IntervalSpeedTracker.State.IN_ZONE || zoneStatus.state == IntervalSpeedTracker.State.APPROACHING_END
        val intervalAvg = zoneStatus.averageSpeedKmh
        val intervalRemSec = zoneStatus.remainingSeconds

        // 3. 掃描前方施工、封閉與路況事件
        val dynamicEventRadius = when {
            currentSpeedKmh >= 85 -> 2800.0
            currentSpeedKmh >= 60 -> 1800.0
            else -> 1200.0
        }

        val candidateEvents = ArrayList<ScoredRoadEvent>()
        val mapVisibleEvs = ArrayList<Pair<RoadEvent, Double>>()
        var activeTotal = 0
        for (ev in data.roadEvents) {
            if (ev.isCleared) continue
            activeTotal++

            val dLat = kotlin.math.abs(ev.lat - currentLat)
            val dLng = kotlin.math.abs(ev.lng - currentLng)

            // 地圖物理路況事件採樣（半徑 8 公里，完整呈現地圖周遭道路封閉與施工標示）
            if (dLat <= 0.08 && dLng <= 0.08) {
                val distMap = GeoUtils.distanceMeters(currentLat, currentLng, ev.lat, ev.lng)
                if (distMap <= 8000.0) {
                    mapVisibleEvs.add(ev to distMap)
                }
            }

            val dist = GeoUtils.distanceMeters(currentLat, currentLng, ev.lat, ev.lng)
            if (dist > 25_000.0) continue

            val targetBearing = GeoUtils.bearingDeg(currentLat, currentLng, ev.lat, ev.lng)
            val relAngle = GeoUtils.angleDiff(currentBearingDeg.toDouble(), targetBearing)
            val crossTrack = GeoUtils.crossTrackDistanceMeters(dist, relAngle)

            val isAheadInCorridor = if (useDirectionalFilter) {
                relAngle <= 48.0 &&
                        crossTrack <= 95.0 &&
                        GeoUtils.isDirectionCompatible(currentBearingDeg, ev.direction)
            } else {
                relAngle <= 65.0
            }

            if (isAheadInCorridor || dist <= 5000.0) {
                candidateEvents.add(ScoredRoadEvent(ev, dist, relAngle))
            }
        }

        mapVisibleEvs.sortBy { it.second }
        val mapVisibleEventsList = mapVisibleEvs.take(35).map { it.first }

        // 前方預警優先挑選：距離在預警半徑內、位於車頭前方走廊且正在生效的「封閉管制」或「道路施工」
        candidateEvents.sortWith(
            compareBy<ScoredRoadEvent> { it.distanceMeters > dynamicEventRadius }
                .thenBy {
                    if (useDirectionalFilter) {
                        it.relativeAngleDeg > 48.0 || GeoUtils.crossTrackDistanceMeters(it.distanceMeters, it.relativeAngleDeg) > 95.0
                    } else false
                }
                .thenBy { it.event.severity.priority }
                .thenBy { it.distanceMeters }
        )

        val alertEvent = candidateEvents.firstOrNull { se ->
            val crossTrack = GeoUtils.crossTrackDistanceMeters(se.distanceMeters, se.relativeAngleDeg)
            se.distanceMeters <= dynamicEventRadius &&
                    se.event.isActiveNow &&
                    (!useDirectionalFilter || (se.relativeAngleDeg <= 48.0 && crossTrack <= 95.0 && GeoUtils.isDirectionCompatible(currentBearingDeg, se.event.direction)))
        }
        if (canAlert && alertEvent != null) {
            // 智慧警報融合：若同時有測速照相逼近 (<= 450m) 且道路封閉/施工在前方 (<= 600m)，融合為單一句型播報
            val shouldFuse = nearestCam != null && nearestCam.distanceMeters <= 450.0 && alertEvent.distanceMeters <= 600.0
            if (shouldFuse) {
                voiceEngine.announceFusedAlert(nearestCam.camera, nearestCam.distanceMeters, alertEvent.event, isOverspeed)
            } else {
                voiceEngine.checkAndAnnounceRoadEvent(alertEvent.event, alertEvent.distanceMeters)
            }
        }

        if (canAlert && (nearestCam != null || alertEvent != null || zoneStatus.state == IntervalSpeedTracker.State.COMPLETED)) {
            val arbOut = AlertArbitrator.arbitrate(
                ArbitrationInput(
                    currentSpeedKmh = currentSpeedKmh,
                    speedLimitKmh = effectiveCamLimit ?: zoneStatus.camera?.speedLimit ?: 0,
                    distanceToCameraMeters = nearestCam?.distanceMeters,
                    nearestCamera = nearestCam?.camera,
                    activeRoadEvent = alertEvent?.event,
                    isIntervalEnd = zoneStatus.state == IntervalSpeedTracker.State.COMPLETED,
                    intervalAvgSpeedKmh = zoneStatus.averageSpeedKmh,
                    isInCall = voiceEngine.isInCall(),
                    inCallAlertMode = voiceEngine.inCallAlertMode
                )
            )
            if (arbOut.isVisualFlashRequired && nearestCam?.camera?.type != CameraType.HOTSPOT) {
                floatingMainPill?.triggerVisualAlertFlash(arbOut.isUrgentTone)
            }
        }

        // 4. 國道5號 雪山隧道進洞前車道即時建議 (南下坪林端 15.2K / 北上頭城端 28.1K)
        // 核心原則：只在「進入洞口前」提醒；一旦進洞前提醒完並進入隧道 (或洞口已在車身後方)，立即停止提醒，完全交由隧道內測速雷達接手！
        val distToSouthEntrance = GeoUtils.distanceMeters(currentLat, currentLng, HSUEHSHAN_SOUTH_ENTRANCE_LAT, HSUEHSHAN_SOUTH_ENTRANCE_LNG)
        val distToNorthEntrance = GeoUtils.distanceMeters(currentLat, currentLng, HSUEHSHAN_NORTH_ENTRANCE_LAT, HSUEHSHAN_NORTH_ENTRANCE_LNG)

        // 計算車頭對準洞口的方位角，確保洞口在「車頭正前方」而非已經通過在「車尾後方」
        val bearingToSouthEntrance = GeoUtils.bearingDeg(currentLat, currentLng, HSUEHSHAN_SOUTH_ENTRANCE_LAT, HSUEHSHAN_SOUTH_ENTRANCE_LNG)
        val bearingToNorthEntrance = GeoUtils.bearingDeg(currentLat, currentLng, HSUEHSHAN_NORTH_ENTRANCE_LAT, HSUEHSHAN_NORTH_ENTRANCE_LNG)
        val angleToSouthEntrance = GeoUtils.angleDiff(currentBearingDeg.toDouble(), bearingToSouthEntrance)
        val angleToNorthEntrance = GeoUtils.angleDiff(currentBearingDeg.toDouble(), bearingToNorthEntrance)

        // 若已進入隧道內部，或已經通過洞口 (距離 < 250m 或洞口轉至車尾 > 70°)，鎖定該方向已完成提醒
        if (insideHsuehshan) {
            val tunnelDir = if (GeoUtils.angleDiff(currentBearingDeg.toDouble(), 138.0) <= 90.0) "S" else "N"
            completedTunnelApproachDir = tunnelDir
            if (!wasInsideHsuehshan) {
                wasInsideHsuehshan = true
                hsuehshanEngine.startTunnel(tunnelDir, currentSpeedKmh, now)
                if (canAlert && voiceEngine.isTunnelLaneAlertEnabled) {
                    voiceEngine.speakNow("雪山隧道全程科技執法，速限 70 至 90，禁止變換車道。", urgentTone = false)
                }
            }
            val vdAdvice = tw.roadguard.aegis.data.HsuehshanTunnelClient.getAdvice(tunnelDir, 0.0, isApproaching = false)
            val vdSpeed = if (lastTunnelRecommendedLane == "outer") vdAdvice.outerSpeedKmh else vdAdvice.innerSpeedKmh
            val hardBrake = prevSpeedForBrakeKmh - currentSpeedKmh >= 15
            hsuehshanEngine.stepTunnel(vdSpeed, now, hardBrakeDetected = hardBrake)
        } else {
            if (wasInsideHsuehshan) {
                wasInsideHsuehshan = false
                hsuehshanEngine.resetTunnel()
            }
            if (voiceEngine.hasAnnouncedTunnel("S") && (distToSouthEntrance < 250.0 || angleToSouthEntrance > 65.0)) {
                completedTunnelApproachDir = "S"
            }
            if (voiceEngine.hasAnnouncedTunnel("N") && (distToNorthEntrance < 250.0 || angleToNorthEntrance > 65.0)) {
                completedTunnelApproachDir = "N"
            }
        }
        prevSpeedForBrakeKmh = currentSpeedKmh

        // 當完全駛離雪山隧道兩端洞口 (> 4500m 且不在隧道內)，才重置進洞提醒記憶
        if (!insideHsuehshan && distToSouthEntrance > 4500.0 && distToNorthEntrance > 4500.0) {
            completedTunnelApproachDir = null
            voiceEngine.resetTunnelAnnounced()
            hsuehshanEngine.resetApproach()
        }

        val isApproachingSouth = !insideHsuehshan &&
                completedTunnelApproachDir != "S" &&
                distToSouthEntrance in 250.0..2200.0 &&
                angleToSouthEntrance <= 48.0 &&
                GeoUtils.angleDiff(currentBearingDeg.toDouble(), 138.0) <= 55.0

        val isApproachingNorth = !insideHsuehshan &&
                completedTunnelApproachDir != "N" &&
                distToNorthEntrance in 250.0..2200.0 &&
                angleToNorthEntrance <= 48.0 &&
                (GeoUtils.angleDiff(currentBearingDeg.toDouble(), 320.0) <= 55.0 ||
                        GeoUtils.angleDiff(currentBearingDeg.toDouble(), 345.0) <= 50.0)

        val otherTunnelMatch = if (!insideHsuehshan && !isApproachingSouth && !isApproachingNorth) {
            FreewayTunnelRegistry.findApproaching(currentLat, currentLng, currentBearingDeg, maxDistMeters = 2200.0)
                ?.takeIf { it.tunnel.id != "hsuehshan" && it.distanceMeters >= 250.0 }
        } else {
            null
        }

        val tunnelAdvice: HsuehshanAdvice? = when {
            isApproachingSouth -> {
                FreewayTunnelRepository.shared.refreshAsync(force = false)
                FreewayTunnelRepository.shared.getAdvice(
                    tunnelId = "hsuehshan",
                    direction = "S",
                    distanceMeters = distToSouthEntrance,
                    isApproaching = true,
                    roadEvents = data.roadEvents
                )
            }
            isApproachingNorth -> {
                FreewayTunnelRepository.shared.refreshAsync(force = false)
                FreewayTunnelRepository.shared.getAdvice(
                    tunnelId = "hsuehshan",
                    direction = "N",
                    distanceMeters = distToNorthEntrance,
                    isApproaching = true,
                    roadEvents = data.roadEvents
                )
            }
            otherTunnelMatch != null -> {
                FreewayTunnelRepository.shared.refreshAsync(force = false)
                FreewayTunnelRepository.shared.getAdvice(
                    tunnelId = otherTunnelMatch.tunnel.id,
                    direction = otherTunnelMatch.entrance.direction,
                    distanceMeters = otherTunnelMatch.distanceMeters,
                    isApproaching = true,
                    roadEvents = data.roadEvents
                )
            }
            else -> null
        }

        if (canAlert && tunnelAdvice != null && tunnelAdvice.isApproachingEntrance) {
            val distToEntrance = tunnelAdvice.distanceToEntranceMeters
            val decision = hsuehshanEngine.evaluateApproach(tunnelAdvice, distToEntrance)
            if (decision != null) {
                if (decision.recommendedLane.isNotBlank()) {
                    lastTunnelRecommendedLane = decision.recommendedLane
                }
                voiceEngine.speakTunnelDecision(decision)
            }
        }

        val hybridPos = if (insideHsuehshan) hsuehshanEngine.currentTunnelPosition(now) else null
        val effectiveIntervalZone = inInterval || hybridPos != null
        val effectiveIntervalRemSec = if (inInterval) intervalRemSec else (hybridPos?.remainingLegalSeconds ?: 0)
        val intervalProgress = if (inInterval && zoneStatus.zoneLengthMeters > 0.0) {
            (zoneStatus.distanceTraveledMeters / zoneStatus.zoneLengthMeters).toFloat().coerceIn(0f, 1f)
        } else if (hybridPos != null && hybridPos.tunnelLengthMeters > 0.0) {
            // 採用 maxPosM（最早可能到達位置）提早高亮進度
            (hybridPos.maxPosM / hybridPos.tunnelLengthMeters).toFloat().coerceIn(0f, 1f)
        } else 0f

        val displayBearing = headingFusion.resolveDisplayBearing(
            gpsBearingDeg = currentBearingDeg,
            speedKmh = currentSpeedKmh,
            hasGpsBearing = hasValidBearing,
            isSimulating = isSimulating
        )
        lastPublishedDisplayBearing = displayBearing

        val snapshot = RadarSnapshot(
            lat = currentLat,
            lng = currentLng,
            speedKmh = currentSpeedKmh,
            bearingDeg = currentBearingDeg,
            bearingLabel = GeoUtils.compassLabel(displayBearing),
            isDrivingActive = isDrivingActive,
            isSimulating = isSimulating,
            simRouteName = simRouteName,
            nearestCamera = nearestCam,
            alertCameras = alertGroups,
            isOverspeed = isOverspeed,
            inIntervalZone = effectiveIntervalZone,
            intervalAvgSpeedKmh = if (inInterval) intervalAvg else (hybridPos?.blendedSpeedKmh ?: 0),
            intervalRemainingSec = effectiveIntervalRemSec,
            nearestRoadEvent = alertEvent,
            nearbyEvents = candidateEvents.take(30),
            nearbyCameras = candidateCameras.take(25),
            mapVisibleCameras = mapVisibleCamerasList,
            mapVisibleEvents = mapVisibleEventsList,
            lastUpdatedTime = repository.lastSyncTimeStr,
            totalCamerasCount = data.cameras.size,
            totalActiveEventsCount = activeTotal,
            tunnelLaneAdvice = tunnelAdvice,
            isDeadReckoning = zoneStatus.isDeadReckoning,
            intervalProgressFraction = intervalProgress,
            intervalSpeedLimit = zoneStatus.camera?.speedLimit ?: 0,
            hasLocationFix = lastLocationElapsedMs?.let { android.os.SystemClock.elapsedRealtime() - it <= 10_000 } == true,
            hasMeasuredSpeed = hasMeasuredSpeed,
            osmRoadSpeedLimitKmh = matchedOsmRoad?.maxspeedKmh,
            currentRoadLevel = effectiveRoadLevel,
            displayBearingDeg = displayBearing,
            barometricDeltaMeters = barometerTracker.currentDeltaMeters(),
            elevationHint = barometerHint,
            roadEventsSyncState = repository.roadEventsSyncState,
            roadEventsUpdatedClock = repository.roadEventsUpdatedClock
        )
        publishSnapshot(snapshot)
    }

    private fun publishSnapshot(snapshot: RadarSnapshot) {
        latestSnapshot = snapshot
        updateFloatingOverlayUi(snapshot)
        for (l in listeners) {
            l(snapshot)
        }
    }

    /**
     * 啟動系統級「神盾測速 + 施工封閉」二合一懸浮視窗 (直接浮在 Google Maps 上方)
     * 特性：平時精簡膠囊型態，輕點主體立即展開「返回軟體」與「關閉程式」選單
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showFloatingOverlay(): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        isDrivingActive = true
        if (floatingRootView != null) return true

        val dp = { v: Int ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                v.toFloat(),
                resources.displayMetrics
            ).toInt()
        }

        // 外層垂直容器：包含主體膠囊 (mainPill) 與 點擊展開的按鈕列 (actionsBar)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val pal = tw.roadguard.aegis.ui.AppleMapTheme.palette(
            tw.roadguard.aegis.ui.AppleMapTheme.isSystemDark(this)
        )
        val mainPill = FloatingOverlayView(this)
        floatContainerBg = null

        floatSpeedLimitTv = mainPill.speedLimit
        floatCurrentSpeedTv = mainPill.currentSpeed
        floatCameraTitleTv = mainPill.cameraTitle
        floatCameraDistanceTv = mainPill.cameraDistanceText
        floatRoadAlertTv = mainPill.roadAlert
        val toggleHintTv = mainPill.toggleHint
        floatToggleHintTv = toggleHintTv
        root.addView(mainPill)

        // -------------------------------------------------------------
        // iOS Control Center 風格 3 顆純向量圓鈕：點擊懸浮窗後展開，8 秒自動收合
        // -------------------------------------------------------------
        val actionsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }
        actionsBarView = actionsBar

        val autoCollapseRunnable = Runnable {
            if (actionsBar.visibility == View.VISIBLE) {
                actionsBar.visibility = View.GONE
                toggleHintTv.text = " ▾ "
            }
        }

        val btnSize = dp(44)
        val btnPad = dp(11)

        val btnMute = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(btnPad, btnPad, btnPad, btnPad)
            contentDescription = "切換語音靜音"
            elevation = dp(6).toFloat()
            styleFloatingMuteButton(this)
            setOnClickListener {
                voiceEngine.isVoiceEnabled = !voiceEngine.isVoiceEnabled
                styleFloatingMuteButton(this)
                Toast.makeText(
                    this@RoadGuardService,
                    if (voiceEngine.isVoiceEnabled) "語音警報已開啟" else "已靜音（保留視覺警示）",
                    Toast.LENGTH_SHORT
                ).show()
                mainHandler.removeCallbacks(autoCollapseRunnable)
                mainHandler.postDelayed(autoCollapseRunnable, 8000L)
                recomputeRadarState()
            }
        }
        floatMuteBtnIv = btnMute
        actionsBar.addView(btnMute, LinearLayout.LayoutParams(btnSize, btnSize))

        val btnReturn = android.widget.ImageView(this).apply {
            setImageResource(tw.roadguard.aegis.R.drawable.ic_apple_route)
            setColorFilter(Color.WHITE)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(btnPad, btnPad, btnPad, btnPad)
            contentDescription = "返回主畫面"
            elevation = dp(6).toFloat()
            background = tw.roadguard.aegis.ui.AppleMapTheme.oval(pal.blue)
            setOnClickListener {
                val openIntent = Intent(this@RoadGuardService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                startActivity(openIntent)
                actionsBar.visibility = View.GONE
                toggleHintTv.text = " ▾ "
            }
        }
        actionsBar.addView(btnReturn, LinearLayout.LayoutParams(btnSize, btnSize).apply { leftMargin = dp(10) })

        val btnClose = android.widget.ImageView(this).apply {
            setImageResource(tw.roadguard.aegis.R.drawable.ic_apple_power)
            setColorFilter(Color.WHITE)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(btnPad, btnPad, btnPad, btnPad)
            contentDescription = "關閉程式"
            elevation = dp(6).toFloat()
            background = tw.roadguard.aegis.ui.AppleMapTheme.oval(pal.red)
            setOnClickListener {
                exitAppCompletely()
            }
        }
        actionsBar.addView(btnClose, LinearLayout.LayoutParams(btnSize, btnSize).apply { leftMargin = dp(10) })
        root.addView(actionsBar)

        // 文字換行或螢幕旋轉使視窗改變尺寸時，維持貼邊把手或完整可見的位置。
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                keepFloatingOverlayInBounds()
            }
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(90)
        }

        // 支援手指自由拖曳懸浮視窗；支援螢幕邊界外收折貼邊與點擊展開
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var isMoved = false

        mainPill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    overlayAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    isMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) {
                        isMoved = true
                        autoExpandedForAlert = false
                        val dm = resources.displayMetrics
                        val measuredW = getOverlayWidth()
                        val minVisible = dp(46)

                        // 限制 X 座標：允許移出螢幕邊界，但確保至少保留 minVisible (46dp) 在螢幕內，絕不丟失視窗
                        val minX = -(measuredW - minVisible)
                        val maxX = dm.widthPixels - minVisible
                        params.x = (initialX + dx).coerceIn(minX, maxX)

                        // 限制 Y 座標：確保在狀態列下方與虛擬導航列上方
                        val minY = dp(24)
                        val maxY = (dm.heightPixels - root.height - dp(24)).coerceAtLeast(minY)
                        params.y = (initialY + dy).coerceIn(minY, maxY)

                        try {
                            windowManager?.updateViewLayout(root, params)
                        } catch (_: Exception) {}
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isMoved) {
                        // 輕點主體：若處於邊界收折狀態，點擊立刻彈出展開；否則切換展開或收起「返回/關閉」選單
                        if (dockState != DockSide.NONE) {
                            restoreFloatingOverlayFromDock()
                        } else {
                            if (actionsBar.visibility == View.VISIBLE) {
                                actionsBar.visibility = View.GONE
                                toggleHintTv.text = " ▾ "
                                mainHandler.removeCallbacks(autoCollapseRunnable)
                            } else {
                                actionsBar.visibility = View.VISIBLE
                                toggleHintTv.text = " ▴ "
                                mainHandler.removeCallbacks(autoCollapseRunnable)
                                mainHandler.postDelayed(autoCollapseRunnable, 8000L)
                            }
                        }
                    } else {
                        // 拖曳放開：支援智慧貼邊吸附收折
                        if (isEdgeDockingEnabled) {
                            val dm = resources.displayMetrics
                            val measuredW = getOverlayWidth()
                            if (params.x < dp(24)) {
                                dockFloatingOverlay(DockSide.LEFT)
                            } else if (params.x > dm.widthPixels - measuredW - dp(24)) {
                                dockFloatingOverlay(DockSide.RIGHT)
                            } else {
                                dockState = DockSide.NONE
                                root.alpha = 1.0f
                                toggleHintTv.text = " ▾ "
                            }
                        } else {
                            dockState = DockSide.NONE
                            root.alpha = 1.0f
                            toggleHintTv.text = " ▾ "
                        }
                    }
                    true
                }
                else -> false
            }
        }

        return try {
            windowManager?.addView(root, params)
            floatingRootView = root
            floatingMainPill = mainPill
            floatingParams = params
            updateFloatingOverlayUi(latestSnapshot)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * 從懸浮視窗一鍵完全結束程式與後台常駐定位服務
     */
    fun exitAppCompletely() {
        mainHandler.post {
            Toast.makeText(this, "🛑 已完全關閉神盾行車助手", Toast.LENGTH_SHORT).show()
        }
        hideFloatingOverlay()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {
        }
        voiceEngine.shutdown()
        try {
            val exitIntent = Intent(MainActivity.ACTION_EXIT_APP).apply {
                setPackage(packageName)
            }
            sendBroadcast(exitIntent)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        mainHandler.postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 300L)
    }

    private fun styleFloatingMuteButton(btn: android.widget.ImageView) {
        val pal = tw.roadguard.aegis.ui.AppleMapTheme.palette(
            tw.roadguard.aegis.ui.AppleMapTheme.isSystemDark(this)
        )
        val on = voiceEngine.isVoiceEnabled
        btn.setImageResource(
            if (on) tw.roadguard.aegis.R.drawable.ic_apple_speaker_on else tw.roadguard.aegis.R.drawable.ic_apple_speaker_off
        )
        btn.setColorFilter(if (on) pal.textPrimary else Color.WHITE)
        btn.background = if (on) {
            tw.roadguard.aegis.ui.AppleMapTheme.oval(pal.glassSurface, pal.glassBorder, 1)
        } else {
            tw.roadguard.aegis.ui.AppleMapTheme.oval(pal.red)
        }
    }

    fun hideFloatingOverlay() {
        overlayAnimator?.cancel()
        overlayAnimator = null
        dockState = DockSide.NONE
        autoExpandedForAlert = false
        val v = floatingRootView ?: return
        try {
            windowManager?.removeView(v)
        } catch (_: Exception) {
        }
        floatingRootView = null
        floatingMainPill = null
        floatingParams = null
        actionsBarView = null
        floatToggleHintTv = null
        floatMuteBtnIv = null
        floatSpeedLimitTv = null
        floatCurrentSpeedTv = null
        floatCameraTitleTv = null
        floatCameraDistanceTv = null
        floatRoadAlertTv = null
    }

    fun isFloatingOverlayShowing(): Boolean = floatingRootView != null

    private var lastStartDrivingTime = 0L

    private fun keepFloatingOverlayInBounds() {
        val root = floatingRootView ?: return
        val params = floatingParams ?: return
        if (root.width == 0 || root.height == 0) return
        val dm = resources.displayMetrics
        val margin = (16 * dm.density).toInt()
        val handle = (46 * dm.density).toInt()
        val fullyVisibleRight = (dm.widthPixels - root.width - margin).coerceAtLeast(0)
        val targetX = when {
            dockState == DockSide.LEFT && !autoExpandedForAlert -> -(root.width - handle).coerceAtLeast(0)
            dockState == DockSide.RIGHT && !autoExpandedForAlert -> dm.widthPixels - handle
            dockState == DockSide.RIGHT -> fullyVisibleRight
            else -> params.x.coerceIn(0, fullyVisibleRight)
        }
        val minY = (24 * dm.density).toInt()
        val maxY = (dm.heightPixels - root.height - minY).coerceAtLeast(minY)
        val targetY = params.y.coerceIn(minY, maxY)
        if (params.x != targetX || params.y != targetY) {
            overlayAnimator?.cancel()
            params.x = targetX
            params.y = targetY
            try { windowManager?.updateViewLayout(root, params) } catch (_: Exception) {}
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 420dp 的浮窗在部分裝置旋轉後尺寸不變，仍必須重新檢查位置。
        floatingRootView?.post { keepFloatingOverlayInBounds() }
    }

    fun startDrivingMode() {
        val now = System.currentTimeMillis()
        if (isDrivingActive && now - lastStartDrivingTime < 5000L) {
            return
        }
        val wasActive = isDrivingActive
        isDrivingActive = true
        lastStartDrivingTime = now

        if (!wasActive) {
            voiceEngine.speakNavigation("神盾行車防護已啟動，祝您行車平安")
        }
        recomputeRadarState()
    }

    fun stopDrivingMode() {
        isDrivingActive = false
        completedTunnelApproachDir = null
        voiceEngine.speakNavigation("已切換為待命靜音模式")
        recomputeRadarState()
    }

    private fun updateFloatingOverlayUi(snap: RadarSnapshot) {
        if (floatingRootView == null) return
        mainHandler.post {
            val config = OverlayStateEvaluator.evaluate(snap, currentZoneStatus)
            floatingMainPill?.applyConfig(config)
            floatMuteBtnIv?.let { styleFloatingMuteButton(it) }

            if (dockState != DockSide.NONE && !autoExpandedForAlert) {
                floatToggleHintTv?.visibility = View.VISIBLE
            }

            val hasDangerAlert = config.mode == OverlayMode.ALERT

            // 鎖定測速點即展開，讓第一階段提醒時也能看到距離；通過後恢復貼邊。
            if (dockState != DockSide.NONE) {
                if (hasDangerAlert && !autoExpandedForAlert) {
                    autoExpandedForAlert = true
                    val dm = resources.displayMetrics
                    val margin16 = (16 * dm.density).toInt()
                    val measuredW = getOverlayWidth()
                    val targetX = if (dockState == DockSide.LEFT) {
                        margin16
                    } else {
                        (dm.widthPixels - measuredW - margin16).coerceAtLeast(margin16)
                    }
                    floatingRootView?.alpha = 1.0f
                    floatToggleHintTv?.text = " ▾ "
                    animateOverlayX(targetX)
                } else if (!hasDangerAlert && autoExpandedForAlert) {
                    autoExpandedForAlert = false
                    val dm = resources.displayMetrics
                    val minHandle = (46 * dm.density).toInt()
                    val measuredW = getOverlayWidth()
                    floatingRootView?.alpha = 0.85f
                    if (dockState == DockSide.LEFT) {
                        floatToggleHintTv?.text = " ▶ "
                        val targetX = -(measuredW - minHandle)
                        animateOverlayX(targetX)
                    } else {
                        floatToggleHintTv?.text = " ◀ "
                        val targetX = dm.widthPixels - minHandle
                        animateOverlayX(targetX)
                    }
                }
            }

            // 雙圓氣泡與 Live Activity 膠囊背景與超速轉紅樣式皆由 FloatingOverlayView.applyConfig 統一管理
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val rotMatrix = FloatArray(9)
                val orientation = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, orientation)
                val azimuthDeg = Math.toDegrees(orientation[0].toDouble()).toFloat()
                val smoothed = headingFusion.onCompassReading(azimuthDeg)
                if (!isSimulating && currentSpeedKmh < HeadingFusionEngine.SPEED_SWITCH_KMH) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (nowMs - lastCompassPublishMs >= 120L &&
                        HeadingFusionEngine.angleDelta(smoothed, lastPublishedDisplayBearing) >= 3.0f
                    ) {
                        lastCompassPublishMs = nowMs
                        lastPublishedDisplayBearing = smoothed
                        val updated = latestSnapshot.copy(
                            displayBearingDeg = smoothed,
                            bearingLabel = GeoUtils.compassLabel(smoothed)
                        )
                        publishSnapshot(updated)
                    }
                }
            }
            Sensor.TYPE_PRESSURE -> {
                val hPa = event.values.firstOrNull() ?: return
                val alt = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hPa)
                val insideTunnel = GeoUtils.isInsideHsuehshanTunnel(currentLat, currentLng)
                barometerTracker.onAltitudeSample(alt, System.currentTimeMillis(), insideTunnel)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onDestroy() {
        hideFloatingOverlay()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Throwable) {
        }
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {
        }
        voiceEngine.shutdown()
        super.onDestroy()
    }
}
