package tw.roadguard.aegis.service

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import android.content.Context
import android.content.Intent
import android.widget.Toast
import java.io.File
import java.util.Locale

/**
 * TASK-CURVE-05：行車軌跡記錄器（供實車彎道調校與重播測試使用）。
 *  - 預設關閉；開啟時每秒寫入一列 CSV 至 App 私有目錄（只存在本機，不上傳）。
 *  - 提供純 Kotlin CSV 解析函式 [parseCsv]，供 `CurveScenarioTest` 重播真實軌跡。
 */
class TripTraceRecorder(context: Context) {

    data class TraceRow(
        val timestampMs: Long,
        val lat: Double,
        val lng: Double,
        val speedKmh: Int,
        val bearingDeg: Float,
        val accuracyM: Float,
        val lockedCameraId: String,
        val lockState: String,
        val distanceM: Double,
        val residualM: Double
    )

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val app = context.applicationContext
    private val traceDir = File(app.noBackupFilesDir, "traces").apply { mkdirs() }
    private val legacyFile = File(app.filesDir, "traces/latest_trip_trace.csv")
    private val latestTraceFile = File(traceDir, "latest_trip_trace.csv")
    private val shareDir = File(app.cacheDir, "trace_shares")

    init {
        if (legacyFile.isFile && !latestTraceFile.exists()) {
            legacyFile.renameTo(latestTraceFile)
        }
        shareDir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() >= SHARE_TTL_MS }
            ?.forEach { it.delete() }
    }

    private var lastWriteMs = 0L

    var isEnabled: Boolean
        get() = prefs.getBoolean(KEY_TRACE_ENABLED, false)
        set(value) {
            val wasEnabled = isEnabled
            prefs.edit().putBoolean(KEY_TRACE_ENABLED, value).apply()
            if (value && !wasEnabled) {
                startNewSession()
            }
        }

    @Synchronized
    fun startNewSession() {
        try {
            traceDir.mkdirs()
            latestTraceFile.writeText(CSV_HEADER + "\n", Charsets.UTF_8)
            lastWriteMs = 0L
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun recordIfEnabled(
        nowMs: Long,
        lat: Double,
        lng: Double,
        speedKmh: Int,
        bearingDeg: Float,
        accuracyM: Float,
        lockedCameraId: String?,
        lockState: String,
        distanceM: Double?,
        residualM: Double?
    ) {
        if (!isEnabled) return
        if (nowMs - lastWriteMs < MIN_INTERVAL_MS) return
        lastWriteMs = nowMs
        try {
            if (!latestTraceFile.exists() || latestTraceFile.length() == 0L) {
                latestTraceFile.writeText(CSV_HEADER + "\n", Charsets.UTF_8)
            }
            val row = TraceRow(
                timestampMs = nowMs,
                lat = lat,
                lng = lng,
                speedKmh = speedKmh,
                bearingDeg = bearingDeg,
                accuracyM = accuracyM,
                lockedCameraId = lockedCameraId.orEmpty(),
                lockState = lockState,
                distanceM = distanceM ?: -1.0,
                residualM = if (residualM != null && residualM.isFinite()) residualM else -1.0
            )
            latestTraceFile.appendText(formatRow(row) + "\n", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    fun hasRecordedTrace(): Boolean =
        latestTraceFile.isFile && latestTraceFile.length() > CSV_HEADER.length + 5

    @Synchronized
    fun deleteLatestTrace(): Boolean {
        val deleted = !latestTraceFile.exists() || latestTraceFile.delete()
        val deletedLegacy = !legacyFile.exists() || legacyFile.delete()
        return deleted && deletedLegacy
    }

    fun shareLatestTrace(activity: Activity) {
        if (!hasRecordedTrace()) {
            Toast.makeText(activity, "目前尚無行車軌跡", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("分享行車軌跡")
            .setMessage("CSV 包含精確位置及時間，接收的應用程式可以另行保存。")
            .setNegativeButton("取消", null)
            .setPositiveButton("選擇分享對象") { _, _ ->
                Thread {
                    val export = runCatching {
                        synchronized(this) {
                            check(hasRecordedTrace())
                            shareDir.mkdirs()
                            val file = File.createTempFile("roadguard-trace-", ".csv", shareDir)
                            try {
                                latestTraceFile.copyTo(file, overwrite = true)
                            } catch (error: Exception) {
                                file.delete()
                                throw error
                            }
                            file
                        }
                    }.getOrNull()
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) {
                            export?.delete()
                            return@runOnUiThread
                        }
                        if (export == null) {
                            Toast.makeText(activity, "無法分享軌跡檔案", Toast.LENGTH_SHORT).show()
                            return@runOnUiThread
                        }
                        val uri = FileProvider.getUriForFile(app, app.packageName + ".updates", export)
                        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/csv"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            clipData = ClipData.newUri(app.contentResolver, "行車軌跡", uri)
                            addFlags(flags)
                        }
                        try {
                            activity.startActivity(Intent.createChooser(send, "分享行車軌跡"))
                            Handler(Looper.getMainLooper()).postDelayed({
                                app.revokeUriPermission(uri, flags)
                                export.delete()
                            }, SHARE_TTL_MS)
                        } catch (_: Exception) {
                            export.delete()
                            Toast.makeText(activity, "無法分享軌跡檔案", Toast.LENGTH_SHORT).show()
                        }
                    }
                }.start()
            }
            .show()
    }

    companion object {
        private const val PREFS_NAME = "roadguard_trace_prefs"
        private const val KEY_TRACE_ENABLED = "trip_trace_enabled"
        private const val MIN_INTERVAL_MS = 900L
        private const val SHARE_TTL_MS = 600_000L
        const val CSV_HEADER =
            "timestampMs,lat,lng,speedKmh,bearingDeg,accuracyM,lockedCameraId,lockState,distanceM,residualM"

        fun formatRow(row: TraceRow): String = String.format(
            Locale.US,
            "%d,%.6f,%.6f,%d,%.1f,%.1f,%s,%s,%.1f,%.1f",
            row.timestampMs,
            row.lat,
            row.lng,
            row.speedKmh,
            row.bearingDeg,
            row.accuracyM,
            row.lockedCameraId,
            row.lockState,
            row.distanceM,
            row.residualM
        )

        fun parseCsv(lines: List<String>): List<TraceRow> {
            val out = ArrayList<TraceRow>()
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("timestampMs")) continue
                val cols = line.split(",")
                if (cols.size < 10) continue
                val ts = cols[0].trim().toLongOrNull() ?: continue
                val lat = cols[1].trim().toDoubleOrNull() ?: continue
                val lng = cols[2].trim().toDoubleOrNull() ?: continue
                val spd = cols[3].trim().toIntOrNull() ?: 0
                val brg = cols[4].trim().toFloatOrNull() ?: 0f
                val acc = cols[5].trim().toFloatOrNull() ?: 0f
                val camId = cols[6].trim()
                val state = cols[7].trim()
                val dist = cols[8].trim().toDoubleOrNull() ?: -1.0
                val res = cols[9].trim().toDoubleOrNull() ?: -1.0
                out.add(TraceRow(ts, lat, lng, spd, brg, acc, camId, state, dist, res))
            }
            return out
        }
    }
}
