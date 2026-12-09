package tw.roadguard.aegis.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import tw.roadguard.aegis.ads.AppUpdateManager
import tw.roadguard.aegis.data.FreewayTunnelRegistry
import tw.roadguard.aegis.data.FreewayTunnelRepository
import tw.roadguard.aegis.data.HsuehshanTunnelClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import tw.roadguard.aegis.model.*
import tw.roadguard.aegis.service.CameraAlertPolicy
import tw.roadguard.aegis.service.InCallAlertMode
import tw.roadguard.aegis.service.RoadGuardService
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 主畫面設計原則：
 * 1. 地圖全螢幕，是畫面主角。
 * 2. 上方只顯示「下一個需要注意的事」（封閉 > 測速 > 施工，依距離），沒有就收成一條小提示。
 * 3. 左下角時速表 + 速限牌；右側只留 3 顆圓鈕（回到車頭、語音、日夜）。
 * 4. 其他功能收進底部抽屜：附近 / 路線 / 回報 / 設定。
 */
class MainActivity : AppCompatActivity() {

    // ---------- Apple Maps 日夜自適應色票 ----------
    private val pal: AppleMapTheme.Palette
        get() = AppleMapTheme.palette(isNightNow())
    private val cBg: String get() = if (isNightNow()) "#000000" else "#F2F2F7"
    private val cCard: String get() = if (isNightNow()) "#1C1C1E" else "#FFFFFF"
    private val cField: String get() = if (isNightNow()) "#2C2C2E" else "#E5E5EA"
    private val cLine: String get() = if (isNightNow()) "#38383A" else "#D1D1D6"
    private val cText: String get() = if (isNightNow()) "#FFFFFF" else "#1C1C1E"
    private val cSub: String get() = if (isNightNow()) "#AEAEB2" else "#6C6C70"
    private val cBlue: String get() = if (isNightNow()) "#0A84FF" else "#007AFF"
    private val cRed: String get() = if (isNightNow()) "#FF453A" else "#FF3B30"
    private val cAmber: String get() = if (isNightNow()) "#FF9F0A" else "#FF9500"
    private val cPurple: String get() = if (isNightNow()) "#BF5AF2" else "#AF52DE"
    private val cGreen: String get() = if (isNightNow()) "#30D158" else "#34C759"
    private val cSlate: String get() = "#8E8E93"

    private enum class Panel { NONE, NEARBY, REPORT, TRACE, SETTINGS }

    private var svc: RoadGuardService? = null
    private var bound = false
    private var panel = Panel.NONE
    private var mapModePref = 0 // 0=自動 1=白天 2=夜間
    private var following = true
    private var headingUp = false
    private var mapReady = false
    private var hudMirrored = false
    private var nearbyFilter = 0 // 0=全部 1=封閉施工 2=測速
    private var reportLimit = 60
    private var reportDraft = ""
    private var syncingRoadData = false
    private var mapBottomInsetDp = 0
    private var lastMapPush = 0L
    private var lastMapSignature = ""
    private var lastListBuild = 0L

    // ---------- Views ----------
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var simPill: TextView
    private lateinit var idleChip: TextView
    private lateinit var alertCard: LinearLayout
    private lateinit var alertCardBg: GradientDrawable
    private lateinit var alertIconBox: FrameLayout
    private lateinit var alertIcon: TextView
    private lateinit var alertIconVector: ImageView
    private lateinit var alertDist: TextView
    private lateinit var alertType: TextView
    private lateinit var alertDrBadge: TextView
    private lateinit var alertTitle: TextView
    private lateinit var alertDesc: TextView
    private lateinit var alertSecondary: TextView
    private lateinit var alertProgressTrack: LinearLayout
    private lateinit var alertProgressFill: View
    private lateinit var alertProgressFillBg: GradientDrawable
    private lateinit var speedCircle: LinearLayout
    private lateinit var speedCircleBg: GradientDrawable
    private lateinit var speedTv: TextView
    private lateinit var speedUnitTv: TextView
    private lateinit var limitBadge: TextView
    private lateinit var compassTv: TextView
    private lateinit var fabCapsule: LinearLayout
    private lateinit var fabExit: ImageView
    private lateinit var fabRecenter: ImageView
    private lateinit var fabVoice: ImageView
    private lateinit var fabNight: ImageView
    private lateinit var bottomSheetView: LinearLayout
    private lateinit var bottomHandle: View
    private lateinit var panelScroll: ScrollView
    private lateinit var panelHost: LinearLayout
    private lateinit var navItems: List<Pair<Panel, LinearLayout>>
    private lateinit var startDrivingBtn: TextView
    private lateinit var simulationButton: TextView
    private lateinit var parkedNavigation: LinearLayout

    // 面板內動態區塊
    private var nearbyListHost: LinearLayout? = null
    private var nearbyFreshTv: TextView? = null
    private val updateManager by lazy { AppUpdateManager(applicationContext) }
    private var mapPort: WebMessagePort? = null
    private var pendingDriveStart = false
    private var locationServiceRequested = false
    private var pendingSimulation = false
    private val snapshotListener: (RadarSnapshot) -> Unit = { s -> runOnUiThread { render(s) } }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            svc = (binder as? RoadGuardService.LocalBinder)?.getService() ?: return
            bound = true
            svc?.addSnapshotListener(snapshotListener)
            svc?.requestFreshRoadEventsAsync(force = false)
            styleVoiceFab()
            updateManager.checkForAppUpdate(this@MainActivity)
            if (pendingDriveStart) {
                pendingDriveStart = false
                startDriving()
            } else if (pendingSimulation) {
                pendingSimulation = false
                showSimulationPickerDialog()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            svc?.removeSnapshotListener(snapshotListener)
            svc = null
            locationServiceRequested = false
        }
    }

    companion object {
        const val ACTION_EXIT_APP = "tw.roadguard.aegis.ACTION_EXIT_APP"
    }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_EXIT_APP) {
                finishAffinity()
                kotlin.system.exitProcess(0)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val filter = IntentFilter(ACTION_EXIT_APP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(exitReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(exitReceiver, filter)
        }
        buildUi()
        bindRadarService()
    }

    override fun onStart() {
        super.onStart()
        svc?.requestFreshRoadEventsAsync(force = false)
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission()) startRadarService()
        if (bound) styleVoiceFab()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(exitReceiver)
        } catch (_: Exception) {
        }
        if (bound) {
            svc?.removeSnapshotListener(snapshotListener)
            unbindService(conn)
            bound = false
        }
        mapPort?.close()
        webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (panel != Panel.NONE) openPanel(Panel.NONE) else @Suppress("DEPRECATION") super.onBackPressed()
    }

    /**
     * 關閉程式確認對話框
     */
    private fun confirmExitApp() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("🛑 關閉神盾行車助手")
            .setMessage("確定要完全結束程式？\n這將停止背景 GPS 測速與路況語音預警服務以節省電力。")
            .setPositiveButton("確定關閉") { _, _ ->
                exitAppCleanly()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 徹底清理資源並完全退出 App
     */
    private fun exitAppCleanly() {
        try {
            svc?.let { s ->
                s.removeSnapshotListener(snapshotListener)
                s.hideFloatingOverlay()
            }
            if (bound) {
                unbindService(conn)
                bound = false
            }
            stopService(Intent(this, RoadGuardService::class.java))
        } catch (_: Exception) {
        }
        finishAffinity()
        kotlin.system.exitProcess(0)
    }

    private fun hasLocationPermission() = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun startRadarService() {
        if (!hasLocationPermission() || locationServiceRequested) return
        val intent = Intent(this, RoadGuardService::class.java)
        startForegroundService(intent)
        locationServiceRequested = true
        bindRadarService()
    }

    private fun bindRadarService() {
        if (bound) return
        bound = bindService(Intent(this, RoadGuardService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    private fun requestPermissionsIfNeeded() {
        AlertDialog.Builder(this)
            .setTitle("啟用行車定位")
            .setMessage("定位用來計算車速與判斷前方測速或施工。精確定位才能可靠辨識相鄰道路。")
            .setPositiveButton("繼續") { _, _ ->
                ActivityCompat.requestPermissions(this, arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION
                ), 2001)
            }
            .setNegativeButton("稍後") { _, _ ->
                pendingDriveStart = false
                pendingSimulation = false
            }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2002) {
            startDriving()
            return
        }
        if (requestCode == 2001) {
            if (hasLocationPermission()) {
                startRadarService()
                if (pendingDriveStart && svc != null) {
                    pendingDriveStart = false
                    startDriving()
                }
            } else {
                pendingDriveStart = false
                pendingSimulation = false
                idleChip.text = "定位未授權"
                AlertDialog.Builder(this)
                    .setMessage("允許定位後可啟動行車警示。")
                    .setPositiveButton("開啟系統設定") { _, _ ->
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName)))
                    }
                    .setNegativeButton("稍後", null)
                    .show()
            }
        }
    }

    // =====================================================================
    // 小工具
    // =====================================================================
    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun color(hex: String) = Color.parseColor(hex)

    private fun rounded(fill: String, radius: Int, stroke: String? = null, strokeW: Int = 1) = GradientDrawable().apply {
        setColor(color(fill))
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(strokeW), color(stroke))
    }

    private fun oval(fill: String, stroke: String? = null, strokeW: Int = 1) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color(fill))
        if (stroke != null) setStroke(dp(strokeW), color(stroke))
    }

    private fun glassGradient(
        colors: IntArray,
        radius: Int,
        strokeHex: String? = null,
        strokeW: Int = 1
    ) = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
        cornerRadius = dp(radius).toFloat()
        if (strokeHex != null) setStroke(dp(strokeW), color(strokeHex))
    }

    private fun glassOval(
        colors: IntArray,
        strokeHex: String? = null,
        strokeW: Int = 2
    ) = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
        shape = GradientDrawable.OVAL
        if (strokeHex != null) setStroke(dp(strokeW), color(strokeHex))
    }

    private fun tv(text: String, sp: Float, hex: String = cText, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color(hex))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun fmtDist(m: Double): String =
        if (m >= 1000) String.format(Locale.TAIWAN, "%.1f 公里", m / 1000.0) else "${((m / 10).roundToInt() * 10).coerceAtLeast(10)} 公尺"

    private fun sevLabel(s: EventSeverity) = when (s) {
        EventSeverity.CLOSURE -> "道路封閉"
        EventSeverity.CONSTRUCTION -> "道路施工"
        EventSeverity.HAZARD -> "事故／障礙"
        EventSeverity.CONGESTION -> "車多壅塞"
    }

    private fun sevGlyph(s: EventSeverity) = when (s) {
        EventSeverity.CLOSURE -> "封"
        EventSeverity.CONSTRUCTION -> "工"
        EventSeverity.HAZARD -> "警"
        EventSeverity.CONGESTION -> "塞"
    }

    private fun sevIconRes(s: EventSeverity): Int = when (s) {
        EventSeverity.CLOSURE -> tw.roadguard.aegis.R.drawable.ic_apple_closure
        EventSeverity.CONSTRUCTION -> tw.roadguard.aegis.R.drawable.ic_apple_warning
        EventSeverity.HAZARD -> tw.roadguard.aegis.R.drawable.ic_apple_warning
        EventSeverity.CONGESTION -> tw.roadguard.aegis.R.drawable.ic_apple_route
    }

    private fun sevColor(s: EventSeverity) = when (s) {
        EventSeverity.CLOSURE -> cRed
        EventSeverity.CONSTRUCTION -> cAmber
        EventSeverity.HAZARD -> cPurple
        EventSeverity.CONGESTION -> cSlate
    }

    private fun isNightNow(): Boolean = when (mapModePref) {
        1 -> false
        2 -> true
        else -> Calendar.getInstance().get(Calendar.HOUR_OF_DAY).let { it >= 18 || it < 6 }
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(root.windowToken, 0)
    }

    // =====================================================================
    // 版面
    // =====================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(color(cBg)) }
        if (Build.VERSION.SDK_INT >= 35 && applicationInfo.targetSdkVersion >= 35) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
                val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }

        // ---- 1. 全螢幕地圖 ----
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setBackgroundColor(color("#0E1420"))
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (request.isForMainFrame && request.hasGesture() && uri.scheme == "https" &&
                        uri.host in setOf("www.openstreetmap.org", "opendatacommons.org")) {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                    }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (url != "https://roadguard.tw/") return
                    mapPort?.close()
                    val ports = view.createWebMessageChannel()
                    mapPort = ports[0]
                    ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                        override fun onMessage(port: WebMessagePort, message: WebMessage) {
                            val value = message.data
                            if (value == "true" || value == "false") {
                                following = value == "true"
                                styleRecenterFab()
                            }
                        }
                    })
                    view.postWebMessage(WebMessage("roadguard-map", arrayOf(ports[1])), Uri.parse("https://roadguard.tw"))
                    mapReady = true
                    applyMapMode()
                    updateMapControlInset()
                    svc?.latestSnapshot?.let { pushMap(it, force = true) }
                }
            }
        }
        root.addView(webView, FrameLayout.LayoutParams(MATCH, MATCH))
        loadMap()

        // ---- 2. 前景疊層（不攔截地圖手勢） ----
        val overlay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))

        overlay.addView(buildTopArea(), lp(MATCH, WRAP))

        val middle = FrameLayout(this)
        overlay.addView(middle, lp(MATCH, 0, 1f))
        middle.addView(buildFabColumn(), FrameLayout.LayoutParams(WRAP, WRAP, Gravity.END or Gravity.BOTTOM).apply {
            rightMargin = dp(12); bottomMargin = dp(12)
        })
        middle.addView(buildSpeedometer(), FrameLayout.LayoutParams(dp(112), WRAP, Gravity.START or Gravity.BOTTOM).apply {
            leftMargin = dp(10); bottomMargin = dp(6)
        })

        val bottomSheet = buildBottomSheet()
        bottomSheet.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                mapBottomInsetDp = ((bottom - top) / resources.displayMetrics.density).roundToInt()
                updateMapControlInset()
            }
        }
        overlay.addView(bottomSheet, lp(MATCH, WRAP))
        setContentView(root)
    }

    private fun loadMap() {
        val html = assets.open("radar_map.html").bufferedReader().use { it.readText() }
        val css = assets.open("leaflet.css").bufferedReader().use { it.readText() }
        val js = assets.open("leaflet.js").bufferedReader().use { it.readText() }
        val page = html.replace("/*LEAFLET_CSS*/", css).replace("/*LEAFLET_JS*/", js)
        // 以 https 為 base，讓圖磚請求帶有正常 Referer
        webView.loadDataWithBaseURL("https://roadguard.tw/", page, "text/html", "UTF-8", null)
    }

    private fun buildTopArea(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), 0)
        }

        simPill = tv("模擬試駕", 12f, "#FFFFFF", true).apply {
            background = AppleMapTheme.roundedRect(pal.amber, dp(14).toFloat())
            setPadding(dp(14), dp(6), dp(14), dp(6))
            elevation = dp(4).toFloat()
            visibility = View.GONE
        }
        wrap.addView(simPill, lp(WRAP, WRAP).apply { bottomMargin = dp(8); gravity = Gravity.CENTER_HORIZONTAL })

        idleChip = tv(if (hasLocationPermission()) "定位已授權・待機" else "尚未開啟定位", 13f, cText, true).apply {
            background = AppleMapTheme.roundedRect(pal.glassSurface, dp(18).toFloat(), pal.glassBorder, 1)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            elevation = dp(6).toFloat()
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        wrap.addView(idleChip, lp(WRAP, WRAP).apply { gravity = Gravity.CENTER_HORIZONTAL })

        alertCardBg = AppleMapTheme.roundedRect(pal.glassSurface, dp(22).toFloat(), pal.glassBorder, 1)
        alertCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = alertCardBg
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
            elevation = dp(10).toFloat()
        }
        alertIconBox = FrameLayout(this)
        alertIcon = tv("", 22f, "#1C1C1E", true).apply { gravity = Gravity.CENTER }
        alertIconVector = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            visibility = View.GONE
        }
        alertIconBox.addView(alertIcon, FrameLayout.LayoutParams(MATCH, MATCH))
        alertIconBox.addView(alertIconVector, FrameLayout.LayoutParams(MATCH, MATCH))
        alertCard.addView(alertIconBox, lp(dp(52), dp(52)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val distRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        alertDist = tv("1.9 公里", 26f, cText, true).apply { fontFeatureSettings = "tnum" }
        alertType = tv("道路施工", 14f, cAmber, true).apply { setPadding(dp(8), 0, 0, dp(3)) }
        distRow.addView(alertDist, lp(WRAP, WRAP))
        distRow.addView(alertType, lp(0, WRAP, 1f))
        col.addView(distRow)

        alertDrBadge = tv("隧道推估中", 11f, "#FFFFFF", true).apply {
            background = AppleMapTheme.roundedRect(pal.blue, dp(8).toFloat())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            visibility = View.GONE
        }
        col.addView(alertDrBadge, lp(WRAP, WRAP).apply { topMargin = dp(2); bottomMargin = dp(2) })

        alertTitle = tv("", 15f, cText, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        alertDesc = tv("", 12.5f, cSub).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        alertSecondary = tv("", 12f, cSub, true).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END; visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        alertProgressFillBg = AppleMapTheme.roundedRect(pal.blue, dp(3).toFloat())
        alertProgressFill = View(this).apply { background = alertProgressFillBg }
        alertProgressTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1.0f
            background = AppleMapTheme.roundedRect(pal.progressTrack, dp(3).toFloat())
            addView(alertProgressFill, lp(0, MATCH, 0f))
            visibility = View.GONE
        }
        col.addView(alertTitle)
        col.addView(alertDesc)
        col.addView(alertSecondary)
        col.addView(alertProgressTrack, lp(MATCH, dp(4)).apply { topMargin = dp(8) })
        alertCard.addView(col, lp(0, WRAP, 1f))
        wrap.addView(alertCard, lp(MATCH, WRAP))
        return wrap
    }

    private fun fabIconBtn(resId: Int, desc: String, onClick: () -> Unit) = ImageView(this).apply {
        setImageResource(resId)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(11), dp(11), dp(11), dp(11))
        contentDescription = desc
        setOnClickListener { onClick() }
    }

    private fun buildFabColumn(): View {
        fabCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AppleMapTheme.roundedRect(pal.glassSurface, dp(16).toFloat(), pal.glassBorder, 1)
            elevation = dp(8).toFloat()
        }
        fabExit = fabIconBtn(tw.roadguard.aegis.R.drawable.ic_apple_power, "關閉軟體") { exitAppCleanly() }.apply {
            setColorFilter(pal.red)
        }
        fabNight = fabIconBtn(tw.roadguard.aegis.R.drawable.ic_apple_moon, "切換日夜模式") { cycleMapMode() }
        fabVoice = fabIconBtn(tw.roadguard.aegis.R.drawable.ic_apple_speaker_on, "切換語音") { toggleVoice() }
        fabRecenter = fabIconBtn(tw.roadguard.aegis.R.drawable.ic_apple_location, "回到車頭／切換車頭朝上") {
            if (!following) {
                following = true
                if (mapReady) webView.evaluateJavascript("window.recenter();", null)
                styleRecenterFab()
            } else {
                toggleHeadingUp()
            }
        }
        val sep0 = View(this).apply { setBackgroundColor(pal.separator) }
        val sep1 = View(this).apply { setBackgroundColor(pal.separator) }
        val sep2 = View(this).apply { setBackgroundColor(pal.separator) }
        val controls = listOf(fabExit, fabNight, fabVoice, fabRecenter)
        fabCapsule.addView(fabExit, lp(dp(44), dp(44)))
        fabCapsule.addView(sep0, lp(MATCH, 1))
        fabCapsule.addView(fabNight, lp(dp(44), dp(44)))
        fabCapsule.addView(sep1, lp(MATCH, 1))
        fabCapsule.addView(fabVoice, lp(dp(44), dp(44)))
        fabCapsule.addView(sep2, lp(MATCH, 1))
        fabCapsule.addView(fabRecenter, lp(dp(44), dp(44)))

        fun placeControls(horizontal: Boolean) {
            fabCapsule.orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            sep0.layoutParams = if (horizontal) lp(1, MATCH) else lp(MATCH, 1)
            sep1.layoutParams = if (horizontal) lp(1, MATCH) else lp(MATCH, 1)
            sep2.layoutParams = if (horizontal) lp(1, MATCH) else lp(MATCH, 1)
            controls.forEach { it.layoutParams = lp(dp(44), dp(44)) }
        }
        placeControls(resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        root.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val horizontal = right - left > bottom - top
            if (horizontal != (fabCapsule.orientation == LinearLayout.HORIZONTAL)) placeControls(horizontal)
        }
        styleRecenterFab()
        return fabCapsule
    }

    private fun buildSpeedometer(): View {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val box = FrameLayout(this)
        speedCircleBg = AppleMapTheme.oval(pal.glassSurface, pal.glassBorder, 1)
        speedCircle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = speedCircleBg
            elevation = dp(8).toFloat()
        }
        speedTv = tv("—", 32f, cText, true).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            if (resources.configuration.fontScale > 1.2f) {
                setAutoSizeTextTypeUniformWithConfiguration(18, 32, 1, TypedValue.COMPLEX_UNIT_SP)
            }
        }
        speedUnitTv = tv("km/h", 10.5f, cSub).apply { gravity = Gravity.CENTER }
        speedCircle.addView(speedTv)
        speedCircle.addView(speedUnitTv)
        box.addView(speedCircle, FrameLayout.LayoutParams(dp(86), dp(86), Gravity.BOTTOM or Gravity.START))

        limitBadge = tv("60", 15f, "#1C1C1E", true).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
            background = AppleMapTheme.oval(Color.WHITE, Color.parseColor("#FF3B30"), dp(4))
            elevation = dp(10).toFloat()
            visibility = View.GONE
        }
        box.addView(limitBadge, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END))
        wrapper.addView(box, lp(dp(98), dp(98)))

        compassTv = tv("北 0°", 11.5f, cSub, true).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
            background = AppleMapTheme.roundedRect(pal.glassSurface, dp(12).toFloat(), pal.glassBorder, 1)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            elevation = dp(4).toFloat()
            setOnClickListener { toggleHeadingUp() }
        }
        wrapper.addView(compassTv, lp(WRAP, WRAP).apply { topMargin = dp(4) })
        return wrapper
    }

    private fun buildBottomSheet(): View {
        bottomSheetView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(pal.sheetBg)
                val r = dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(1, pal.glassBorder)
            }
            setPadding(dp(16), dp(8), dp(16), dp(10))
            elevation = dp(14).toFloat()
            isClickable = true // 抽屜本身吃掉觸控，避免誤觸地圖
        }

        bottomHandle = View(this).apply { background = AppleMapTheme.roundedRect(pal.separator, dp(3).toFloat()) }
        val handleWrap = FrameLayout(this).apply {
            setPadding(0, dp(4), 0, dp(10))
            setOnClickListener { if (panel != Panel.NONE) openPanel(Panel.NONE) else openPanel(Panel.NEARBY) }
        }
        handleWrap.addView(bottomHandle, FrameLayout.LayoutParams(dp(36), dp(5), Gravity.CENTER_HORIZONTAL))
        bottomSheetView.addView(handleWrap, lp(MATCH, WRAP))

        panelScroll = ScrollView(this).apply { visibility = View.GONE; isVerticalScrollBarEnabled = false }
        panelHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(10)) }
        panelScroll.addView(panelHost)
        val panelH = (resources.displayMetrics.heightPixels * 0.46f).toInt()
        bottomSheetView.addView(panelScroll, lp(MATCH, panelH))

        startDrivingBtn = tv("開始行車", 16f, "#FFFFFF", true).apply {
            gravity = Gravity.CENTER
            background = AppleMapTheme.roundedRect(pal.blue, dp(14).toFloat())
            setOnClickListener { startDriving() }
        }
        bottomSheetView.addView(startDrivingBtn, lp(MATCH, dp(52)).apply { topMargin = dp(8) })
        simulationButton = tv("模擬試駕", 14f, cBlue, true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { showSimulationPickerDialog() }
        }
        bottomSheetView.addView(simulationButton, lp(MATCH, dp(44)))

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val defs = listOf(
            Triple(Panel.NEARBY, tw.roadguard.aegis.R.drawable.ic_apple_list, "附近"),
            Triple(Panel.REPORT, tw.roadguard.aegis.R.drawable.ic_apple_flag, "回報"),
            Triple(Panel.TRACE, tw.roadguard.aegis.R.drawable.ic_apple_route, "軌跡"),
            Triple(Panel.SETTINGS, tw.roadguard.aegis.R.drawable.ic_apple_settings, "設定")
        )
        navItems = defs.map { (p, icon, label) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(48)
                contentDescription = label
                setPadding(0, dp(6), 0, dp(6))
                setOnClickListener { openPanel(p) }
            }
            item.addView(ImageView(this).apply {
                setImageResource(icon)
                setColorFilter(pal.textSecondary)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, lp(dp(20), dp(20)))
            item.addView(tv(label, 11.5f, cSub, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(2), 0, 0) })
            nav.addView(item, lp(0, WRAP, 1f))
            p to item
        }
        parkedNavigation = nav
        bottomSheetView.addView(nav, lp(MATCH, WRAP))
        return bottomSheetView
    }

    // =====================================================================
    // 抽屜面板
    // =====================================================================
    private fun openPanel(p: Panel) {
        val target = if (panel == p) Panel.NONE else p
        panel = target
        hideKeyboard()
        panelHost.removeAllViews()
        nearbyListHost = null
        nearbyFreshTv = null

        when (target) {
            Panel.NONE -> {}
            Panel.NEARBY -> buildNearbyPanel()
            Panel.REPORT -> buildReportPanel()
            Panel.TRACE -> buildTracePanel()
            Panel.SETTINGS -> buildSettingsPanel()
        }
        panelScroll.visibility = if (target == Panel.NONE) View.GONE else View.VISIBLE
        panelScroll.scrollTo(0, 0)

        for ((np, item) in navItems) {
            val on = np == target
            val tint = if (on) pal.blue else pal.textSecondary
            item.background = if (on) AppleMapTheme.roundedRect(
                if (pal.isDark) Color.parseColor("#260A84FF") else Color.parseColor("#1A007AFF"),
                dp(12).toFloat()
            ) else null
            (item.getChildAt(0) as ImageView).setColorFilter(tint)
            (item.getChildAt(1) as TextView).setTextColor(tint)
        }
        if (target == Panel.NEARBY) svc?.latestSnapshot?.let { renderNearbyList(it) }
    }

    private fun sectionTitle(text: String, sub: String? = null): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(10)) }
        col.addView(tv(text, 18f, cText, true))
        if (sub != null) col.addView(tv(sub, 12f, cSub).apply { setPadding(0, dp(2), 0, 0) })
        return col
    }

    private fun chipRow(labels: List<String>, selected: Int, onPick: (Int) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = AppleMapTheme.roundedRect(pal.fieldBg, dp(10).toFloat())
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        labels.forEachIndexed { i, label ->
            val on = i == selected
            row.addView(tv(label, 13f, if (on) cText else cSub, on).apply {
                gravity = Gravity.CENTER
                background = if (on) AppleMapTheme.roundedRect(pal.groupBg, dp(8).toFloat()) else null
                if (on) elevation = dp(2).toFloat()
                setPadding(dp(8), dp(7), dp(8), dp(7))
                setOnClickListener { onPick(i) }
            }, lp(0, WRAP, 1f))
        }
        val wrap = LinearLayout(this).apply { setPadding(0, 0, 0, dp(10)) }
        wrap.addView(row, lp(MATCH, WRAP))
        return wrap
    }

    /** 統一的清單列：左側圖示方塊、中間標題說明、右側距離 */
    private fun listRow(
        iconText: String, iconFill: String, iconTextColor: String,
        title: String, sub: String, right: String, onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(cCard, 14)
            setPadding(dp(10), dp(10), dp(12), dp(10))
            setOnClickListener { onClick() }
        }
        row.addView(tv(iconText, 16f, iconTextColor, true).apply {
            gravity = Gravity.CENTER
            background = when (iconFill) {
                "CAM" -> oval("#FFFFFF", "#E5383B", 3)
                "HOTSPOT" -> oval("#FFF7ED", "#EA580C", 3)
                else -> rounded(iconFill, 10)
            }
        }, lp(dp(40), dp(40)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, dp(8), 0) }
        col.addView(tv(title, 14f, cText, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        col.addView(tv(sub, 12f, cSub).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        row.addView(col, lp(0, WRAP, 1f))
        row.addView(tv(right, 13f, cText, true))
        val wrap = LinearLayout(this).apply { setPadding(0, 0, 0, dp(8)) }
        wrap.addView(row, lp(MATCH, WRAP))
        return wrap
    }

    private fun eventRow(se: ScoredRoadEvent): View {
        val e = se.event
        val dirPart = if (e.direction.isNotBlank()) " ${e.direction}" else ""
        val srcTag = if (e.sourceDetail.contains("公路局")) " · 公路局" else ""
        val subText = when {
            e.isActiveNow -> e.rawComment
            e.scheduleNote.startsWith("即將施工") -> "（${e.scheduleNote}）${e.rawComment}"
            else -> "（目前非施工時段）${e.rawComment}"
        }
        return listRow(
            sevGlyph(e.severity), sevColor(e.severity), "#FFFFFF",
            "${sevLabel(e.severity)}・${e.roadName}$dirPart$srcTag",
            subText,
            fmtDist(se.distanceMeters)
        ) {
            if (mapReady) webView.evaluateJavascript("window.focusPoint(${e.lat},${e.lng});", null)
            showEventDialog(e)
        }
    }

    private fun cameraRow(sc: ScoredCamera): View {
        val c = sc.camera
        val isHotspot = c.type == CameraType.HOTSPOT
        val fill = if (isHotspot) "HOTSPOT" else "CAM"
        return listRow(
            "${c.speedLimit}", fill, if (isHotspot) "#FF9500" else "#1C1C1E",
            "${c.type.label}・速限 ${c.speedLimit}",
            "${c.city}${c.region} ${c.address}",
            fmtDist(sc.distanceMeters)
        ) {
            if (mapReady) webView.evaluateJavascript("window.focusPoint(${c.lat},${c.lng});", null)
        }
    }

    // ---- 附近 ----
    private fun buildNearbyPanel() {
        panelHost.addView(sectionTitle("附近路況與測速"))
        nearbyFreshTv = tv("", 12f, cSub).apply { setPadding(0, 0, 0, dp(8)) }
        panelHost.addView(nearbyFreshTv)

        panelHost.addView(actionRow("同步圖資", "測速與即時路況") {
            syncRoadData()
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(10) })

        panelHost.addView(chipRow(listOf("全部", "封閉・施工", "測速照相"), nearbyFilter) {
            nearbyFilter = it
            openPanel(Panel.NONE); openPanel(Panel.NEARBY)
        })
        nearbyListHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelHost.addView(nearbyListHost)
    }

    private var tunnelCardDir: String = "S"
    private var tunnelBoardExpanded: Boolean? = null
    private var tunnelBoardShowAll: Boolean = false

    private fun formatRoadEventsFreshness(s: RadarSnapshot): String = when (s.roadEventsSyncState) {
        RoadEventsSyncState.CHECKING -> "正在確認即時路況…"
        RoadEventsSyncState.FRESH -> "路況最新 ${s.roadEventsUpdatedClock}"
        RoadEventsSyncState.OFFLINE_CACHED -> "路況離線 · 沿用 ${s.roadEventsUpdatedClock}"
    }

    private fun buildFreewayTunnelBoard(s: RadarSnapshot): View {
        val nearest = if (s.hasLocationFix || s.isSimulating) {
            FreewayTunnelRegistry.findNearestWithin(s.lat, s.lng, 15_000.0)
        } else {
            null
        }
        val isExpanded = tunnelBoardExpanded ?: (nearest != null)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AppleMapTheme.roundedRect(pal.groupBg, dp(14).toFloat(), pal.glassBorder, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                bottomMargin = dp(12)
            }
        }

        // 收合狀態：附近無國道隧道（>15km）且未展開 → 單行精簡入口，點擊展開全部 10 座
        if (!isExpanded) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    tunnelBoardExpanded = true
                    tunnelBoardShowAll = true
                    FreewayTunnelRepository.shared.refreshAsync(force = false) {
                        runOnUiThread { svc?.latestSnapshot?.let { snap -> renderNearbyList(snap) } }
                    }
                    svc?.latestSnapshot?.let { renderNearbyList(it) }
                }
            }
            row.addView(tv("國道隧道即時車道（10 座）", 14f, cText, true), lp(0, WRAP, 1f))
            row.addView(tv("點擊展開 ▾", 12.5f, cBlue, true))
            container.addView(row)
            return container
        }

        // 展開狀態標頭：標題 + 方向切換 + 收合按鈕
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleText = if (nearest != null && !tunnelBoardShowAll) {
            "${nearest.tunnel.freewayName} ${nearest.tunnel.name}"
        } else {
            "國道隧道即時車道（10 座）"
        }
        header.addView(tv(titleText, 14.5f, cBlue, true), lp(0, WRAP, 1f))

        val collapseBtn = tv("收合 ▴", 12f, cSub, true).apply {
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener {
                tunnelBoardExpanded = false
                svc?.latestSnapshot?.let { renderNearbyList(it) }
            }
        }
        header.addView(collapseBtn)
        container.addView(header)

        // 方向切換列
        val dirRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }
        val btnS = tv("南下／東行", 12f, if (tunnelCardDir == "S") "#FFFFFF" else cSub, true).apply {
            background = AppleMapTheme.roundedRect(if (tunnelCardDir == "S") pal.blue else pal.fieldBg, dp(8).toFloat())
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                tunnelCardDir = "S"
                svc?.latestSnapshot?.let { renderNearbyList(it) }
            }
        }
        val btnN = tv("北上／西行", 12f, if (tunnelCardDir == "N") "#FFFFFF" else cSub, true).apply {
            background = AppleMapTheme.roundedRect(if (tunnelCardDir == "N") pal.blue else pal.fieldBg, dp(8).toFloat())
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                tunnelCardDir = "N"
                svc?.latestSnapshot?.let { renderNearbyList(it) }
            }
        }
        dirRow.addView(btnS)
        dirRow.addView(btnN, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(6) })
        if (nearest != null) {
            val toggleAllLabel = if (tunnelBoardShowAll) "僅看最近隧道" else "查看全部 10 座"
            val toggleAllBtn = tv(toggleAllLabel, 11.5f, cBlue, true).apply {
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener {
                    tunnelBoardShowAll = !tunnelBoardShowAll
                    svc?.latestSnapshot?.let { renderNearbyList(it) }
                }
            }
            dirRow.addView(View(this), lp(0, 1, 1f))
            dirRow.addView(toggleAllBtn)
        }
        container.addView(dirRow)

        val roadEvents = svc?.repository?.roadEvents ?: emptyList()
        val tunnelsToShow = if (nearest != null && !tunnelBoardShowAll) {
            listOf(nearest.tunnel)
        } else {
            FreewayTunnelRegistry.ALL_TUNNELS
        }

        tunnelsToShow.forEachIndexed { idx, spec ->
            val advice = FreewayTunnelRepository.shared.getAdvice(
                tunnelId = spec.id,
                direction = tunnelCardDir,
                distanceMeters = 0.0,
                isApproaching = false,
                roadEvents = roadEvents
            ) ?: return@forEachIndexed
            container.addView(buildSingleTunnelItemView(spec, advice, isCompact = tunnelsToShow.size > 1, isLast = idx == tunnelsToShow.lastIndex))
        }

        return container
    }

    private fun buildSingleTunnelItemView(
        spec: FreewayTunnelRegistry.FreewayTunnelSpec,
        advice: HsuehshanAdvice,
        isCompact: Boolean,
        isLast: Boolean
    ): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AppleMapTheme.roundedRect(pal.fieldBg, dp(10).toFloat())
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                if (!isLast) bottomMargin = dp(8)
            }
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lenKmStr = String.format(Locale.TAIWAN, "%.1fkm", spec.lengthMeters / 1000.0)
        head.addView(tv("${spec.freewayName} ${spec.name} ($lenKmStr)", 13f, cText, true), lp(0, WRAP, 1f))
        head.addView(tv(advice.dataSourceLabel, 10.5f, cSub))
        box.addView(head)

        val recText = when {
            advice.hasLaneRecommendation -> "建議走${advice.recommendedLaneName} · ${advice.reason}"
            advice.observationStatus == TunnelObservationStatus.VALID -> advice.reason
            else -> advice.unavailableMessage
        }
        val recColor = when {
            advice.hasLaneRecommendation -> cGreen
            else -> cSub
        }
        box.addView(tv(recText, 12.5f, recColor, advice.hasLaneRecommendation).apply {
            setPadding(0, dp(4), 0, dp(6))
        })

        // 車道速率橫列（支援 2 車道與 3 車道）
        val colsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun laneCell(label: String, speed: Int?, isRec: Boolean, leftGap: Boolean): View {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = AppleMapTheme.roundedRect(if (isRec) pal.green else pal.groupBg, dp(8).toFloat())
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                    if (leftGap) leftMargin = dp(6)
                }
                addView(tv(label, 11f, if (isRec) "#FFFFFF" else cSub))
                addView(tv(speed?.let { "$it km/h" } ?: "--", if (isCompact) 14f else 16f, if (isRec) "#FFFFFF" else cText, true))
            }
        }
        colsRow.addView(laneCell("內側", advice.innerSpeedKmh, advice.recommendedLane == "inner", false))
        if (spec.laneCount >= 3) {
            colsRow.addView(laneCell("中線", advice.middleSpeedKmh, advice.recommendedLane == "middle", true))
        }
        colsRow.addView(laneCell("外側", advice.outerSpeedKmh, advice.recommendedLane == "outer", true))
        box.addView(colsRow)

        if (!isCompact || advice.hasLaneRecommendation) {
            val foot = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) }
            }
            val ruleText = if (spec.prohibitsLaneChange) "隧道內禁止變換車道" else "請依車流安全行駛"
            foot.addView(tv("$ruleText · 更新 ${advice.dataTime}", 11f, cSub), lp(0, WRAP, 1f))
            if (advice.hasLaneRecommendation) {
                val btnVoice = tv("試聽語音", 11.5f, cBlue, true).apply {
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    setOnClickListener {
                        val current = FreewayTunnelRepository.shared.getAdvice(
                            tunnelId = spec.id,
                            direction = advice.direction,
                            distanceMeters = 1200.0,
                            isApproaching = true,
                            roadEvents = svc?.repository?.roadEvents ?: emptyList()
                        )
                        if (current != null && current.hasLaneRecommendation) {
                            svc?.voiceEngine?.announceHsuehshanTunnel(current, force = true)
                        }
                    }
                }
                foot.addView(btnVoice)
            }
            box.addView(foot)
        }

        return box
    }

    private fun renderNearbyList(s: RadarSnapshot) {
        val host = nearbyListHost ?: return
        nearbyFreshTv?.text = "${formatRoadEventsFreshness(s)} · 測速題庫 ${svc?.repository?.lastCameraSyncDateStr ?: "--"}"
        host.removeAllViews()

        // 國道多隧道即時車道看板（附近無隧道自動收合，點開顯示全部 10 座）
        host.addView(buildFreewayTunnelBoard(s))

        val events = if (nearbyFilter == 2) emptyList() else s.nearbyEvents.filter {
            nearbyFilter == 0 || it.event.severity == EventSeverity.CLOSURE || it.event.severity == EventSeverity.CONSTRUCTION
        }.sortedBy { it.distanceMeters }.take(15)
        val cams = if (nearbyFilter == 1) emptyList() else s.nearbyCameras.take(12)

        if (events.isEmpty() && cams.isEmpty()) {
            host.addView(tv("附近沒有施工、封閉或測速照相 👍", 14f, cSub).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(24), 0, dp(24))
            }, lp(MATCH, WRAP))
            return
        }
        events.forEach { host.addView(eventRow(it)) }
        cams.forEach { host.addView(cameraRow(it)) }
    }

    // ---- 路線 ----
    private fun buildReportPanel() {
        panelHost.addView(sectionTitle("回報目前位置", "下次經過會自動提醒你。資料只存在這支手機。"))

        val note = EditText(this).apply {
            hint = "補充說明（可不填）例如：外側車道封閉"
            setHintTextColor(color("#64748B"))
            setTextColor(color(cText))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = rounded(cField, 12)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setSingleLine()
            setText(reportDraft)
        }
        panelHost.addView(note, lp(MATCH, WRAP).apply { bottomMargin = dp(12) })

        panelHost.addView(tv("⛔  這裡封路／施工", 16f, "#FFFFFF", true).apply {
            gravity = Gravity.CENTER
            background = rounded(cRed, 14)
            setOnClickListener {
                val s = svc ?: return@setOnClickListener
                if (!s.latestSnapshot.hasLocationFix || s.isSimulating) {
                    Toast.makeText(this@MainActivity, "取得目前定位後才能回報", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val desc = note.text.toString().ifBlank { "道路封閉或施工" }
                s.repository.addCustomRoadEvent("我回報的路段", desc, true, s.currentLat, s.currentLng)
                s.recomputeRadarState()
                Toast.makeText(this@MainActivity, "已記下這裡的封路／施工", Toast.LENGTH_SHORT).show()
                reportDraft = ""
                openPanel(Panel.NONE)
            }
        }, lp(MATCH, dp(60)).apply { bottomMargin = dp(14) })

        panelHost.addView(tv("這裡有測速照相，速限：", 13f, cSub, true).apply { setPadding(0, 0, 0, dp(8)) })
        val limits = listOf(40, 50, 60, 70, 80, 90, 100, 110)
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        limits.chunked(4).forEach { rowVals ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(8)) }
            rowVals.forEachIndexed { i, v ->
                val on = v == reportLimit
                r.addView(tv("$v", 16f, if (on) "#111111" else cText, true).apply {
                    gravity = Gravity.CENTER
                    background = if (on) rounded("#FFFFFF", 12, "#E5383B", 3) else rounded(cField, 12)
                    isSelected = on
                    setOnClickListener {
                        reportLimit = v
                        reportDraft = note.text.toString()
                        openPanel(Panel.NONE)
                        openPanel(Panel.REPORT)
                    }
                }, lp(0, dp(48), 1f).apply { if (i > 0) leftMargin = dp(8) })
            }
            grid.addView(r, lp(MATCH, WRAP))
        }
        panelHost.addView(grid, lp(MATCH, WRAP))

        panelHost.addView(tv("📸  新增測速點（速限 $reportLimit）", 16f, "#FFFFFF", true).apply {
            gravity = Gravity.CENTER
            background = rounded(cBlue, 14)
            setOnClickListener {
                val s = svc ?: return@setOnClickListener
                if (!s.latestSnapshot.hasLocationFix || s.isSimulating) {
                    Toast.makeText(this@MainActivity, "取得目前定位後才能回報", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                s.repository.addCustomSpeedCamera(note.text.toString().ifBlank { "我回報的測速點" }, reportLimit, s.currentLat, s.currentLng)
                s.recomputeRadarState()
                Toast.makeText(this@MainActivity, "已新增測速點（速限 $reportLimit）", Toast.LENGTH_SHORT).show()
                reportDraft = ""
                openPanel(Panel.NONE)
            }
        }, lp(MATCH, dp(56)).apply { topMargin = dp(4) })

        val mine = (svc?.repository?.customRoadEvents?.size ?: 0) + (svc?.repository?.customCameras?.size ?: 0)
        panelHost.addView(tv("已回報 $mine 筆", 12f, cSub).apply { setPadding(0, dp(10), 0, 0); gravity = Gravity.CENTER }, lp(MATCH, WRAP))
    }

    // ---- 設定 ----
    private fun settingsGroup(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = AppleMapTheme.roundedRect(pal.groupBg, dp(14).toFloat(), pal.glassBorder, 1)
        setPadding(dp(14), dp(4), dp(14), dp(4))
    }

    private fun switchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv(title, 14.5f, cText, true))
        col.addView(tv(sub, 12f, cSub))
        row.addView(col, lp(0, WRAP, 1f))
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked))
        val trackColors = android.content.res.ColorStateList(states, intArrayOf(pal.green, pal.fieldBg))
        val thumbColors = android.content.res.ColorStateList(states, intArrayOf(Color.WHITE, Color.WHITE))
        row.addView(Switch(this).apply {
            isChecked = checked
            trackTintList = trackColors
            thumbTintList = thumbColors
            setOnCheckedChangeListener { _, c -> onChange(c) }
        })
        return row
    }

    private fun labeledChips(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(10), 0, 0) }
        col.addView(tv(title, 14.5f, cText, true).apply { setPadding(0, 0, 0, dp(8)) })
        col.addView(chipRow(labels, selected, onPick))
        return col
    }

    private fun actionRow(title: String, sub: String, onClick: (TextView) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        val t = tv(title, 14.5f, cBlue, true)
        row.addView(t)
        row.addView(tv(sub, 12f, cSub))
        row.setOnClickListener { onClick(t) }
        return row
    }

    private fun divider() = View(this).apply { setBackgroundColor(pal.separator) }

    private fun buildSettingsPanel() {
        val s = svc
        val repo = s?.repository
        panelHost.addView(sectionTitle("設定"))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            panelHost.addView(actionRow("開啟行車通知", "在系統設定允許顯示行車服務狀態") {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            })
        }
        panelHost.addView(actionRow("結束 App", "停止行車助手服務") { confirmExitApp() })

        // ---- ☁️ 雲端圖資自動同步 ----
        val gCloud = settingsGroup()
        gCloud.addView(sectionTitle("圖資與更新"))
        val cams = repo?.cameras ?: emptyList()
        val evs = repo?.roadEvents ?: emptyList()
        val intervalCnt = cams.count { it.type == CameraType.INTERVAL }
        val hotspotCnt = cams.count { it.type == CameraType.HOTSPOT }
        val techCnt = cams.count { it.type == CameraType.TECH }
        val closureCnt = evs.count { !it.isCleared && it.severity == EventSeverity.CLOSURE }
        val constrCnt = evs.count { !it.isCleared && it.severity == EventSeverity.CONSTRUCTION }

        val verHeader = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        verHeader.addView(tv("☁️ 圖資版本 v${repo?.dataVersionStr ?: "2026.10.19"}", 15f, "#38BDF8", true))
        verHeader.addView(tv("通道：${repo?.lastSyncChannelStr ?: "內建題庫"}・更新：${repo?.lastCameraSyncDateStr ?: "--"}", 12f, cSub).apply {
            setPadding(0, dp(2), 0, dp(6))
        })
        verHeader.addView(tv("路況來源時間：${repo?.lastSyncTimeStr ?: "未知"}", 12f, cSub))
        verHeader.addView(tv("📸 測速 ${cams.size} 處（區間 $intervalCnt・經常出沒 $hotspotCnt・科技執法 $techCnt）", 12.5f, cText))
        verHeader.addView(tv("🚧 路況 ${evs.size} 筆（⛔ 封閉 $closureCnt・🚧 施工 $constrCnt）", 12.5f, cText).apply {
            setPadding(0, dp(2), 0, dp(4))
        })
        verHeader.addView(tv("🗺️ 測速接近路段資料 © OpenStreetMap 貢獻者，依 ODbL 授權（https://opendatacommons.org/licenses/odbl/1-0/）", 11.5f, cSub).apply {
            setPadding(0, 0, 0, dp(10))
        })

        gCloud.addView(actionRow("同步圖資", "測速與即時路況") { syncRoadData() })
        gCloud.addView(divider(), lp(MATCH, 1))
        gCloud.addView(actionRow(
            "檢查軟體更新（v${updateManager.currentVersionName}）",
            "從 GitHub 檢查新版 APK"
        ) {
            updateManager.checkForAppUpdate(this, manualCheck = true)
        })
        gCloud.addView(divider(), lp(MATCH, 1))

        gCloud.addView(actionRow("圖資來源", repo?.githubRepoSlug.orEmpty()) { showGitHubRepoDialog() })
        panelHost.addView(gCloud, lp(MATCH, WRAP).apply { bottomMargin = dp(12) })

        val g1 = settingsGroup()
        g1.addView(sectionTitle("語音與警示"))
        val voiceModes = listOf(VoiceAlertMode.CONCISE, VoiceAlertMode.FULL, VoiceAlertMode.BEEP_ONLY)
        val currentVoiceMode = s?.voiceEngine?.voiceAlertMode ?: VoiceAlertMode.CONCISE
        g1.addView(labeledChips(
            "語音提醒模式",
            listOf("精簡", "完整", "僅提示音"),
            voiceModes.indexOf(currentVoiceMode).coerceAtLeast(0)
        ) { i ->
            svc?.voiceEngine?.voiceAlertMode = voiceModes[i]
            openPanel(Panel.NONE); openPanel(Panel.SETTINGS)
        })
        g1.addView(divider(), lp(MATCH, 1))
        val tol = s?.voiceEngine?.overspeedToleranceKmh ?: 10
        g1.addView(labeledChips("超速提醒寬限", listOf("不寬限", "+5", "+10"), listOf(0, 5, 10).indexOf(tol).coerceAtLeast(0)) { i ->
            svc?.voiceEngine?.overspeedToleranceKmh = listOf(0, 5, 10)[i]
            openPanel(Panel.NONE); openPanel(Panel.SETTINGS)
        })
        g1.addView(divider(), lp(MATCH, 1))
        val callModes = listOf(InCallAlertMode.MUTE_VISUAL, InCallAlertMode.DUCKING, InCallAlertMode.NORMAL)
        val currentCallMode = s?.voiceEngine?.inCallAlertMode ?: InCallAlertMode.MUTE_VISUAL
        g1.addView(labeledChips(
            "通話中語音策略",
            listOf("靜音閃爍", "壓低音量", "正常播報"),
            callModes.indexOf(currentCallMode).coerceAtLeast(0)
        ) { i ->
            svc?.voiceEngine?.inCallAlertMode = callModes[i]
            openPanel(Panel.NONE); openPanel(Panel.SETTINGS)
        })
        g1.addView(divider(), lp(MATCH, 1))
        g1.addView(switchRow("只提醒前方同方向", "過濾對向車道與後方的施工、測速", s?.forwardConeOnly ?: true) {
            svc?.forwardConeOnly = it; svc?.recomputeRadarState()
        })
        g1.addView(divider(), lp(MATCH, 1))
        g1.addView(switchRow("提醒經常出沒點", "提醒警方經常架設移動式測速、雷射槍之取締熱點", s?.voiceEngine?.isHotspotAlertEnabled ?: true) {
            svc?.voiceEngine?.isHotspotAlertEnabled = it
            svc?.recomputeRadarState()
        })
        g1.addView(divider(), lp(MATCH, 1))
        g1.addView(switchRow("通過測速後「叮咚」", "提醒你已經通過測速點", s?.voiceEngine?.isPassChimeEnabled ?: true) {
            svc?.voiceEngine?.isPassChimeEnabled = it
        })
        g1.addView(divider(), lp(MATCH, 1))
        g1.addView(switchRow("懸浮窗支援貼邊收折", "推至螢幕左/右邊界自動收折隱藏，測速與危險時自動彈出", s?.isEdgeDockingEnabled ?: true) {
            svc?.isEdgeDockingEnabled = it
        })
        g1.addView(divider(), lp(MATCH, 1))
        g1.addView(switchRow("雪隧進洞前車道建議", "進入雪山隧道前 2.5km 語音提醒走內側或外側行車順暢", s?.voiceEngine?.isTunnelLaneAlertEnabled ?: true) {
            svc?.voiceEngine?.isTunnelLaneAlertEnabled = it
        })
        g1.addView(divider(), lp(MATCH, 1))
        val btPrefs = tw.roadguard.aegis.service.BluetoothAutoStartPrefs(this)
        g1.addView(switchRow("車用藍牙自動啟停", "連線指定車機自動啟動，斷線 2 分鐘自動停止省電", btPrefs.isEnabled) {
            btPrefs.isEnabled = it
            if (it && btPrefs.targetAddress.isNullOrBlank()) {
                showBluetoothDevicePickerDialog()
            }
        })
        g1.addView(divider(), lp(MATCH, 1))
        g1.addView(actionRow(
            "指定車用藍牙裝置",
            btPrefs.targetName?.let { "已指定：$it" } ?: "尚未指定（點擊選擇已配對車機）"
        ) {
            showBluetoothDevicePickerDialog()
        })
        panelHost.addView(g1, lp(MATCH, WRAP).apply { bottomMargin = dp(12) })

        val g2 = settingsGroup()
        g2.addView(sectionTitle("顯示與操作"))
        g2.addView(labeledChips("地圖顏色", listOf("自動", "白天", "夜間"), mapModePref) { i ->
            mapModePref = i; applyMapMode()
            openPanel(Panel.NONE); openPanel(Panel.SETTINGS)
        })
        g2.addView(divider(), lp(MATCH, 1))
        g2.addView(switchRow("HUD 抬頭顯示（鏡像）", "手機平放在儀表板，畫面反射到擋風玻璃", hudMirrored) {
            hudMirrored = it; root.scaleX = if (it) -1f else 1f
        })
        panelHost.addView(g2, lp(MATCH, WRAP).apply { bottomMargin = dp(12) })

        val g3 = settingsGroup()
        g3.addView(actionRow("測試語音", "聽聽提醒的聲音，會暫時壓低音樂音量") {
            svc?.voiceEngine?.speakNow("前方 600 公尺測速照相，速限 60 公里。前方 1.2 公里外側車道封閉施工。", urgentTone = true)
        })
        g3.addView(divider(), lp(MATCH, 1))
        g3.addView(actionRow(
            if (s?.isSimulating == true) "🛣️ 切換／停止模擬試駕" else "🛣️ 模擬試駕（8 條實境路線）",
            "選擇台中環中路、五楊高架、西濱區間、北宜、雪隧、國道警察駐點或連續兩支測速實測"
        ) {
            showSimulationPickerDialog()
        })
        panelHost.addView(g3, lp(MATCH, WRAP).apply { bottomMargin = dp(12) })

        panelHost.addView(tv(
            "資料來源：內政部警政署、警察廣播電臺及內政部國土測繪中心。測速接近路段資料 © OpenStreetMap 貢獻者，依 ODbL 授權。請依現場標誌及交通規則駕駛。", 12f, cSub
        ))
    }

    private fun buildTracePanel() {
        val g3 = settingsGroup()
        g3.addView(sectionTitle("行車軌跡", "紀錄只保存在這部手機"))
        g3.addView(switchRow(
            "記錄行車軌跡（除錯用）",
            "開啟時每秒寫入一列 CSV 至本機私有目錄（不上傳雲端），供實車彎道調校",
            svc?.tripTraceRecorder?.isEnabled ?: false
        ) {
            svc?.tripTraceRecorder?.isEnabled = it
        })
        g3.addView(divider(), lp(MATCH, 1))
        g3.addView(actionRow("刪除最近一次軌跡", "刪除此裝置保存的行車紀錄") {
            val recorder = svc?.tripTraceRecorder ?: return@actionRow
            AlertDialog.Builder(this)
                .setMessage("要刪除最近一次行車軌跡嗎？")
                .setNegativeButton("取消", null)
                .setPositiveButton("刪除") { _, _ ->
                    val message = if (recorder.deleteLatestTrace()) "已刪除最近一次軌跡" else "無法刪除軌跡"
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
                .show()
        })
        g3.addView(actionRow(
            "分享最近一次軌跡",
            "匯出本機記錄的 latest_trip_trace.csv 供重播測試分析"
        ) {
            svc?.tripTraceRecorder?.shareLatestTrace(this)
        })
        panelHost.addView(g3, lp(MATCH, WRAP))
        if (svc?.tripTraceRecorder?.hasRecordedTrace() != true) panelHost.addView(tv("目前沒有可分享的軌跡", 13f, cSub))
    }

    private fun syncRoadData() {
        val s = svc ?: return
        if (syncingRoadData) return
        syncingRoadData = true
        Toast.makeText(this, "正在同步圖資…", Toast.LENGTH_SHORT).show()
        Thread {
            val message = runCatching { s.repository.syncAllCloudData(forceCameras = true).second }
                .getOrElse { "圖資同步失敗，請再試一次" }
            runOnUiThread {
                syncingRoadData = false
                if (isDestroyed) return@runOnUiThread
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                s.recomputeRadarState()
                if (panel != Panel.NONE) {
                    val current = panel
                    openPanel(Panel.NONE)
                    openPanel(current)
                }
            }
        }.start()
    }

    private fun showGitHubRepoDialog() {
        val repo = svc?.repository ?: return
        val input = EditText(this).apply {
            hint = "例如：yourname/tw-roadguard-aegis（留空則直連政府API）"
            setText(repo.githubRepoSlug)
            setSingleLine()
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("綁定 GitHub Actions 雲端圖資庫")
            .setMessage("將專案推送至 GitHub 後，GitHub Actions 每 6 小時會自動執行爬蟲更新 cloud_data/。\n填入「帳號/倉庫名」即可透過全球 CDN 極速拉取圖資（留空則直接連內政部警政署與警廣 API）。")
            .setView(input)
            .setPositiveButton("儲存並同步") { _, _ ->
                repo.githubRepoSlug = input.text.toString().trim()
                syncRoadData()
            }
            .setNeutralButton("改回政府API直連") { _, _ ->
                repo.githubRepoSlug = ""
                openPanel(Panel.NONE)
                openPanel(Panel.SETTINGS)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSimulationPickerDialog() {
        val sv = svc ?: run {
            pendingSimulation = true
            bindRadarService()
            return
        }
        val routes = arrayOf(
            "路線 1：台中環中路 / 台74（封閉施工 + 固定測速 60）",
            "路線 2：國道1號五楊高架南下（緩撞車施工 + 測速 100）",
            "路線 3：台61線西濱快速（區間測速 80 + 單線管制）",
            "路線 4：北宜公路 33K（經常出沒移動測速 40 + 施工）",
            "路線 5：國道5號雪山隧道南下（進洞建議 ➔ 科技執法）",
            "路線 6：國道5號雪山隧道北上（進洞建議 ➔ 科技執法）",
            "路線 7：國道1號后里避車彎（警察駐點雷射槍警戒 110）",
            "路線 8：國道1號南下連續兩支（固定測速 110 ➔ 700m 後警察駐點 110）"
        )
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("🛣️ 選擇實境模擬試駕路線")
            .setItems(routes) { _, which ->
                sv.startDemoSimulation(which)
                if (panel != Panel.NONE) openPanel(Panel.NONE)
            }
            .setNegativeButton("取消", null)
        if (sv.isSimulating) {
            builder.setNeutralButton("停止模擬試駕") { _, _ ->
                sv.stopDemoSimulation()
                if (panel != Panel.NONE) openPanel(Panel.NONE)
            }
        }
        builder.show()
    }

    private fun render(s: RadarSnapshot) {
        // 時速表與方位角（僅在行車狀態且超速時才亮紅圈警示）
        speedTv.text = s.displayedSpeedKmh?.toString() ?: "—"
        val modeTag = if (headingUp) " · 車頭朝上" else ""
        compassTv.text = if (s.isDeadReckoning) "隧道推估" else "${s.bearingLabel} ${s.displayBearingDeg.roundToInt()}°$modeTag"
        compassTv.setTextColor(if (headingUp) pal.blue else pal.textSecondary)
        val activeDriving = s.isDrivingActive || s.isSimulating
        val parkedControls = if (activeDriving) View.GONE else View.VISIBLE
        simulationButton.visibility = parkedControls
        parkedNavigation.visibility = parkedControls
        fabNight.visibility = parkedControls
        if (activeDriving && panel != Panel.NONE) openPanel(Panel.NONE)
        if (s.isOverspeed && activeDriving) {
            speedTv.setTextColor(Color.WHITE)
            speedUnitTv.setTextColor(Color.parseColor("#E6FFFFFF"))
            speedCircleBg.setColor(pal.overspeedCardBg)
            speedCircleBg.setStroke(dp(2), Color.parseColor("#80FFFFFF"))
        } else if (s.inIntervalZone) {
            speedTv.setTextColor(pal.textPrimary)
            speedUnitTv.setTextColor(pal.textSecondary)
            speedCircleBg.setColor(pal.glassSurface)
            speedCircleBg.setStroke(dp(3), pal.purple)
        } else {
            speedTv.setTextColor(pal.textPrimary)
            speedUnitTv.setTextColor(pal.textSecondary)
            speedCircleBg.setColor(pal.glassSurface)
            speedCircleBg.setStroke(if (activeDriving) dp(2) else 1, if (activeDriving) pal.blue else pal.glassBorder)
        }
        val activeLimit = s.alertCameras.firstOrNull()?.speedLimit ?: s.nearestCamera?.camera?.speedLimit
            ?: if (s.inIntervalZone && s.intervalSpeedLimit > 0) s.intervalSpeedLimit else s.osmRoadSpeedLimitKmh
        limitBadge.visibility = if (activeLimit != null) View.VISIBLE else View.GONE
        activeLimit?.let { limitBadge.text = "$it" }

        simPill.visibility = if (s.isSimulating) View.VISIBLE else View.GONE

        if (s.isSimulating) {
            startDrivingBtn.text = "結束試駕"
            startDrivingBtn.setTextColor(pal.textPrimary)
            startDrivingBtn.background = AppleMapTheme.roundedRect(pal.fieldBg, dp(14).toFloat(), pal.glassBorder, 1)
            startDrivingBtn.setOnClickListener {
                svc?.stopDemoSimulation()
                svc?.stopDrivingMode()
            }
        } else if (s.isDrivingActive) {
            startDrivingBtn.text = "結束行車"
            startDrivingBtn.setTextColor(pal.textPrimary)
            startDrivingBtn.background = AppleMapTheme.roundedRect(pal.fieldBg, dp(14).toFloat(), pal.glassBorder, 1)
            startDrivingBtn.setOnClickListener { startDriving() }
        } else {
            startDrivingBtn.text = "開始行車"
            startDrivingBtn.setTextColor(Color.WHITE)
            startDrivingBtn.background = AppleMapTheme.roundedRect(pal.blue, dp(14).toFloat())
            startDrivingBtn.setOnClickListener { startDriving() }
        }

        renderAlert(s)

        val now = System.currentTimeMillis()
        if (now - lastMapPush > 140) { lastMapPush = now; pushMap(s) }
        if (panel == Panel.NEARBY && now - lastListBuild > 2500) { lastListBuild = now; renderNearbyList(s) }
    }

    private fun setAlertProgress(fraction: Float, hexColor: String) {
        alertProgressTrack.visibility = View.VISIBLE
        alertProgressFillBg.setColor(color(hexColor))
        val lpFill = alertProgressFill.layoutParams as LinearLayout.LayoutParams
        val targetWeight = fraction.coerceIn(0.05f, 1.0f)
        if (lpFill.weight != targetWeight) {
            lpFill.weight = targetWeight
            alertProgressFill.layoutParams = lpFill
        }
    }

    private fun renderAlert(s: RadarSnapshot) {
        // 未開始行車且非模擬/非導航中：預設不顯示警告，保持安靜待命
        if (!s.isDrivingActive && !s.isSimulating) {
            alertCard.visibility = View.GONE
            alertDrBadge.visibility = View.GONE
            alertProgressTrack.visibility = View.GONE
            idleChip.visibility = View.VISIBLE
            val locPrefix = if (hasLocationPermission()) "待機" else "尚未開啟定位"
            idleChip.text = "$locPrefix · ${formatRoadEventsFreshness(s)}"
            return
        }

        val tunnel = s.tunnelLaneAdvice
        if (tunnel != null && tunnel.isApproachingEntrance) {
            idleChip.visibility = View.GONE
            alertCard.visibility = View.VISIBLE
            alertDrBadge.visibility = View.GONE
            alertCardBg.setColor(pal.glassSurface)
            alertCardBg.setStroke(dp(1), pal.blue)
            alertIcon.visibility = View.GONE
            alertIconVector.visibility = View.VISIBLE
            alertIconVector.setImageResource(tw.roadguard.aegis.R.drawable.ic_apple_tunnel)
            alertIconVector.setColorFilter(Color.WHITE)
            alertIconVector.background = AppleMapTheme.roundedRect(pal.blue, dp(14).toFloat())
            alertDist.text = fmtDist(tunnel.distanceToEntranceMeters)
            alertDist.setTextColor(pal.textPrimary)
            val tunnelShort = if (tunnel.tunnelId == "hsuehshan") "雪隧" else tunnel.tunnelName
            alertType.text = if (tunnel.hasLaneRecommendation) {
                "即將進$tunnelShort · 建議走${tunnel.recommendedLaneName}"
            } else {
                "$tunnelShort · ${tunnel.unavailableMessage}"
            }
            alertType.setTextColor(pal.blue)
            val innerSpd = tunnel.innerSpeedKmh?.let { "${it}km/h" } ?: "--"
            val middleSpd = tunnel.middleSpeedKmh?.let { "${it}km/h" } ?: "--"
            val outerSpd = tunnel.outerSpeedKmh?.let { "${it}km/h" } ?: "--"
            alertTitle.text = "${tunnel.directionLabel}：${tunnel.reason}"
            alertTitle.setTextColor(pal.textPrimary)
            val travel = tunnel.tunnelTravelMin?.let { " ｜ 預估 %.1f 分鐘".format(it) }.orEmpty()
            val lanesLine = if (tunnel.laneCount >= 3) {
                "內側 $innerSpd ｜ 中線 $middleSpd ｜ 外側 $outerSpd$travel"
            } else {
                "內側 $innerSpd ｜ 外側 $outerSpd$travel"
            }
            val ruleNote = if (tunnel.prohibitsLaneChange) "。隧道內禁止變換車道。" else "。"
            alertDesc.text = "$lanesLine$ruleNote"
            alertDesc.setTextColor(pal.textSecondary)
            if (!tunnel.alertEvent.isNullOrBlank()) {
                alertSecondary.visibility = View.VISIBLE
                alertSecondary.text = "隧道路況通報：${tunnel.alertEvent}"
                alertSecondary.setTextColor(pal.amber)
            } else {
                alertSecondary.visibility = View.GONE
            }
            setAlertProgress(((2500.0 - tunnel.distanceToEntranceMeters) / 2180.0).toFloat(), cBlue)
            alertCard.setOnClickListener {
                tunnelCardDir = tunnel.direction
                tunnelBoardExpanded = true
                openPanel(Panel.NEARBY)
            }
            return
        }

        val cam = s.nearestCamera
        val ev = s.nearestRoadEvent

        // 優先順序：封閉 > 超速中的測速 > 距離較近者
        val showEvent = when {
            ev == null -> false
            cam == null -> true
            ev.event.severity == EventSeverity.CLOSURE -> true
            s.isOverspeed -> false
            else -> ev.distanceMeters < cam.distanceMeters
        }

        if (cam == null && ev == null) {
            if (s.inIntervalZone) {
                idleChip.visibility = View.GONE
                alertCard.visibility = View.VISIBLE
                val zoneColor = if (s.isOverspeed) cRed else cPurple
                alertCardBg.setColor(if (s.isOverspeed) pal.overspeedCardBg else pal.glassSurface)
                alertCardBg.setStroke(dp(1), color(zoneColor))
                alertIcon.visibility = View.GONE
                alertIconVector.visibility = View.VISIBLE
                alertIconVector.setImageResource(tw.roadguard.aegis.R.drawable.ic_apple_interval)
                alertIconVector.setColorFilter(Color.WHITE)
                alertIconVector.background = AppleMapTheme.roundedRect(pal.purple, dp(14).toFloat())
                alertDist.text = "${s.intervalRemainingSec} 秒"
                alertDist.setTextColor(if (s.isOverspeed) Color.WHITE else pal.textPrimary)
                alertType.text = if (s.isDeadReckoning) "隧道推估安全倒數" else "區間測速監控中"
                alertType.setTextColor(if (s.isOverspeed) Color.WHITE else color(zoneColor))
                alertDrBadge.visibility = if (s.isDeadReckoning) View.VISIBLE else View.GONE
                val limitSuffix = if (s.intervalSpeedLimit > 0) "（速限 ${s.intervalSpeedLimit}）" else ""
                alertTitle.text = "區間平均 ${s.intervalAvgSpeedKmh} km/h$limitSuffix"
                alertTitle.setTextColor(if (s.isOverspeed) Color.WHITE else pal.textPrimary)
                alertDesc.text = if (s.isDeadReckoning) {
                    "隧道 GPS 盲區中，依最後車速持續推估里程"
                } else {
                    "請維持穩定車速通過區間終點"
                }
                alertDesc.setTextColor(if (s.isOverspeed) Color.parseColor("#E6FFFFFF") else pal.textSecondary)
                alertSecondary.visibility = View.GONE
                setAlertProgress(s.intervalProgressFraction, zoneColor)
                return
            }

            alertCard.visibility = View.GONE
            alertDrBadge.visibility = View.GONE
            alertProgressTrack.visibility = View.GONE
            idleChip.visibility = View.VISIBLE
            idleChip.text = when {
                s.isSimulating -> "模擬行車中"
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED -> "概略定位 · ${formatRoadEventsFreshness(s)}"
                !s.hasLocationFix -> "定位中 · ${formatRoadEventsFreshness(s)}"
                else -> "警示監測中 · ${formatRoadEventsFreshness(s)}"
            }
            return
        }
        idleChip.visibility = View.GONE
        alertCard.visibility = View.VISIBLE

        if (showEvent && ev != null) {
            val e = ev.event
            val c = sevColor(e.severity)
            alertDrBadge.visibility = View.GONE
            alertCardBg.setColor(pal.glassSurface)
            alertCardBg.setStroke(dp(1), color(c))
            alertIcon.visibility = View.GONE
            alertIconVector.visibility = View.VISIBLE
            alertIconVector.setImageResource(sevIconRes(e.severity))
            alertIconVector.setColorFilter(Color.WHITE)
            alertIconVector.background = AppleMapTheme.roundedRect(color(c), dp(14).toFloat())
            alertDist.text = fmtDist(ev.distanceMeters)
            alertDist.setTextColor(pal.textPrimary)
            alertType.text = sevLabel(e.severity)
            alertType.setTextColor(color(c))
            alertTitle.text = "${e.roadName} ${e.direction}".trim()
            alertTitle.setTextColor(pal.textPrimary)
            alertDesc.text = e.rawComment
            alertDesc.setTextColor(pal.textSecondary)
            alertCard.setOnClickListener { showEventDialog(e) }
            if (cam != null) {
                alertSecondary.visibility = View.VISIBLE
                alertSecondary.text = "接著：${fmtDist(cam.distanceMeters)} ${cam.camera.type.label}・速限 ${cam.camera.speedLimit}"
                alertSecondary.setTextColor(pal.textSecondary)
            } else alertSecondary.visibility = View.GONE
            if (ev.distanceMeters <= 1500.0) {
                setAlertProgress(((1500.0 - ev.distanceMeters) / 1500.0).toFloat(), c)
            } else {
                alertProgressTrack.visibility = View.GONE
            }
        } else if (cam != null) {
            val firstGroup = s.alertCameras.firstOrNull()
            val secondGroup = s.alertCameras.getOrNull(1)
            val c = cam.camera
            val primaryLimit = firstGroup?.speedLimit ?: c.speedLimit
            val primaryLabel = firstGroup?.typeLabel ?: if (c.type == CameraType.HOTSPOT) "警察駐點" else c.type.label
            val isHotspot = c.type == CameraType.HOTSPOT
            val hot = when {
                s.isOverspeed -> cRed
                isHotspot -> cAmber
                else -> cBlue
            }
            alertDrBadge.visibility = if (s.isDeadReckoning) View.VISIBLE else View.GONE
            alertCardBg.setColor(if (s.isOverspeed) pal.overspeedCardBg else pal.glassSurface)
            alertCardBg.setStroke(dp(1), if (s.isOverspeed) Color.parseColor("#80FFFFFF") else color(hot))
            alertIconVector.visibility = View.GONE
            alertIcon.visibility = View.VISIBLE
            alertIcon.text = "$primaryLimit"
            alertIcon.setTextColor(if (isHotspot) Color.parseColor("#9A3412") else Color.parseColor("#1C1C1E"))
            val iconBorder = if (isHotspot) cAmber else cRed
            val iconBg = if (isHotspot) "#FFF7ED" else "#FFFFFF"
            alertIcon.background = AppleMapTheme.oval(color(iconBg), color(iconBorder), dp(4))
            alertDist.text = fmtDist(cam.distanceMeters)
            alertDist.setTextColor(if (s.isOverspeed) Color.WHITE else pal.textPrimary)
            alertType.text = if (s.isOverspeed) "超速・請減速" else primaryLabel
            alertType.setTextColor(if (s.isOverspeed) Color.WHITE else color(hot))
            alertTitle.text = if (s.inIntervalZone) "區間平均 ${s.intervalAvgSpeedKmh} km/h" else "速限 $primaryLimit 公里"
            alertTitle.setTextColor(if (s.isOverspeed) Color.WHITE else pal.textPrimary)
            alertDesc.text = "${c.city}${c.region} ${c.address}"
            alertDesc.setTextColor(if (s.isOverspeed) Color.parseColor("#E6FFFFFF") else pal.textSecondary)
            alertCard.setOnClickListener {
                if (mapReady) webView.evaluateJavascript("window.focusPoint(${c.lat},${c.lng});", null)
            }
            if (secondGroup != null) {
                val secDist = secondGroup.distanceMeters.roundToInt().coerceAtLeast(0)
                alertSecondary.visibility = View.VISIBLE
                alertSecondary.text = "接著 · ${secondGroup.typeLabel} ${secDist}m · 限 ${secondGroup.speedLimit}"
                alertSecondary.setTextColor(
                    if (s.isOverspeed) Color.WHITE
                    else if (secondGroup.speedLimit < primaryLimit) pal.amber
                    else pal.textSecondary
                )
            } else if (ev != null) {
                alertSecondary.visibility = View.VISIBLE
                alertSecondary.text = "接著 · ${fmtDist(ev.distanceMeters)} ${sevLabel(ev.event.severity)} · ${ev.event.roadName}"
                alertSecondary.setTextColor(if (s.isOverspeed) Color.WHITE else pal.textSecondary)
            } else alertSecondary.visibility = View.GONE
            if (s.inIntervalZone) {
                setAlertProgress(s.intervalProgressFraction, if (s.isOverspeed) "#FFFFFF" else cPurple)
            } else {
                val farDist = CameraAlertPolicy.thresholds(c, s.speedKmh.coerceAtLeast(60)).farMeters.coerceAtLeast(300.0)
                val camProgress = (1.0 - (cam.distanceMeters / farDist)).toFloat()
                setAlertProgress(camProgress, if (s.isOverspeed) "#FFFFFF" else if (isHotspot) cAmber else cBlue)
            }
        }
    }

    private fun pushMap(s: RadarSnapshot, force: Boolean = false) {
        if (!mapReady) return
        try {
            val hotCam = s.nearestCamera?.camera?.id
            val hotEv = s.nearestRoadEvent?.event?.uid
            val camerasSource = if (s.mapVisibleCameras.isNotEmpty()) s.mapVisibleCameras else s.nearbyCameras.map { it.camera }
            val eventsSource = if (s.mapVisibleEvents.isNotEmpty()) s.mapVisibleEvents else s.nearbyEvents.map { it.event }
            val sig = String.format(
                Locale.US,
                "%.5f,%.5f,%d,%d,%s,%s,%d,%d",
                s.lat,
                s.lng,
                s.displayBearingDeg.roundToInt(),
                s.speedKmh,
                hotCam ?: "",
                hotEv ?: "",
                camerasSource.size,
                eventsSource.size
            )
            if (!force && sig == lastMapSignature) return
            lastMapSignature = sig

            val cams = JSONArray()
            camerasSource.forEach { c ->
                val hot = c.id == hotCam
                cams.put(JSONObject().apply {
                    put("id", c.id); put("lat", c.lat); put("lng", c.lng); put("limit", c.speedLimit)
                    put("type", c.type.label); put("address", c.address); put("direct", c.directText)
                    put("interval", c.type == CameraType.INTERVAL)
                    put("hotspot", c.type == CameraType.HOTSPOT)
                    put("hot", hot); put("sig", "${c.speedLimit}-$hot-${c.type.name}")
                })
            }
            val evs = JSONArray()
            eventsSource.forEach { e ->
                val hot = e.uid == hotEv
                evs.put(JSONObject().apply {
                    put("id", e.uid); put("lat", e.lat); put("lng", e.lng); put("severity", e.severity.name)
                    put("label", sevLabel(e.severity)); put("road", e.roadName); put("comment", e.rawComment.take(90))
                    put("schedule", e.scheduleNote); put("hot", hot); put("sig", "${e.severity}-$hot")
                })
            }
            val p = JSONObject().apply {
                put("lat", s.lat); put("lng", s.lng); put("bearing", s.displayBearingDeg.toDouble()); put("speed", s.speedKmh)
                put("cameras", cams); put("events", evs)
            }
            webView.evaluateJavascript("window.updateRadarMap($p);", null)
        } catch (_: Exception) {
        }
    }

    // =====================================================================
    // 動作
    // =====================================================================
    private fun updateMapControlInset() {
        if (mapReady) webView.evaluateJavascript("window.setControlInset($mapBottomInsetDp);", null)
    }

    private fun applyMapMode() {
        val night = isNightNow()
        if (mapReady) webView.evaluateJavascript("window.setNight($night);", null)
        val p = pal
        root.setBackgroundColor(p.sheetBg)
        idleChip.background = AppleMapTheme.roundedRect(p.glassSurface, dp(18).toFloat(), p.glassBorder, 1)
        idleChip.setTextColor(p.textPrimary)
        compassTv.background = AppleMapTheme.roundedRect(p.glassSurface, dp(12).toFloat(), p.glassBorder, 1)
        compassTv.setTextColor(p.textSecondary)
        fabCapsule.background = AppleMapTheme.roundedRect(p.glassSurface, dp(16).toFloat(), p.glassBorder, 1)
        fabExit.setColorFilter(p.red)
        fabNight.setImageResource(
            if (night) tw.roadguard.aegis.R.drawable.ic_apple_moon else tw.roadguard.aegis.R.drawable.ic_apple_sun
        )
        fabNight.setColorFilter(if (mapModePref == 0) p.blue else p.textPrimary)
        fabNight.contentDescription = when (mapModePref) { 1 -> "地圖：白天"; 2 -> "地圖：夜間"; else -> "地圖：依時間自動" }
        bottomSheetView.background = GradientDrawable().apply {
            setColor(p.sheetBg)
            val r = dp(24).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(1, p.glassBorder)
        }
        bottomHandle.background = AppleMapTheme.roundedRect(p.separator, dp(3).toFloat())
        styleVoiceFab()
        styleRecenterFab()
        svc?.latestSnapshot?.let { render(it) }
        if (panel != Panel.NONE) {
            val current = panel
            panel = Panel.NONE
            openPanel(current)
        }
    }

    private fun cycleMapMode() {
        mapModePref = (mapModePref + 1) % 3
        applyMapMode()
        Toast.makeText(this, when (mapModePref) { 1 -> "地圖：白天"; 2 -> "地圖：夜間"; else -> "地圖：依時間自動" }, Toast.LENGTH_SHORT).show()
    }

    private fun toggleVoice() {
        val v = svc?.voiceEngine ?: return
        v.isVoiceEnabled = !v.isVoiceEnabled
        styleVoiceFab()
        Toast.makeText(this, if (v.isVoiceEnabled) "語音提醒：開" else "語音提醒：關（仍會顯示畫面提醒）", Toast.LENGTH_SHORT).show()
    }

    private fun styleVoiceFab() {
        val on = svc?.voiceEngine?.isVoiceEnabled ?: true
        fabVoice.setImageResource(
            if (on) tw.roadguard.aegis.R.drawable.ic_apple_speaker_on else tw.roadguard.aegis.R.drawable.ic_apple_speaker_off
        )
        fabVoice.setColorFilter(if (on) pal.textPrimary else pal.red)
        fabVoice.contentDescription = if (on) "語音已開啟，點兩下靜音" else "語音已靜音，點兩下開啟"
    }

    private fun toggleHeadingUp() {
        headingUp = !headingUp
        if (!following && headingUp) {
            following = true
            if (mapReady) webView.evaluateJavascript("window.recenter();", null)
        }
        if (mapReady) webView.evaluateJavascript("window.setHeadingUp($headingUp);", null)
        styleRecenterFab()
        svc?.latestSnapshot?.let { render(it) }
        Toast.makeText(this, if (headingUp) "地圖：車頭朝上（跟隨旋轉）" else "地圖：正北朝上", Toast.LENGTH_SHORT).show()
    }

    private fun styleRecenterFab() {
        fabRecenter.setColorFilter(if (following) pal.blue else pal.textSecondary)
    }

    private fun startDriving() {
        if (!hasLocationPermission()) {
            pendingDriveStart = true
            requestPermissionsIfNeeded()
            return
        }
        startRadarService()
        val s = svc ?: run {
            pendingDriveStart = true
            return
        }
        if (s.isDrivingActive) {
            s.stopDrivingMode()
            Toast.makeText(this, "已結束行車，進入待命靜音模式", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("notification_prompted", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_prompted", true).apply()
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2002)
            return
        }
        val options = arrayOf(
            "🛡️ 啟動本機雷達提醒 (維持在此畫面)",
            "🗺️ 搭配 Google Maps (啟動懸浮窗提醒)"
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("開始行車")
            .setItems(options) { _, which ->
                if (which == 1) {
                    s.requestFreshRoadEventsAsync(force = false)
                    launchWithOverlay(null)
                } else {
                    s.requestFreshRoadEventsAsync(force = false)
                    s.startDrivingMode()
                    Toast.makeText(this, "行車模式已啟動：開始測速與路況預警", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 開啟懸浮提醒後切到 Google Maps；uri 為 null 時直接開 Google Maps 主畫面 */
    private fun launchWithOverlay(uri: String?) {
        svc?.startDrivingMode()
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("需要「顯示在其他應用程式上層」")
                .setMessage("開啟後，時速、速限和前方施工提醒會浮在 Google Maps 上面。")
                .setPositiveButton("去開啟") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("只用語音") { _, _ -> openGoogleMaps(uri) }
                .show()
            return
        }
        svc?.showFloatingOverlay()
        openGoogleMaps(uri)
    }

    private fun openGoogleMaps(uri: String?) {
        try {
            val intent = if (uri == null) {
                packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
                    ?: Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="))
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply { setPackage("com.google.android.apps.maps") }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri ?: "geo:0,0?q=")))
            } catch (_: Exception) {
                Toast.makeText(this, "找不到 Google Maps", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showEventDialog(e: RoadEvent) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("${sevGlyph(e.severity)} ${sevLabel(e.severity)}・${e.roadName}")
            .setMessage(
                "${e.rawComment}\n\n" +
                        "方向：${e.direction.ifBlank { "未註明" }}\n" +
                        "狀態：${e.scheduleNote}\n" +
                        "來源：${e.sourceDetail}（${e.happenTime}）"
            )
            .setPositiveButton("在 Google Maps 查看") { _, _ ->
                openGoogleMaps("geo:${e.lat},${e.lng}?q=${e.lat},${e.lng}(${Uri.encode(e.roadName)})")
            }
            .setNeutralButton("唸給我聽") { _, _ -> svc?.voiceEngine?.speakNow(e.voiceSummary) }
            .setNegativeButton("關閉", null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun showBluetoothDevicePickerDialog() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 2042)
            Toast.makeText(this, "請允許「鄰近裝置」權限以讀取已配對的車用藍牙", Toast.LENGTH_SHORT).show()
            return
        }
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val devices = bm?.adapter?.bondedDevices?.toList().orEmpty()
        if (devices.isEmpty()) {
            Toast.makeText(this, "找不到已配對的藍牙裝置，請先於系統藍牙配對車機", Toast.LENGTH_LONG).show()
            return
        }
        val labels = devices.map { "${it.name ?: "未命名裝置"} (${it.address})" }.toTypedArray()
        val btPrefs = tw.roadguard.aegis.service.BluetoothAutoStartPrefs(this)
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("選擇車用藍牙裝置")
            .setItems(labels) { _, idx ->
                val chosen = devices[idx]
                btPrefs.targetAddress = chosen.address
                btPrefs.targetName = chosen.name ?: chosen.address
                btPrefs.isEnabled = true
                Toast.makeText(this, "已指定車機：${btPrefs.targetName}", Toast.LENGTH_SHORT).show()
                openPanel(Panel.NONE); openPanel(Panel.SETTINGS)
            }
            .setNeutralButton("清除指定") { _, _ ->
                btPrefs.targetAddress = null
                btPrefs.targetName = null
                btPrefs.isEnabled = false
                openPanel(Panel.NONE); openPanel(Panel.SETTINGS)
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
