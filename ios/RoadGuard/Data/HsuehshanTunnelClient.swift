import Foundation

/// 國道5號 雪山隧道即時車道建議客戶端
/// 資料來源：交通部高速公路局「交通資料庫」即時彙整 (https://hsuehshan-tunnel.pages.dev/api/tunnel)
public final class HsuehshanTunnelClient: @unchecked Sendable {
    public static let shared = HsuehshanTunnelClient()

    private let apiUrl = URL(string: "https://hsuehshan-tunnel.pages.dev/api/tunnel")!
    private let maxObservationAge: TimeInterval = 300
    private let cacheDuration: TimeInterval = 25.0 // 快取 25 秒
    private let syncQueue = DispatchQueue(label: "tw.roadguard.hsuehshan.sync")

    private var cachedReport: [String: Any]?
    private var lastFetchTimestamp: TimeInterval = -.infinity
    private var isFetching: Bool = false
    private var lastAttempt: TimeInterval = -.infinity

    private init() {}

    /// 背景非同步預熱或更新雪隧最新車流與車道數據
    public func refreshAsync(force: Bool = false, completion: ((Bool) -> Void)? = nil) {
        var shouldFetch = false
        syncQueue.sync {
            let now = ProcessInfo.processInfo.systemUptime
            if !force && cachedReport != nil && (now - lastFetchTimestamp < cacheDuration) {
                shouldFetch = false
                return
            }
            if isFetching || (!force && now - lastAttempt < 5) {
                shouldFetch = false
                return
            }
            isFetching = true
            lastAttempt = now
            shouldFetch = true
        }

        guard shouldFetch else {
            completion?(syncQueue.sync { cachedReport != nil })
            return
        }

        Task.detached { [weak self] in
            guard let self = self else { return }
            let success = await self.fetchSync()
            self.syncQueue.sync {
                self.isFetching = false
            }
            completion?(success)
        }
    }

    private func fetchSync() async -> Bool {
        var request = URLRequest(url: apiUrl, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 4.0)
        request.httpMethod = "GET"
        request.setValue("RoadGuard-Aegis-iOS/2.0", forHTTPHeaderField: "User-Agent")
        request.setValue("application/json", forHTTPHeaderField: "Accept")

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let httpResponse = response as? HTTPURLResponse, httpResponse.statusCode == 200 else {
                return false
            }
            if let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] {
                syncQueue.sync {
                    self.cachedReport = json
                    self.lastFetchTimestamp = ProcessInfo.processInfo.systemUptime
                }
                return true
            }
        } catch {
            // 忽略網路錯誤，使用降級資料
        }
        return false
    }

    /// 取得指定行向 (S=南下往宜蘭, N=北上往台北) 的雪隧即時車道建議
    public func getAdvice(
        direction: String,
        distanceMeters: Double,
        isApproaching: Bool = false
    ) -> HsuehshanAdvice {
        let (root, shouldRefresh) = syncQueue.sync {
            (cachedReport, ProcessInfo.processInfo.systemUptime - lastFetchTimestamp >= cacheDuration)
        }

        if shouldRefresh {
            refreshAsync()
        }

        return makeAdvice(direction: direction, distanceMeters: distanceMeters, isApproaching: isApproaching,
                          report: root, cacheExpired: shouldRefresh, now: Date())
    }

    func makeAdvice(direction: String, distanceMeters: Double, isApproaching: Bool,
                    report: [String: Any]?, cacheExpired: Bool, now: Date) -> HsuehshanAdvice {
        let dirKey = direction.uppercased() == "N" ? "N" : "S"
        let dirLabel = dirKey == "N" ? "北上 (往台北)" : "南下 (往宜蘭)"
        let towards = dirKey == "N" ? "往台北" : "往宜蘭"
        guard let root = report, !cacheExpired else {
            return fallbackAdvice(dirKey: dirKey, dirLabel: dirLabel, towards: towards, distanceMeters: distanceMeters, isApproaching: isApproaching, status: report == nil ? .unavailable : .stale)
        }

        guard let dirObj = root[dirKey] as? [String: Any] else {
            return fallbackAdvice(dirKey: dirKey, dirLabel: dirLabel, towards: towards, distanceMeters: distanceMeters, isApproaching: isApproaching)
        }

        guard let observedAt = dirObj["dataTime"] as? String,
              let observedDate = ISO8601DateFormatter().date(from: observedAt) else {
            return fallbackAdvice(dirKey: dirKey, dirLabel: dirLabel, towards: towards, distanceMeters: distanceMeters, isApproaching: isApproaching)
        }
        guard (0...maxObservationAge).contains(now.timeIntervalSince(observedDate)) else {
            return fallbackAdvice(dirKey: dirKey, dirLabel: dirLabel, towards: towards, distanceMeters: distanceMeters, isApproaching: isApproaching, status: .stale)
        }
        let recObj = dirObj["recommend"] as? [String: Any]
        let innerObj = dirObj["inner"] as? [String: Any]
        let outerObj = dirObj["outer"] as? [String: Any]

        guard let recLane = recObj?["lane"] as? String,
              recLane == "inner" || recLane == "outer" else {
            return fallbackAdvice(dirKey: dirKey, dirLabel: dirLabel, towards: towards, distanceMeters: distanceMeters, isApproaching: isApproaching)
        }
        let innerSpeed = (innerObj?["avgSpeed"] as? NSNumber)?.intValue.flatMap { $0 >= 0 ? $0 : nil }
        let outerSpeed = (outerObj?["avgSpeed"] as? NSNumber)?.intValue.flatMap { $0 >= 0 ? $0 : nil }
        let chosenSpeed = recLane == "inner" ? innerSpeed : outerSpeed
        let isSingleSide = (recObj?["singleSide"] as? Bool) ?? false
        guard (chosenSpeed != nil && isSingleSide) || (innerSpeed != nil && outerSpeed != nil) else {
            return fallbackAdvice(dirKey: dirKey, dirLabel: dirLabel, towards: towards, distanceMeters: distanceMeters, isApproaching: isApproaching)
        }
        let recName = recLane == "inner" ? "內側車道" : "外側車道"
        let recSide = recLane == "inner" ? "左線" : "右線"
        var reason = (recObj?["reason"] as? String) ?? "行車較順暢"

        let diffKmh = (recObj?["diffKmh"] as? Int) ?? 0
        if diffKmh >= 3 {
            reason = "時速快 \(diffKmh) 公里"
        }

        let innerMin = positiveMinutes(innerObj?["travelMin"])
        let outerMin = positiveMinutes(outerObj?["travelMin"])

        let travelMin = recLane == "inner" ? innerMin : outerMin

        // 檢查隧道內事故或施工管制（優先事故，其次施工／單車道封閉）
        var alertEvent: String? = nil
        var constructionAlert: String? = nil
        if let evList = root["events"] as? [[String: Any]] {
            for ev in evList {
                let evDir = (ev["direction"] as? String) ?? ""
                let inTunnel = (ev["inTunnel"] as? Bool) ?? false
                let isConstruction = (ev["isConstruction"] as? Bool) ?? false
                if inTunnel && (evDir == dirKey || evDir == "B") {
                    let desc = ((ev["description"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                    let blocked = (ev["blockedLanes"] as? String) ?? ""
                    let laneNote: String
                    if blocked.contains("0") && blocked.contains("1") {
                        laneNote = "雙線管制"
                    } else if blocked.contains("0") {
                        laneNote = "內側車道管制"
                    } else if blocked.contains("1") {
                        laneNote = "外側車道管制"
                    } else {
                        laneNote = ""
                    }
                    let fullText = [laneNote, desc].filter { !$0.isEmpty }.joined(separator: " · ")
                    if !isConstruction {
                        alertEvent = fullText
                        break
                    } else if constructionAlert == nil && !fullText.isEmpty {
                        constructionAlert = fullText
                    }
                }
            }
        }
        if alertEvent == nil {
            alertEvent = constructionAlert
        }

        var dataTime = (dirObj["dataTime"] as? String) ?? "--:--"
        if dataTime.count >= 16 {
            let start = dataTime.index(dataTime.startIndex, offsetBy: 11)
            let end = dataTime.index(dataTime.startIndex, offsetBy: 16)
            dataTime = String(dataTime[start..<end])
        }

        return HsuehshanAdvice(
            direction: dirKey,
            directionLabel: dirLabel,
            towards: towards,
            distanceToEntranceMeters: distanceMeters,
            recommendedLane: recLane,
            recommendedLaneName: recName,
            recommendedLaneSide: recSide,
            reason: reason,
            diffKmh: diffKmh,
            innerSpeedKmh: innerSpeed,
            outerSpeedKmh: outerSpeed,
            innerTravelMin: innerMin,
            outerTravelMin: outerMin,
            tunnelTravelMin: travelMin,
            alertEvent: alertEvent,
            isApproachingEntrance: isApproaching,
            dataTime: dataTime,
            observationStatus: .valid
        )
    }

    private func positiveMinutes(_ value: Any?) -> Double? {
        guard let minutes = (value as? NSNumber)?.doubleValue,
              minutes.isFinite, minutes > 0 else { return nil }
        return minutes
    }

    private func fallbackAdvice(
        dirKey: String,
        dirLabel: String,
        towards: String,
        distanceMeters: Double,
        isApproaching: Bool,
        status: TunnelObservationStatus = .unavailable
    ) -> HsuehshanAdvice {
        return HsuehshanAdvice(
            direction: dirKey,
            directionLabel: dirLabel,
            towards: towards,
            distanceToEntranceMeters: distanceMeters,
            isApproachingEntrance: isApproaching,
            observationStatus: status
        )
    }
}
