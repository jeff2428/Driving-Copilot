import Foundation
import Combine

#if canImport(ActivityKit)
import ActivityKit

#endif

/// 即時動態與動態島 (Live Activities & Dynamic Island) 控制管理員
public final class LiveActivityManager: ObservableObject {
    public static let shared = LiveActivityManager()

    #if canImport(ActivityKit)
    private var currentActivity: Activity<RoadGuardActivityAttributes>?
    #endif

    @Published public var isLiveActivityRunning: Bool = false

    private init() {}

    public func startLiveActivity(initialSpeed: Int = 0) {
        #if canImport(ActivityKit)
        if #available(iOS 16.2, *) {
            guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }

            if currentActivity != nil {
                return
            }

            let attributes = RoadGuardActivityAttributes(title: "神盾路況即時雷達")
            let initialState = RoadGuardActivityAttributes.ContentState(
                speedKmh: initialSpeed,
                speedLimit: nil,
                isOverspeed: false,
                cameraTypeLabel: nil,
                cameraDistanceMeters: nil,
                hsuehshanLane: nil,
                hsuehshanReason: nil,
                eventWarning: nil
            )

            do {
                let activity = try Activity<RoadGuardActivityAttributes>.request(
                    attributes: attributes,
                    content: .init(state: initialState, staleDate: Date().addingTimeInterval(30)),
                    pushType: nil
                )
                self.currentActivity = activity
                DispatchQueue.main.async {
                    self.isLiveActivityRunning = true
                }
            } catch {
                // 忽略錯誤
            }
        }
        #endif
    }

    public func updateRadarState(snapshot: RadarSnapshot) {
        #if canImport(ActivityKit)
        if #available(iOS 16.2, *) {
            guard let activity = currentActivity else { return }

            let nearestCam = snapshot.nearestCamera
            let tunnelAdvice = snapshot.tunnelLaneAdvice

            var hsuehshanLane: String? = nil
            var hsuehshanReason: String? = nil
            if let advice = tunnelAdvice, advice.isApproachingEntrance {
                hsuehshanLane = advice.hasLaneRecommendation ? "建議走\(advice.recommendedLaneName)" : advice.unavailableMessage
                hsuehshanReason = advice.reason
            }

            var eventWarning: String? = nil
            if let ev = snapshot.nearestRoadEvent {
                eventWarning = "\(ev.event.severity.label)・\(ev.event.roadName)"
            }

            let newState = RoadGuardActivityAttributes.ContentState(
                speedKmh: snapshot.speedKmh,
                hasDisplaySpeed: snapshot.displayedSpeedKmh != nil,
                speedLimit: nearestCam?.camera.speedLimit,
                isOverspeed: snapshot.isOverspeed,
                cameraTypeLabel: nearestCam?.camera.type.label,
                cameraDistanceMeters: nearestCam?.distanceMeters,
                hsuehshanLane: hsuehshanLane,
                hsuehshanReason: hsuehshanReason,
                eventWarning: eventWarning
            )

            Task {
                await activity.update(.init(state: newState, staleDate: Date().addingTimeInterval(30)))
            }
        }
        #endif
    }

    public func endLiveActivity() {
        #if canImport(ActivityKit)
        if #available(iOS 16.2, *) {
            guard let activity = currentActivity else { return }
            currentActivity = nil
            isLiveActivityRunning = false
            Task { await activity.end(nil, dismissalPolicy: .immediate) }
        }
        #endif
    }
}
