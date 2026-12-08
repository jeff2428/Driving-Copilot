import Foundation
import ActivityKit

public struct RoadGuardActivityAttributes: ActivityAttributes {
    public struct ContentState: Codable, Hashable {
        public var speedKmh: Int
        public var hasDisplaySpeed: Bool?
        public var speedLimit: Int?
        public var isOverspeed: Bool
        public var cameraTypeLabel: String?
        public var cameraDistanceMeters: Double?
        public var hsuehshanLane: String?
        public var hsuehshanReason: String?
        public var eventWarning: String?

        public init(
            speedKmh: Int = 0,
            hasDisplaySpeed: Bool? = nil,
            speedLimit: Int? = nil,
            isOverspeed: Bool = false,
            cameraTypeLabel: String? = nil,
            cameraDistanceMeters: Double? = nil,
            hsuehshanLane: String? = nil,
            hsuehshanReason: String? = nil,
            eventWarning: String? = nil
        ) {
            self.speedKmh = speedKmh
            self.hasDisplaySpeed = hasDisplaySpeed
            self.speedLimit = speedLimit
            self.isOverspeed = isOverspeed
            self.cameraTypeLabel = cameraTypeLabel
            self.cameraDistanceMeters = cameraDistanceMeters
            self.hsuehshanLane = hsuehshanLane
            self.hsuehshanReason = hsuehshanReason
            self.eventWarning = eventWarning
        }

        func speedText(isStale: Bool) -> String {
            !isStale && hasDisplaySpeed == true ? String(speedKmh) : "—"
        }
    }

    public var title: String

    public init(title: String = "神盾路況即時雷達") {
        self.title = title
    }
}
