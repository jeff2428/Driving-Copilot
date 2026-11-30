import ActivityKit
import XCTest
@testable import RoadGuard

final class RouteReplayTests: XCTestCase {
    func testDisplaySpeedDistinguishesUnknownFromMeasuredZero() {
        XCTAssertNil(RadarSnapshot().displayedSpeedKmh)
        XCTAssertEqual(RadarSnapshot(hasMeasuredSpeed: true).displayedSpeedKmh, 0)
        XCTAssertEqual(RadarSnapshot(speedKmh: 74, isSimulating: true).displayedSpeedKmh, 74)
    }

    func testSharedPassGateObservations() throws {
        let url = try XCTUnwrap(Bundle(for: Self.self).url(forResource: "alert-replay", withExtension: "csv"))
        let rows = try String(contentsOf: url, encoding: .utf8).split(whereSeparator: \.isNewline).dropFirst()
        var passes: [String] = []
        for row in rows {
            let fields = row.split(separator: ",")
            XCTAssertEqual(fields.count, 7)
            let distance = try XCTUnwrap(Double(fields[2]))
            let angle = try XCTUnwrap(Double(fields[3]))
            let minimum = try XCTUnwrap(Double(fields[4]))
            let passed = CameraAlertPolicy.isCameraPassedByVector(
                currentDist: distance, relAngleDeg: angle, minApproachedDist: minimum,
                isFreewayOrElevated: fields[5] == "true"
            )
            XCTAssertEqual(passed, fields[6] == "true", String(row))
            if passed { passes.append(String(fields[1])) }
        }
        XCTAssertEqual(passes, ["C1", "D1", "D2"])
    }

    func testGridRetainsCandidatesAcrossCellBoundaryAndSourceOrder() {
        let points = [(25.071, 121.53), (22.0, 120.0), (25.049, 121.50), (25.0, 121.48)]
        let grid = SpatialGrid(points, coordinate: { $0 })
        XCTAssertEqual(grid.indices(lat: 25.05, lng: 121.50, latitudeSpan: 0.06, longitudeSpan: 0.06),
                       [0, 2, 3])
    }

    func testNoTunnelRecommendationWithoutAnObservation() {
        for status in [TunnelObservationStatus.unavailable, .stale] {
            let advice = HsuehshanAdvice(isApproachingEntrance: true, observationStatus: status)
            XCTAssertFalse(advice.hasLaneRecommendation)
            XCTAssertTrue(advice.recommendedLane.isEmpty)
            XCTAssertNil(advice.tunnelTravelMin)
        }
    }

    func testTunnelObservationsRecoverAfterMissingData() {
        let client = HsuehshanTunnelClient.shared
        let timestamp = Date(timeIntervalSince1970: 1_795_960_000)
        let dataTime = ISO8601DateFormatter().string(from: timestamp)
        let direction: [String: Any] = [
            "dataTime": dataTime, "inner": ["avgSpeed": 75], "outer": ["avgSpeed": 80, "travelMin": 9.5],
            "recommend": ["lane": "outer"]
        ]
        let incomplete = direction.filter { $0.key != "inner" }
        for (report, expired, expected) in [
            (nil, true, TunnelObservationStatus.unavailable),
            (["S": incomplete], false, .unavailable),
            (["S": direction], true, .stale),
            (["S": direction], false, .valid)
        ] as [([String: Any]?, Bool, TunnelObservationStatus)] {
            let advice = client.makeAdvice(direction: "S", distanceMeters: 600, isApproaching: true,
                                           report: report, cacheExpired: expired, now: timestamp)
            XCTAssertEqual(advice.observationStatus, expected)
            XCTAssertEqual(advice.hasLaneRecommendation, expected == .valid)
            XCTAssertEqual(advice.tunnelTravelMin, expected == .valid ? 9.5 : nil)
        }
    }

    func testLiveActivityLifecycleWhenEnabled() async throws {
        try XCTSkipUnless(ActivityAuthorizationInfo().areActivitiesEnabled)
        let activity = try Activity.request(
            attributes: RoadGuardActivityAttributes(),
            content: ActivityContent(state: .init(speedKmh: 50), staleDate: nil)
        )
        XCTAssertEqual(activity.content.state.speedKmh, 50)
        await activity.update(ActivityContent(state: .init(speedKmh: 60), staleDate: nil))
        XCTAssertEqual(activity.content.state.speedKmh, 60)
        await activity.end(nil, dismissalPolicy: .immediate)
        XCTAssertTrue(activity.activityState == .ended || activity.activityState == .dismissed)
    }
}
