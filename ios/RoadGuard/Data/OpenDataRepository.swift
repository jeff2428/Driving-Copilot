import Foundation
import Combine
import CryptoKit

/// 臺灣全區開放資料庫（測速照相、警廣即時路況、雲端同步與自訂點位）
public final class OpenDataRepository: ObservableObject {
    public static let shared = OpenDataRepository()

    private let pbsOpenDataUrl = "https://rtr.pbs.gov.tw/NMP103_PbsWS/resources/roadData/opendata"
    private let thbRoadworksWorkerUrl = "https://thb-roadworks-proxy.jeff2428.workers.dev/api/roadworks"
    private let npaCamerasCsvUrl = "https://opdadm.moi.gov.tw/api/v1/no-auth/resource/api/dataset/EA5E6FCD-B82D-43B7-A5CF-E9893253187E/resource/AA22AE1B-D30A-4B93-83E4-5ABB9D5CB989/download"

    private let cacheCamerasFilename = "cameras_cache.csv"
    private let cacheRoadEventsFilename = "road_events_cache.json"
    private let cacheManifestFilename = "manifest_cache.json"

    private let defaultRepo = "jeff2428/Driving-Copilot"
    private let userDefaults = UserDefaults.standard

    private(set) var cameraRevision = 0
    private(set) var eventRevision = 0
    @Published public var cameras: [SpeedCamera] = [] { didSet { cameraRevision += 1 } }
    @Published public var roadEvents: [RoadEvent] = [] { didSet { eventRevision += 1 } }
    @Published public var customCameras: [SpeedCamera] = []
    @Published public var customRoadEvents: [RoadEvent] = []

    @Published public var lastSyncTimeStr: String = "載入中..."
    @Published public var lastCameraSyncDateStr: String = "內建題庫 (可線上更新)"
    @Published public var dataVersionStr: String = "2026.10.17"
    @Published public var lastSyncChannelStr: String = "內建警政署＋警廣圖資"

    public var autoDailyUpdateEnabled: Bool {
        get { userDefaults.object(forKey: "auto_daily_update") as? Bool ?? true }
        set { userDefaults.set(newValue, forKey: "auto_daily_update") }
    }

    public var githubRepoSlug: String {
        get {
            let val = userDefaults.string(forKey: "github_repo_slug")?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            return val.isEmpty ? defaultRepo : val
        }
        set { userDefaults.set(newValue.trimmingCharacters(in: .whitespacesAndNewlines), forKey: "github_repo_slug") }
    }

    private var documentsDirectory: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    }

    private init() {
        initializeFromLocalAssets()
    }

    private struct DataBatch: Codable {
        let version: String
        let cameraDate: String
        let eventsDate: String
        let channel: String
        let csv: String
        let events: String
    }

    private var batch: DataBatch?
    private var batchURL: URL { documentsDirectory.appendingPathComponent("road_data_batch.json") }
    private var isSyncing = false

    public func initializeFromLocalAssets() {
        if let data = try? Data(contentsOf: batchURL),
           let saved = try? JSONDecoder().decode(DataBatch.self, from: data),
           (try? install(saved, persist: false)) != nil { return }
        if let legacy = localBatch(legacy: true),
           (try? install(legacy, persist: false)) != nil { return }
        if let seed = localBatch(legacy: false) {
            try? install(seed, persist: false)
        }
    }

    private func localBatch(legacy: Bool) -> DataBatch? {
        func read(_ cache: String, _ asset: String, _ ext: String) -> String? {
            let url = legacy
                ? documentsDirectory.appendingPathComponent(cache)
                : Bundle.main.url(forResource: asset, withExtension: ext)
            guard let url else { return nil }
            return try? String(contentsOf: url, encoding: .utf8)
        }
        guard let manifest = read(cacheManifestFilename, "cloud_manifest", "json"),
              let csv = read(cacheCamerasFilename, "taiwan_cameras_seed", "csv"),
              let events = read(cacheRoadEventsFilename, "taiwan_road_events_seed", "json") else { return nil }
        return verifiedBatch(manifest, csv, events, channel: legacy ? "離線快取" : "內建圖資",
                             normalizeCheckout: !legacy)
    }

    private func verifiedBatch(_ manifest: String, _ csv: String, _ events: String,
                               channel: String, normalizeCheckout: Bool = false) -> DataBatch? {
        guard let meta = try? JSONSerialization.jsonObject(with: Data(manifest.utf8)) as? [String: Any],
              let version = meta["version"] as? String, !version.isEmpty else { return nil }
        func matches(_ key: String, _ text: String) -> Bool {
            let digest = SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
            return digest == (meta[key] as? String)?.lowercased()
        }
        let camerasText = normalizeCheckout ? csv.replacingOccurrences(of: "\r\n", with: "\n") : csv
        let eventsText = normalizeCheckout ? events.replacingOccurrences(of: "\r\n", with: "\n") : events
        guard matches("sha256Cameras", camerasText), matches("sha256Events", eventsText) else { return nil }
        let date = meta["updatedAt"] as? String ?? "未知"
        return DataBatch(version: version, cameraDate: meta["camerasFetchedAt"] as? String ?? date,
                         eventsDate: meta["eventsFetchedAt"] as? String ?? date, channel: channel,
                         csv: camerasText, events: eventsText)
    }

    private func install(_ next: DataBatch, persist: Bool) throws {
        let parsedCameras = parseCamerasCsv(lines: next.csv.components(separatedBy: .newlines))
        guard parsedCameras.count > 500, let start = next.events.firstIndex(of: "{"),
              let root = try JSONSerialization.jsonObject(with: Data(next.events[start...].utf8)) as? [String: Any],
              root["result"] is [[String: Any]] else { throw CocoaError(.fileReadCorruptFile) }
        let parsedEvents = parsePbsRoadEventsJson(jsonStr: next.events)
        if persist {
            try JSONEncoder().encode(next).write(to: batchURL, options: .atomic)
        }
        batch = next
        dataVersionStr = next.version
        lastCameraSyncDateStr = next.cameraDate
        lastSyncTimeStr = next.eventsDate
        lastSyncChannelStr = next.channel
        cameras = parsedCameras + customCameras
        roadEvents = customRoadEvents + parsedEvents
    }

    @MainActor public func syncAllCloudData(forceCameras: Bool = true) async -> (Bool, String) {
        guard !isSyncing else { return (false, "圖資同步中") }
        isSyncing = true
        defer { isSyncing = false }
        let slug = githubRepoSlug.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "https://github.com/", with: "")
            .trimmingCharacters(in: CharacterSet(charactersIn: "/"))

        let thbEvents = await fetchThbRoadworksEvents(slug: slug)
        if slug.range(of: "^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$", options: .regularExpression) != nil {
            let candidates = [
                "https://cdn.jsdelivr.net/gh/\(slug)@main/cloud_data",
                "https://raw.githubusercontent.com/\(slug)/main/cloud_data"
            ]
            for base in candidates {
                if let manifest = await fetchUrlText("\(base)/manifest.json", timeout: 10),
                   let csv = await fetchUrlText("\(base)/taiwan_cameras_latest.csv", timeout: 15),
                   let events = await fetchUrlText("\(base)/taiwan_road_events_latest.json", timeout: 15),
                   let next = verifiedBatch(manifest, csv, events, channel: "GitHub CDN (\(slug))"),
                   (try? install(next, persist: true)) != nil {
                    if !thbEvents.isEmpty {
                        roadEvents = customRoadEvents + mergeRoadEventsWithThbDedupe(pbsEvents: roadEvents, thbEvents: thbEvents)
                    }
                    return (true, "已同步圖資 v\(dataVersionStr)・路況來源 \(lastSyncTimeStr)")
                }
            }
        }

        let csv: String?
        if forceCameras || batch == nil {
            csv = await fetchUrlText(npaCamerasCsvUrl, timeout: 15)
        } else {
            csv = batch?.csv
        }
        if let csv, let events = await fetchUrlText(pbsOpenDataUrl, timeout: 12) {
            let now = Date()
            let formatter = DateFormatter()
            formatter.timeZone = TimeZone(identifier: "Asia/Taipei")
            formatter.dateFormat = "yyyy/MM/dd HH:mm"
            let stamp = formatter.string(from: now)
            let version = stamp.replacingOccurrences(of: "/", with: ".")
                .replacingOccurrences(of: " ", with: ".").replacingOccurrences(of: ":", with: "")
            let next = DataBatch(version: version, cameraDate: forceCameras ? stamp : batch?.cameraDate ?? stamp,
                                 eventsDate: stamp, channel: "警政署與警廣直連", csv: csv, events: events)
            if (try? install(next, persist: true)) != nil {
                if !thbEvents.isEmpty {
                    roadEvents = customRoadEvents + mergeRoadEventsWithThbDedupe(pbsEvents: roadEvents, thbEvents: thbEvents)
                }
                return (true, "已同步圖資 v\(dataVersionStr)")
            }
        }
        return (false, "更新失敗，沿用圖資 v\(dataVersionStr)")
    }

    private func fetchThbRoadworksEvents(slug: String) async -> [RoadEvent] {
        var urls = [thbRoadworksWorkerUrl]
        if slug.contains("/") {
            urls.append("https://cdn.jsdelivr.net/gh/\(slug)@main/cloud_data/thb_roadworks_latest.json")
            urls.append("https://raw.githubusercontent.com/\(slug)/main/cloud_data/thb_roadworks_latest.json")
        }
        for url in urls {
            if let text = await fetchUrlText(url, timeout: 8) {
                let parsed = parseThbRoadworksJson(jsonStr: text)
                if !parsed.isEmpty { return parsed }
            }
        }
        return []
    }

    private func parseThbRoadworksJson(jsonStr: String) -> [RoadEvent] {
        guard let data = jsonStr.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let arr = root["events"] as? [[String: Any]] else { return [] }
        var out: [RoadEvent] = []
        for (i, item) in arr.enumerated() {
            let lat = (item["lat"] as? NSNumber)?.doubleValue ?? 0
            let lng = (item["lng"] as? NSNumber)?.doubleValue ?? 0
            guard (21.5...26.5).contains(lat), (118.0...122.5).contains(lng) else { continue }
            let roadName = ((item["roadName"] as? String) ?? "省道").trimmingCharacters(in: .whitespacesAndNewlines)
            let direction = ((item["direction"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let title = ((item["title"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let comment = ((item["comment"] as? String) ?? title).trimmingCharacters(in: .whitespacesAndNewlines)
            let sevRaw = ((item["severity"] as? String) ?? "CONSTRUCTION").uppercased()
            let severity: EventSeverity = sevRaw == "CLOSURE" ? .closure : .construction
            let isActive = (item["isActiveNow"] as? Bool) ?? true
            let rawSched = ((item["scheduleNote"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let scheduleNote = rawSched.isEmpty ? (isActive ? "公路局即時施工中" : "即將施工") : rawSched
            let happenTime = (item["happenTime"] as? String) ?? "--:--"
            let sourceDetail = (item["sourceDetail"] as? String) ?? "公路局 168"
            let action = severity == .closure ? "道路封閉管制" : "道路施工"
            out.append(RoadEvent(
                uid: (item["uid"] as? String) ?? "THB-\(i)",
                roadName: roadName,
                areaName: "",
                direction: direction,
                lat: lat,
                lng: lng,
                rawComment: comment,
                voiceSummary: "\(roadName) \(direction) \(action)".trimmingCharacters(in: .whitespaces),
                severity: severity,
                category: .expressway,
                isCleared: false,
                isActiveNow: isActive,
                scheduleNote: scheduleNote,
                happenTime: happenTime,
                sourceDetail: sourceDetail
            ))
        }
        return out
    }

    private func mergeRoadEventsWithThbDedupe(pbsEvents: [RoadEvent], thbEvents: [RoadEvent]) -> [RoadEvent] {
        guard !thbEvents.isEmpty else { return pbsEvents }
        let norm: (String) -> String = { $0.replacingOccurrences(of: "臺", with: "台").replacingOccurrences(of: " ", with: "") }
        let isWork: (EventSeverity) -> Bool = { $0 == .construction || $0 == .closure }
        let filteredPbs = pbsEvents.filter { pbs in
            guard isWork(pbs.severity) else { return true }
            let pRoad = norm(pbs.roadName)
            let duplicated = thbEvents.contains { thb in
                guard isWork(thb.severity) else { return false }
                let tRoad = norm(thb.roadName)
                let sameRoad = !pRoad.isEmpty && !tRoad.isEmpty && (pRoad.contains(tRoad) || tRoad.contains(pRoad))
                return sameRoad && GeoUtils.distanceMeters(lat1: pbs.lat, lng1: pbs.lng, lat2: thb.lat, lng2: thb.lng) <= 300.0
            }
            return !duplicated
        }
        return thbEvents + filteredPbs
    }

    private func fetchUrlText(_ urlStr: String, timeout: TimeInterval) async -> String? {
        guard let url = URL(string: urlStr) else { return nil }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = "GET"
        request.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) RoadGuard-Aegis-iOS/2.0", forHTTPHeaderField: "User-Agent")

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let httpResponse = response as? HTTPURLResponse, httpResponse.statusCode == 200 else {
                return nil
            }
            return String(data: data, encoding: .utf8)
        } catch {
            return nil
        }
    }

    public func parseCamerasCsv(lines: [String]) -> [SpeedCamera] {
        var result: [SpeedCamera] = []
        result.reserveCapacity(2500)
        var index = 0

        for rawLine in lines {
            let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if line.isEmpty { continue }
            if line.hasPrefix("\u{FEFF}CityName") || line.hasPrefix("CityName") || line.hasPrefix("設置縣市") {
                continue
            }
            let cols = line.components(separatedBy: ",")
            if cols.count < 9 { continue }
            let city = cols[0].trimmingCharacters(in: .whitespaces)
            let region = cols[1].trimmingCharacters(in: .whitespaces)
            let address = cols[2].trimmingCharacters(in: .whitespaces)
            let dept = cols[3].trimmingCharacters(in: .whitespaces)
            guard let lng = Double(cols[5].trimmingCharacters(in: .whitespaces)),
                  let lat = Double(cols[6].trimmingCharacters(in: .whitespaces)) else { continue }
            if lat < 21.5 || lat > 26.5 || lng < 118.0 || lng > 122.5 { continue }

            let directText = cols[7].trimmingCharacters(in: .whitespaces)
            let limitDigits = cols[8].filter { $0.isNumber }
            let limitVal = Int(limitDigits) ?? 60
            let speedLimit = max(20, min(120, limitVal))

            let cameraType: CameraType
            if address.contains("區間") || directText.contains("區間") {
                cameraType = .interval
            } else if address.contains("科技執法") || directText.contains("科技執法") || address.contains("不停讓") {
                cameraType = .tech
            } else if address.contains("經常出沒") || directText.contains("經常出沒") ||
                      address.contains("移動") || directText.contains("移動") ||
                      address.contains("流動") || directText.contains("流動") ||
                      address.contains("三腳架") || directText.contains("三腳架") ||
                      address.contains("雷射") || directText.contains("雷射") {
                cameraType = .hotspot
            } else {
                cameraType = .fixed
            }

            index += 1
            result.append(
                SpeedCamera(
                    id: "NPA-\(index)",
                    city: city,
                    region: region,
                    address: address,
                    dept: dept,
                    lat: lat,
                    lng: lng,
                    directText: directText,
                    speedLimit: speedLimit,
                    type: cameraType
                )
            )
        }
        return result
    }

    public func parsePbsRoadEventsJson(jsonStr: String) -> [RoadEvent] {
        guard let startIdx = jsonStr.firstIndex(of: "{") else { return [] }
        let validJsonStr = String(jsonStr[startIdx...])
        guard let data = validJsonStr.data(using: .utf8),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let arr = root["result"] as? [[String: Any]] else {
            return []
        }

        var list: [RoadEvent] = []
        list.reserveCapacity(1000)

        let calendar = Calendar(identifier: .gregorian)
        let currentHour = calendar.component(.hour, from: Date())

        for (i, item) in arr.enumerated() {
            let uid = (item["UID"] as? String) ?? "PBS-\(i)"
            let roadType = ((item["roadtype"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
            let areaNm = ((item["areaNm"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
            let road = ((item["road"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
            let direction = ((item["direction"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
            let rawComment = ((item["comment"] as? String) ?? "")
                .replacingOccurrences(of: "<br>", with: " ")
                .replacingOccurrences(of: "<br/>", with: " ")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let srcDetail = ((item["srcdetail"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
            let happenTime = String(((item["happentime"] as? String) ?? "").prefix(5))

            let x1Str = (item["x1"] as? String) ?? ""
            let y1Str = (item["y1"] as? String) ?? ""
            guard let lng = Double(x1Str.trimmingCharacters(in: .whitespaces)),
                  let lat = Double(y1Str.trimmingCharacters(in: .whitespaces)) else { continue }
            if lat < 21.5 || lat > 26.5 || lng < 118.0 || lng > 122.5 { continue }

            let isCleared = rawComment.contains("已排除") ||
                            rawComment.contains(":排除") ||
                            rawComment.contains("：排除") ||
                            rawComment.contains("自行駛離") ||
                            rawComment.contains("恢復通行") ||
                            rawComment.contains("解除管制") ||
                            rawComment.contains("狀況排除")

            let combinedText = "\(roadType) \(areaNm) \(road) \(rawComment)"
            let severity: EventSeverity
            if combinedText.contains("封閉") ||
               combinedText.contains("管制") ||
               combinedText.contains("阻斷") ||
               combinedText.contains("禁止通行") ||
               combinedText.contains("全線封閉") ||
               combinedText.contains("單線雙向") ||
               roadType == "交通管制" ||
               roadType == "災變" {
                severity = .closure
            } else if roadType == "道路施工" ||
                      combinedText.contains("施工") ||
                      combinedText.contains("緩撞車") ||
                      combinedText.contains("車道縮減") ||
                      combinedText.contains("工程") ||
                      combinedText.contains("銑鋪") ||
                      combinedText.contains("養護") {
                severity = .construction
            } else if roadType == "事故" ||
                      roadType == "交通障礙" ||
                      roadType == "號誌故障" ||
                      combinedText.contains("事故") ||
                      combinedText.contains("散落") ||
                      combinedText.contains("掉落") ||
                      combinedText.contains("故障車") {
                severity = .hazard
            } else {
                severity = .congestion
            }

            let roadTitle: String
            if !road.isEmpty && !areaNm.isEmpty {
                roadTitle = "\(areaNm) \(road)"
            } else if !areaNm.isEmpty {
                roadTitle = areaNm
            } else if !road.isEmpty {
                roadTitle = road
            } else {
                roadTitle = "一般路段"
            }

            let category: RoadCategory
            if roadTitle.contains("國道") || roadTitle.contains("高速公路") || roadTitle.contains("五楊") || roadTitle.contains("雪山隧道") {
                category = .freeway
            } else if roadTitle.contains("台") || roadTitle.contains("快速") || roadTitle.contains("西濱") || roadTitle.contains("公路") {
                category = .expressway
            } else {
                category = .local
            }

            let isActiveNow = true
            let scheduleNote = "目前管制中"

            // 語音摘要
            let dirPrompt = direction.isEmpty || direction == "雙向" ? "" : "\(direction)"
            let voiceSummary = "\(roadTitle)\(dirPrompt)，\(severity.label)：\(rawComment.prefix(45))"

            list.append(
                RoadEvent(
                    uid: uid,
                    roadName: roadTitle,
                    areaName: areaNm,
                    direction: direction,
                    lat: lat,
                    lng: lng,
                    rawComment: rawComment,
                    voiceSummary: voiceSummary,
                    severity: severity,
                    category: category,
                    isCleared: isCleared,
                    isActiveNow: isActiveNow,
                    scheduleNote: scheduleNote,
                    happenTime: happenTime.isEmpty ? "--:--" : happenTime,
                    sourceDetail: srcDetail.isEmpty ? "警廣即時路況" : srcDetail
                )
            )
        }
        return list
    }
}
