import SwiftUI
import CoreLocation

/// 神盾路況行車助手 主行車儀表與地圖介面
public struct MainView: View {
    @ObservedObject var radarEngine = RadarEngine.shared
    @ObservedObject var locationManager = RoadGuardLocationManager.shared
    @ObservedObject var voiceEngine = VoiceAlertEngine.shared

    @State private var showSettings: Bool = false
    @State private var showLocationExplanation = false
    @State private var awaitingLocation = false
    @Environment(\.openURL) private var openURL
    @ScaledMetric(relativeTo: .title) private var speedSize = 42.0
    @State private var showTunnelSheet: Bool = false
    @State private var showSimSheet: Bool = false
    @State private var voiceEnabled = VoiceAlertEngine.shared.isVoiceEnabled

    private var isActive: Bool { radarEngine.isDrivingActive || radarEngine.isSimulating }
    private var surface: Color { Color(uiColor: .secondarySystemBackground) }

    public init() {}

    public var body: some View {
        ZStack {
            // 底層：Leaflet 全台即時路況地圖
            RadarMapView(radarEngine: radarEngine)
                .edgesIgnoringSafeArea(.all)

            // 頂層儀表與預警覆蓋層
            VStack(spacing: 0) {
                // 1. 頂部預警橫幅 (測速照相、施工封路、雪隧進洞引導)
                Text(statusLabel)
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(surface, in: Capsule())
                if isActive {
                    topAlertBanner
                        .padding(.horizontal, 16)
                        .padding(.top, 8)
                }

                Spacer()

                // 2. 懸浮儀表板 (左下角時速表，不遮擋中央車身位置與前方雷達光錐)
                HStack(alignment: .bottom) {
                    centralSpeedometer
                    Spacer()
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 10)

                // 3. 底部快捷操作列 (開始行車、模擬試駕、雪隧建議、設定)
                bottomControlsBar
                    .padding(.horizontal, 16)
                    .padding(.bottom, 20)
            }
        }
        .sheet(isPresented: $showSettings, onDismiss: { voiceEnabled = voiceEngine.isVoiceEnabled }) {
            SettingsView()
        }
        .sheet(isPresented: $showTunnelSheet) {
            NavigationView {
                ScrollView {
                    HsuehshanCardView()
                        .padding()
                }
                .navigationTitle("雪山隧道即時路況")
                .navigationBarItems(trailing: Button("關閉") { showTunnelSheet = false })
            }
        }
        .actionSheet(isPresented: $showSimSheet) {
            ActionSheet(
                title: Text("選擇實境模擬試駕路線"),
                message: Text("包含測速桿超速預警、通過解除音、道路施工封路、以及雪隧進洞前後切換驗證"),
                buttons: [
                    .default(Text("路線 1：台中環中路 (封閉施工 + 測速 60)")) { radarEngine.startDemoSimulation(scenarioIdx: 0) },
                    .default(Text("路線 2：五楊高架南下 (緩撞車 + 國道測速 100)")) { radarEngine.startDemoSimulation(scenarioIdx: 1) },
                    .default(Text("路線 3：西濱快速道路 (區間測速 80 + 單線管制)")) { radarEngine.startDemoSimulation(scenarioIdx: 2) },
                    .default(Text("路線 4：北宜公路 33K (經常出沒測速 40)")) { radarEngine.startDemoSimulation(scenarioIdx: 3) },
                    .default(Text("路線 5：雪山隧道南下 (進洞前建議 ➔ 進洞切換科技執法)")) { radarEngine.startDemoSimulation(scenarioIdx: 4) },
                    .default(Text("路線 6：雪山隧道北上 (進洞前建議 ➔ 進洞切換科技執法)")) { radarEngine.startDemoSimulation(scenarioIdx: 5) },
                    .cancel()
                ]
            )
        }
    }

    // MARK: - 頂部預警橫幅

    private var statusLabel: String {
        if radarEngine.isSimulating { return "模擬試駕" }
        if !locationManager.isAuthorized { return "尚未開啟定位" }
        if !isActive { return "定位已授權・待機" }
        if !locationManager.hasLocationFix { return "定位中" }
        return locationManager.hasPreciseLocation ? "行車監測中" : "概略定位・警示精度有限"
    }

    @ViewBuilder
    private var topAlertBanner: some View {
        let snap = radarEngine.snapshot

        if let advice = snap.tunnelLaneAdvice, advice.isApproachingEntrance {
            // 雪山隧道進洞前車道推薦橫幅
            HStack(spacing: 12) {
                Image(systemName: "tunnel")
                    .font(.system(size: 24, weight: .bold))
                    .foregroundColor(.green)

                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        Text(advice.hasLaneRecommendation ? "即將進入雪隧・推薦\(advice.recommendedLaneName)" : "雪隧・\(advice.unavailableMessage)")
                            .font(.headline)
                            .fontWeight(.bold)
                            .foregroundColor(.white)
                        Spacer()
                        Text("倒數 \(Int(advice.distanceToEntranceMeters))m")
                            .font(.subheadline)
                            .foregroundColor(.green)
                    }
                    Text("\(advice.reason)・雙白線請勿變換車道")
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.85))
                }
            }
            .padding(12)
            .background(Color.black.opacity(0.85))
            .cornerRadius(14)
            .overlay(
                RoundedRectangle(cornerRadius: 14)
                    .stroke(Color.green, lineWidth: 2)
            )
            .shadow(radius: 6)

        } else if let cam = snap.nearestCamera {
            // 測速照相預警橫幅
            HStack(spacing: 12) {
                // 類型標籤與速限紅圈
                ZStack {
                    Circle()
                        .fill(Color.white)
                        .frame(width: 44, height: 44)
                    Circle()
                        .stroke(Color.red, lineWidth: 4)
                        .frame(width: 44, height: 44)
                    Text("\(cam.camera.speedLimit)")
                        .font(.system(size: 20, weight: .black))
                        .foregroundColor(.black)
                }

                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        Text(snap.isOverspeed ? "\(cam.camera.type.label)・超速" : cam.camera.type.label)
                            .font(.headline)
                            .fontWeight(.bold)
                            .foregroundColor(.white)
                        Spacer()
                        Text("\(Int(cam.distanceMeters)) 公尺")
                            .font(.title3)
                            .fontWeight(.black)
                        .foregroundColor(snap.isOverspeed ? .white : .yellow)
                    }
                    Text(cam.camera.address)
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.8))
                        .lineLimit(1)
                }
            }
            .padding(12)
            .background(snap.isOverspeed ? Color.red.opacity(0.9) : Color.black.opacity(0.85))
            .cornerRadius(14)
            .overlay(
                RoundedRectangle(cornerRadius: 14)
                    .stroke(snap.isOverspeed ? Color.white : Color.red.opacity(0.6), lineWidth: snap.isOverspeed ? 2 : 1)
            )
            .shadow(color: snap.isOverspeed ? Color.red.opacity(0.8) : Color.black.opacity(0.4), radius: 8)

        } else if let ev = snap.nearestRoadEvent {
            // 道路施工/封閉預警橫幅
            HStack(spacing: 12) {
                Text(ev.event.severity.glyph)
                    .font(.system(size: 28))

                VStack(alignment: .leading, spacing: 2) {
                    HStack {
                        Text("\(ev.event.severity.label)・\(Int(ev.distanceMeters))m")
                            .font(.headline)
                            .fontWeight(.bold)
                            .foregroundColor(.white)
                        Spacer()
                    }
                    Text("\(ev.event.roadName)：\(ev.event.rawComment)")
                        .font(.caption)
                        .foregroundColor(.white.opacity(0.85))
                        .lineLimit(1)
                }
            }
            .padding(12)
            .background(Color.black.opacity(0.85))
            .cornerRadius(14)
            .overlay(
                RoundedRectangle(cornerRadius: 14)
                    .stroke(Color.orange, lineWidth: 1.5)
            )
            .shadow(radius: 6)
        }
    }

    // MARK: - 懸浮時速儀表板 (左下角精準微型化，不遮擋道路與車標)

    private var centralSpeedometer: some View {
        let snap = radarEngine.snapshot

        return VStack(spacing: 4) {
            ZStack {
                // 外圈時速光環
                Circle()
                    .stroke(snap.isOverspeed ? Color.red : Color.blue.opacity(0.45), lineWidth: 7)
                    .frame(width: 112, height: 112)
                    .background(Circle().fill(Color.black.opacity(0.85)))
                    .shadow(color: snap.isOverspeed ? Color.red : Color.blue.opacity(0.35), radius: 8)

                VStack(spacing: -2) {
                    Text(displayedSpeedText)
                        .font(.system(size: speedSize, weight: .black, design: .rounded)).monospacedDigit()
                        .foregroundColor(snap.isOverspeed ? .red : .white)

                    Text("km/h")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.gray)
                }

                // 右上角速限紅圈牌
                if let cam = snap.nearestCamera {
                    VStack {
                        HStack {
                            Spacer()
                            ZStack {
                                Circle().fill(Color.white).frame(width: 32, height: 32)
                                Circle().stroke(Color.red, lineWidth: 3).frame(width: 32, height: 32)
                                Text("\(cam.camera.speedLimit)")
                                    .font(.system(size: 14, weight: .black))
                                    .foregroundColor(.black)
                            }
                            .offset(x: 6, y: -6)
                        }
                        Spacer()
                    }
                    .frame(width: 112, height: 112)
                }
            }

            // 車頭方位角膠囊標籤
            HStack(spacing: 3) {
                Image(systemName: "location.north.line.fill")
                    .rotationEffect(.degrees(snap.bearingDeg))
                    .foregroundColor(.blue)
                    .font(.system(size: 10, weight: .bold))
                Text("\(snap.bearingLabel) \(Int(snap.bearingDeg))°")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundColor(.white)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(Color.black.opacity(0.75))
            .cornerRadius(10)
        }
    }

    private var displayedSpeedText: String {
        guard radarEngine.isSimulating || locationManager.hasLocationFix else { return "—" }
        return radarEngine.snapshot.displayedSpeedKmh.map { String($0) } ?? "—"
    }

    private func requestDrive() {
        if locationManager.isAuthorized {
            radarEngine.startDriving()
        } else {
            showLocationExplanation = true
        }
    }

    // MARK: - 底部快捷控制列

    private var bottomControlsBar: some View {
        VStack(spacing: 6) {
            if !isActive { parkedTools }
            HStack(spacing: 10) {
                Button {
                    voiceEnabled.toggle()
                    voiceEngine.isVoiceEnabled = voiceEnabled
                } label: {
                    Label(voiceEnabled ? "語音已開啟" : "語音已靜音",
                          systemImage: voiceEnabled ? "speaker.wave.2.fill" : "speaker.slash.fill")
                        .labelStyle(.iconOnly)
                        .frame(width: 44, height: 44)
                }
                driveButton
            }
        }
        .padding(8)
        .background(surface, in: RoundedRectangle(cornerRadius: 20))
    }

    private var parkedTools: some View {
        HStack(spacing: 16) {
            // 雪隧路況按鈕
            Button(action: { showTunnelSheet = true }) {
                Image(systemName: "tunnel")
                    .font(.system(size: 18, weight: .bold))
                    .frame(width: 44, height: 44)
                    .background(Color.black.opacity(0.8))
                    .foregroundColor(.white)
                    .clipShape(Circle())
            }
            .accessibilityLabel("雪隧路況")

            // 實境試駕模擬按鈕
            Button(action: { showSimSheet = true }) {
                Image(systemName: "gamecontroller.fill")
                    .font(.system(size: 18, weight: .bold))
                    .frame(width: 44, height: 44)
                    .background(radarEngine.isSimulating ? Color.orange : Color.black.opacity(0.8))
                    .foregroundColor(.white)
                    .clipShape(Circle())
            }
            .accessibilityLabel("模擬試駕")

            Button(action: { showSettings = true }) {
                Image(systemName: "gearshape.fill")
                    .font(.system(size: 18, weight: .bold))
                    .frame(width: 44, height: 44)
            }
            .accessibilityLabel("設定")
        }
    }

    private var driveButton: some View {
            // 開始 / 結束行車主按鈕
            Button(action: {
                if isActive {
                    radarEngine.stopDriving()
                } else {
                    requestDrive()
                }
            }) {
                HStack(spacing: 8) {
                    Image(systemName: isActive ? "stop.fill" : "play.fill")
                    Text(radarEngine.isSimulating ? "結束試駕" : isActive ? "結束行車" : "開始行車")
                        .fontWeight(.bold)
                }
                .frame(maxWidth: .infinity)
                .frame(minHeight: 48)
                .background(isActive ? Color(uiColor: .darkGray) : Color.blue)
                .foregroundColor(.white)
                .cornerRadius(24)
                .shadow(radius: 6)
            }

        .alert("啟用行車定位", isPresented: $showLocationExplanation) {
            Button("稍後", role: .cancel) {}
            if locationManager.authorizationStatus == .notDetermined {
                Button("繼續") {
                    awaitingLocation = true
                    locationManager.requestPermissions()
                }
            } else {
                Button("開啟系統設定") {
                    if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                }
            }
        } message: {
            Text("定位用來計算車速並辨識前方測速和施工。開啟精確位置可提高路段辨識度。")
        }
        .onChange(of: locationManager.authorizationStatus) { status in
            if awaitingLocation && status != .notDetermined {
                awaitingLocation = false
                if locationManager.isAuthorized { radarEngine.startDriving() }
            }
        }
    }
}
