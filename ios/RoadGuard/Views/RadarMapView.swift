import SwiftUI
import WebKit
import os

/// 整合 Leaflet.js 的 iOS 原生行車雷達電子地圖
public struct RadarMapView: UIViewRepresentable {
    @ObservedObject var radarEngine: RadarEngine = RadarEngine.shared
    @Environment(\.colorScheme) private var colorScheme

    public init(radarEngine: RadarEngine = RadarEngine.shared) {
        self.radarEngine = radarEngine
    }

    public func makeCoordinator() -> Coordinator {
        Coordinator(self)
    }

    public func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true

        let webView = WKWebView(frame: .zero, configuration: config)
        webView.isOpaque = false
        webView.backgroundColor = .clear
        webView.scrollView.isScrollEnabled = false
        webView.navigationDelegate = context.coordinator
        context.coordinator.webView = webView

        loadLeafletHtml(webView: webView)
        return webView
    }

    public func updateUIView(_ uiView: WKWebView, context: Context) {
        context.coordinator.updateAppearance(night: colorScheme == .dark)
        context.coordinator.pushSnapshot(radarEngine.snapshot)
    }

    private func loadLeafletHtml(webView: WKWebView) {
        guard let htmlUrl = Bundle.main.url(forResource: "radar_map", withExtension: "html"),
              let rawHtml = try? String(contentsOf: htmlUrl, encoding: .utf8) else {
            return
        }

        let css = (Bundle.main.url(forResource: "leaflet", withExtension: "css").flatMap { try? String(contentsOf: $0, encoding: .utf8) }) ?? ""
        let js = (Bundle.main.url(forResource: "leaflet", withExtension: "js").flatMap { try? String(contentsOf: $0, encoding: .utf8) }) ?? ""

        let fullHtml = rawHtml
            .replacingOccurrences(of: "/*LEAFLET_CSS*/", with: css)
            .replacingOccurrences(of: "/*LEAFLET_JS*/", with: js)

        webView.loadHTMLString(fullHtml, baseURL: URL(string: "https://roadguard.tw/"))
    }

    public final class Coordinator: NSObject, WKNavigationDelegate {
        var parent: RadarMapView
        weak var webView: WKWebView?
        private var isLoaded: Bool = false
        private var pendingSnapshot: RadarSnapshot?
        private var renderScheduled = false
        private var previousPayload: Data?
        private var nightMode: Bool?

        init(_ parent: RadarMapView) {
            self.parent = parent
        }

        public func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            let url = action.request.url
            let attribution = ["www.openstreetmap.org", "opendatacommons.org"]
            if action.navigationType == .linkActivated, let url, url.scheme == "https",
               let host = url.host, attribution.contains(host) {
                UIApplication.shared.open(url)
            }
            let initialPage = !isLoaded && action.targetFrame?.isMainFrame == true
                && (url?.absoluteString == "about:blank" || url?.absoluteString == "https://roadguard.tw/")
            decisionHandler(initialPage ? .allow : .cancel)
        }

        public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            isLoaded = true
            if let nightMode { applyAppearance(night: nightMode) }
            if let snap = pendingSnapshot {
                pendingSnapshot = nil
                pushSnapshot(snap)
            }
        }

        func updateAppearance(night: Bool) {
            guard nightMode != night else { return }
            nightMode = night
            if isLoaded { applyAppearance(night: night) }
        }

        private func applyAppearance(night: Bool) {
            webView?.evaluateJavaScript("window.setNight(\(night));", completionHandler: nil)
        }

        func pushSnapshot(_ snap: RadarSnapshot) {
            pendingSnapshot = snap
            guard isLoaded, !renderScheduled else { return }
            renderScheduled = true
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                guard let self else { return }
                self.renderScheduled = false
                guard let pending = self.pendingSnapshot else { return }
                self.pendingSnapshot = nil
                self.renderSnapshot(pending)
            }
        }

        private func renderSnapshot(_ snap: RadarSnapshot) {
            guard let webView else { return }

            // 組裝 JavaScript updateRadarMap 酬載（優先使用全地圖可見半徑實體標記，確保與路網 100% 精準對應）
            var camList: [[String: Any]] = []
            let camerasSource = !snap.mapVisibleCameras.isEmpty ? snap.mapVisibleCameras : snap.nearbyCameras.map { $0.camera }
            for c in camerasSource {
                let isHot = c.id == snap.nearestCamera?.camera.id
                camList.append([
                    "id": c.id,
                    "lat": c.lat,
                    "lng": c.lng,
                    "limit": c.speedLimit,
                    "type": c.type.label,
                    "address": c.address,
                    "direct": c.directText,
                    "interval": c.type == .interval,
                    "hotspot": c.type == .hotspot,
                    "hot": isHot,
                    "sig": "\(c.speedLimit)-\(isHot)-\(c.type.label)"
                ])
            }

            var evList: [[String: Any]] = []
            let eventsSource = !snap.mapVisibleEvents.isEmpty ? snap.mapVisibleEvents : snap.nearbyEvents.map { $0.event }
            for e in eventsSource {
                let sevKey: String
                switch e.severity {
                case .closure: sevKey = "CLOSURE"
                case .construction: sevKey = "CONSTRUCTION"
                case .hazard: sevKey = "HAZARD"
                case .congestion: sevKey = "CONGESTION"
                }
                let isHot = e.uid == snap.nearestRoadEvent?.event.uid
                evList.append([
                    "id": e.uid,
                    "lat": e.lat,
                    "lng": e.lng,
                    "road": e.roadName,
                    "severity": sevKey,
                    "label": e.severity.label,
                    "comment": e.rawComment,
                    "schedule": e.scheduleNote,
                    "hot": isHot,
                    "sig": "\(e.severity.label)-\(isHot)"
                ])
            }

            let payload: [String: Any] = [
                "lat": snap.lat,
                "lng": snap.lng,
                "speed": snap.speedKmh,
                "bearing": snap.bearingDeg,
                "cameras": camList,
                "events": evList
            ]

            guard let jsonData = try? JSONSerialization.data(withJSONObject: payload, options: .sortedKeys),
                  jsonData != previousPayload,
                  let jsonStr = String(data: jsonData, encoding: .utf8) else {
                return
            }

            previousPayload = jsonData
            os_signpost(.event, log: OSLog(subsystem: "tw.roadguard.aegis", category: .pointsOfInterest), name: "Map update")
            webView.evaluateJavaScript("window.updateRadarMap(\(jsonStr));", completionHandler: nil)
        }

        func recenter() {
            webView?.evaluateJavaScript("window.recenter();", completionHandler: nil)
        }
    }
}
