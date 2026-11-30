import SwiftUI

@main
struct RoadGuardApp: App {
    @StateObject private var radarEngine = RadarEngine.shared

    init() {
        // 預熱圖資與雪隧客戶端
        OpenDataRepository.shared.initializeFromLocalAssets()
        HsuehshanTunnelClient.shared.refreshAsync()
    }

    var body: some Scene {
        WindowGroup {
            MainView()
                .task {
                    let repository = OpenDataRepository.shared
                    let key = "road_data_last_daily_attempt"
                    let defaults = UserDefaults.standard
                    let now = Date()
                    guard repository.autoDailyUpdateEnabled,
                          now.timeIntervalSince1970 - defaults.double(forKey: key) >= 86_400 else { return }
                    defaults.set(now.timeIntervalSince1970, forKey: key)
                    let (updated, _) = await repository.syncAllCloudData()
                    if updated {
                        radarEngine.recomputeRadarState()
                    } else {
                        defaults.removeObject(forKey: key)
                    }
                }
                .preferredColorScheme(.dark) // 專為行車與夜間儀表設計之深色高對比主題
        }
    }
}
