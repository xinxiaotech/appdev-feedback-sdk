// AppDevFeedback.swift
// Shake to send feedback to AppDev: a screenshot you can mark up, a few words or a voice note, device details.
// Replies from the developer come back as an alert (with a TestFlight build to install when there is one).
//
// Drop this one file into the app target (iOS 15+, UIKit; works in SwiftUI apps), then once at launch:
//     AppDevFeedback.start(key: "fb_...")
// No dependencies. Swift 5.9+ and Swift 6 strict concurrency.
// Voice notes need NSMicrophoneUsageDescription in the app's Info.plist; without it the Voice note pill is not shown.

import UIKit
import Network
import AVFoundation

// MARK: - Public API

@MainActor
public enum AppDevFeedback {
    /// Show an optional contact field on the sheet.
    public static var askContact = false
    /// Open the sheet when the phone is shaken.
    public static var shakeEnabled = true
    /// Offer a voice note on the sheet (also needs NSMicrophoneUsageDescription in the app's Info.plist).
    public static var voiceEnabled = true

    /// Call once at launch (App.init or application(_:didFinishLaunchingWithOptions:)).
    public static func start(key: String, server: URL = URL(string: "https://appdev.agent4.xyz")!) {
        self.key = key
        self.server = server
        guard !started else { return }
        started = true
        startedAt = Date()
        startNetworkMonitor()
        let center = NotificationCenter.default
        _ = center.addObserver(forName: .appDevFeedbackShake, object: nil, queue: .main) { _ in
            Task { @MainActor in if AppDevFeedback.shakeEnabled { AppDevFeedback.show() } }
        }
        _ = center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in
            Task { @MainActor in AppDevFeedback.becameActive() }
        }
        flushOutbox()
        if UIApplication.shared.applicationState == .active { becameActive() }
    }

    /// Open the feedback sheet now (a button, a launch argument). Does nothing if it is already open.
    public static func show() {
        guard started, !presenting, let window = keyWindow(),
              let top = presenter(from: window.rootViewController) else { return }
        let shot = screenshot(of: window)           // before presenting anything
        let device = deviceInfo(window: window, view: viewName(top))
        presenting = true
        let sheet = FeedbackViewController(image: shot, device: device, askContact: askContact, voice: voiceAvailable) { result in
            AppDevFeedback.sheetFinished(result, device: device)
        }
        currentSheet = sheet
        let nav = UINavigationController(rootViewController: sheet)
        nav.modalPresentationStyle = .fullScreen
        nav.isModalInPresentation = true
        top.present(nav, animated: true)
    }

    // MARK: State

    static var key = ""
    static var server = URL(string: "https://appdev.agent4.xyz")!
    static var started = false
    static var startedAt = Date()
    static var presenting = false
    static weak var currentSheet: FeedbackViewController?
    static var network = "unknown"
    static var monitor: NWPathMonitor?
    static var flushing = false
    static var inFlight = Set<String>()
    static var fetching = false
    static var lastFetch: Date?
    static var pollTask: Task<Void, Never>?
    static var pendingReplies: [Reply] = []
    static var shownReplyIDs = Set<String>()
    static var showingReply = false
    static var replyRetryScheduled = false

    static let tokenKey = "appdev.feedback.token"
    static let lastSeenKey = "appdev.feedback.repliesAfter"
    static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 30
        c.timeoutIntervalForResource = 30
        c.waitsForConnectivity = false
        return URLSession(configuration: c)
    }()

    /// 32 random hex chars, made once per install. It is how replies find this install.
    static var token: String {
        let d = UserDefaults.standard
        if let t = d.string(forKey: tokenKey), t.count == 32 { return t }
        var rng = SystemRandomNumberGenerator()
        let t = (0..<16).map { _ in String(format: "%02x", UInt8.random(in: .min ... .max, using: &rng)) }.joined()
        d.set(t, forKey: tokenKey)
        return t
    }

    static var lastSeen: Int64 {
        get { Int64(UserDefaults.standard.double(forKey: lastSeenKey)) }
        set { UserDefaults.standard.set(Double(newValue), forKey: lastSeenKey) }
    }

    static let sentKey = "appdev.feedback.sent"
    static var sentFeedback: [String: Double] {
        get { (UserDefaults.standard.dictionary(forKey: sentKey) as? [String: Double]) ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: sentKey) }
    }

    static func nowMs() -> Int64 { Int64((Date().timeIntervalSince1970 * 1000).rounded()) }

    /// Voice notes are offered only when asked for and the app declares the microphone (asking without the key crashes the app).
    static var voiceAvailable: Bool {
        voiceEnabled && Bundle.main.object(forInfoDictionaryKey: "NSMicrophoneUsageDescription") != nil
    }

    static func becameActive() {
        flushOutbox()
        if let last = lastFetch, Date().timeIntervalSince(last) < 10 { presentNextReply(); return }
        fetchReplies()
    }

    // MARK: Sheet result → send

    static func sheetFinished(_ result: FeedbackViewController.Result, device: Device) {
        let nav = currentSheet?.navigationController
        let done = {
            AppDevFeedback.presenting = false
            AppDevFeedback.presentNextReply()
        }
        if let nav { nav.dismiss(animated: true) { done() } } else { done() }
        guard case let .send(text, contact, jpeg, marked, voice, voiceSeconds) = result else { return }
        let report = Report(token: token, text: String(text.prefix(4000)),
                            screenshot: jpeg?.base64EncodedString(), marked: marked,
                            contact: contact, at: nowMs(), device: device,
                            voice: voice?.base64EncodedString(),
                            voiceSeconds: voice == nil ? nil : voiceSeconds.map { ($0 * 10).rounded() / 10 })
        guard let body = try? JSONEncoder().encode(report) else { return }
        let name = "\(report.at)-\(UUID().uuidString.prefix(8)).json"
        let file = outboxDir()?.appendingPathComponent(name)
        if let file { try? body.write(to: file, options: .atomic) }
        inFlight.insert(name)
        Task {
            let outcome = await post(body)
            inFlight.remove(name)
            switch outcome {
            case .sent:
                if let file { try? FileManager.default.removeItem(at: file) }
                banner(.sent, title: "Feedback sent", subtitle: "Thank you. A reply will show here.")
                startPolling()
            case .drop(let message):
                if let file { try? FileManager.default.removeItem(at: file) }
                banner(.failed, title: "Couldn\u{2019}t send", subtitle: message)
            case .retry:
                banner(file == nil ? .failed : .saved, title: file == nil ? "Couldn\u{2019}t send" : "Saved",
                       subtitle: file == nil ? "Try again later." : "It will be sent when you\u{2019}re back online.")
            }
        }
    }

    // MARK: Network

    enum Outcome { case sent, drop(String), retry }

    static var feedbackURL: URL { server.appendingPathComponent("feedback/v1").appendingPathComponent(key) }

    static func post(_ body: Data) async -> Outcome {
        var req = URLRequest(url: feedbackURL, timeoutInterval: 30)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = body
        do {
            let (data, response) = try await session.data(for: req)
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            if (200..<300).contains(code) {
                if let created = try? JSONDecoder().decode(Created.self, from: data) {
                    var sent = sentFeedback   // remember when each report was made, for "To your feedback from Tuesday"
                    sent[created.id] = Double((try? JSONDecoder().decode(MadeAt.self, from: body))?.at ?? nowMs())
                    if sent.count > 50, let oldest = sent.min(by: { $0.value < $1.value }) { sent[oldest.key] = nil }
                    sentFeedback = sent
                }
                return .sent
            }
            if code == 429 || code == 408 || code >= 500 || code == 0 { return .retry }
            let message = (try? JSONDecoder().decode(ErrorBody.self, from: data))?.error ?? "HTTP \(code)"
            return .drop(message)
        } catch {
            return .retry
        }
    }

    static func outboxDir() -> URL? {
        guard let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else { return nil }
        let dir = base.appendingPathComponent("AppDevFeedback/outbox", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// Retry what failed before (oldest first); stop at the first one that fails again.
    static func flushOutbox() {
        guard started, !flushing, let dir = outboxDir() else { return }
        let fm = FileManager.default
        var files = ((try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.pathExtension == "json" }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
        while files.count > 20 { try? fm.removeItem(at: files.removeFirst()) }   // keep the outbox small
        files.removeAll { inFlight.contains($0.lastPathComponent) }
        guard !files.isEmpty else { return }
        flushing = true
        Task {
            defer { AppDevFeedback.flushing = false }
            for file in files {
                let name = file.lastPathComponent
                guard let body = try? Data(contentsOf: file) else { try? fm.removeItem(at: file); continue }
                inFlight.insert(name)
                let outcome = await post(body)
                inFlight.remove(name)
                switch outcome {
                case .sent: try? fm.removeItem(at: file); startPolling()
                case .drop: try? fm.removeItem(at: file)
                case .retry: return
                }
            }
        }
    }

    // MARK: Replies

    static func fetchReplies() {
        guard started, !fetching else { return }
        var comps = URLComponents(url: feedbackURL.appendingPathComponent("replies"), resolvingAgainstBaseURL: false)
        comps?.queryItems = [URLQueryItem(name: "token", value: token),
                             URLQueryItem(name: "after", value: String(lastSeen))]
        guard let url = comps?.url else { return }
        fetching = true
        lastFetch = Date()
        Task {
            defer { AppDevFeedback.fetching = false }
            guard let result = try? await session.data(for: URLRequest(url: url, timeoutInterval: 30)),
                  (result.1 as? HTTPURLResponse)?.statusCode == 200,
                  let list = try? JSONDecoder().decode(ReplyList.self, from: result.0) else { return }
            let seen = lastSeen
            let queued = Set(pendingReplies.map(\.id))
            let fresh = list.replies
                .filter { Int64($0.at) > seen && !shownReplyIDs.contains($0.id) && !queued.contains($0.id) }
                .sorted { $0.at < $1.at }
            pendingReplies += fresh
            presentNextReply()
        }
    }

    /// While in the foreground, look for a reply every 60 s for 10 minutes after a send.
    static func startPolling() {
        pollTask?.cancel()
        let until = Date().addingTimeInterval(600)
        pollTask = Task {
            while Date() < until {
                try? await Task.sleep(nanoseconds: 60_000_000_000)
                if Task.isCancelled { return }
                if UIApplication.shared.applicationState == .active { fetchReplies() }
            }
        }
    }

    static func presentNextReply() {
        guard !showingReply, !presenting, let reply = pendingReplies.first else { return }
        guard UIApplication.shared.applicationState == .active, let window = keyWindow(),
              let top = presenter(from: window.rootViewController), !top.isBeingPresented, !top.isBeingDismissed else {
            if !replyRetryScheduled {   // no window yet (launch) or a transition: try again shortly
                replyRetryScheduled = true
                Task {
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    AppDevFeedback.replyRetryScheduled = false
                    AppDevFeedback.presentNextReply()
                }
            }
            return
        }
        pendingReplies.removeFirst()
        shownReplyIDs.insert(reply.id)
        lastSeen = max(lastSeen, Int64(reply.at))
        showingReply = true
        top.present(replyAlert(reply) {
            AppDevFeedback.showingReply = false
            AppDevFeedback.presentNextReply()
        }, animated: true)
    }

    // MARK: Capture and device details

    static func keyWindow() -> UIWindow? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let ordered = scenes.filter { $0.activationState == .foregroundActive } + scenes
        for scene in ordered {
            if let w = scene.windows.first(where: { $0.isKeyWindow }) { return w }
        }
        return ordered.first?.windows.first { !$0.isHidden }
    }

    /// The topmost presented view controller (what we present from).
    static func presenter(from root: UIViewController?) -> UIViewController? {
        var vc = root
        while let p = vc?.presentedViewController, !p.isBeingDismissed { vc = p }
        return vc
    }

    /// The class name of the screen the user is looking at, short.
    static func viewName(_ top: UIViewController) -> String {
        var vc = top
        while true {
            if let nav = vc as? UINavigationController, let t = nav.topViewController { vc = t; continue }
            if let tab = vc as? UITabBarController, let s = tab.selectedViewController { vc = s; continue }
            break
        }
        let full = String(describing: type(of: vc))
        func strip(_ s: Substring) -> String { String(s.split(separator: ".").last ?? s) }
        guard let lt = full.firstIndex(of: "<") else { return strip(Substring(full)) }
        let outer = strip(full[..<lt])
        let wrappers: Set<String> = ["ModifiedContent", "AnyView", "Optional", "TupleView", "Group", "NavigationStack", "SwiftUI", "LazyView", "RootModifier", "StaticIf", "EmptyView"]
        let inner = full[full.index(after: lt)...]
            .split(whereSeparator: { !($0.isLetter || $0.isNumber || $0 == "_" || $0 == ".") })
            .map { strip($0) }
            .first { !$0.hasPrefix("_") && !wrappers.contains($0) }
        // a SwiftUI screen is named by its view, not by the controller hosting it ("ContentView")
        if outer.hasSuffix("HostingController"), let inner { return inner }
        return inner.map { "\(outer)<\($0)>" } ?? outer
    }

    static func screenshot(of window: UIWindow) -> UIImage {
        UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
            _ = window.drawHierarchy(in: window.bounds, afterScreenUpdates: false)
        }
    }

    static func deviceInfo(window: UIWindow, view: String) -> Device {
        let info = Bundle.main.infoDictionary ?? [:]
        let dev = UIDevice.current
        let wasMonitoring = dev.isBatteryMonitoringEnabled
        dev.isBatteryMonitoringEnabled = true
        let level = dev.batteryLevel
        let state = dev.batteryState
        dev.isBatteryMonitoringEnabled = wasMonitoring
        let screen = window.windowScene?.screen ?? window.screen
        let free = (try? URL(fileURLWithPath: NSHomeDirectory())
            .resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?
            .volumeAvailableCapacityForImportantUsage
        let (model, simulator) = modelIdentifier()
        let landscape = window.windowScene?.interfaceOrientation.isLandscape ?? (window.bounds.width > window.bounds.height)
        return Device(
            platform: "ios", os: "iOS", osVersion: dev.systemVersion, model: model, simulator: simulator,
            appVersion: info["CFBundleShortVersionString"] as? String, build: info["CFBundleVersion"] as? String,
            bundleId: Bundle.main.bundleIdentifier, locale: Locale.current.identifier,
            languages: Array(Locale.preferredLanguages.prefix(3)), timeZone: TimeZone.current.identifier,
            screen: .init(width: Double(screen.bounds.width), height: Double(screen.bounds.height), scale: Double(screen.scale)),
            orientation: landscape ? "landscape" : "portrait",
            darkMode: window.traitCollection.userInterfaceStyle == .dark,
            textSize: UIApplication.shared.preferredContentSizeCategory.rawValue,
            lowPower: ProcessInfo.processInfo.isLowPowerModeEnabled,
            battery: level < 0 ? nil : (Double(level) * 100).rounded() / 100,
            charging: state == .unknown ? nil : (state == .charging || state == .full),
            freeDiskMB: free.map { Int($0 / 1_048_576) },
            memoryMB: Int(ProcessInfo.processInfo.physicalMemory / 1_048_576),
            network: network, installSource: installSource(), view: view,
            appSeconds: Int(Date().timeIntervalSince(startedAt)))
    }

    static func modelIdentifier() -> (String, Bool) {
        #if targetEnvironment(simulator)
        return (ProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"] ?? "simulator", true)
        #else
        var u = utsname()
        uname(&u)
        let machine = withUnsafeBytes(of: &u.machine) { raw in
            String(decoding: raw.prefix(while: { $0 != 0 }), as: UTF8.self)
        }
        return (machine, false)
        #endif
    }

    static func installSource() -> String {
        #if targetEnvironment(simulator)
        return "simulator"
        #elseif DEBUG
        return "debug"
        #else
        return Bundle.main.appStoreReceiptURL?.lastPathComponent == "sandboxReceipt" ? "testflight" : "appstore"
        #endif
    }

    static func startNetworkMonitor() {
        let m = NWPathMonitor()
        m.pathUpdateHandler = { path in
            let kind: String
            if path.status != .satisfied { kind = "none" }
            else if path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet) { kind = "wifi" }
            else if path.usesInterfaceType(.cellular) { kind = "cellular" }
            else { kind = "unknown" }
            Task { @MainActor in AppDevFeedback.network = kind }
        }
        m.start(queue: DispatchQueue(label: "appdev.feedback.network"))
        monitor = m
    }
}

extension Notification.Name {
    /// Posted by UIWindow when the device is shaken.
    public static let appDevFeedbackShake = Notification.Name("AppDevFeedbackShake")
}

extension UIWindow {
    open override func motionEnded(_ motion: UIEvent.EventSubtype, with event: UIEvent?) {
        super.motionEnded(motion, with: event)
        if motion == .motionShake {
            NotificationCenter.default.post(name: .appDevFeedbackShake, object: self)
        }
    }
}

// MARK: - Wire format (POST /feedback/v1/{key}, GET /feedback/v1/{key}/replies)

struct Report: Encodable {
    var token: String
    var text: String
    var screenshot: String?
    var marked: Bool
    var contact: String?
    var at: Int64
    var device: Device
    var voice: String?          // base64 .m4a (AAC-LC, mono, 22.05 kHz, 32 kbps), at most 120 s
    var voiceSeconds: Double?

    enum CodingKeys: String, CodingKey { case token, text, screenshot, marked, contact, at, device, voice, voiceSeconds }
    func encode(to encoder: Encoder) throws {   // nil is sent as null, not left out
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(token, forKey: .token)
        try c.encode(text, forKey: .text)
        try c.encode(screenshot, forKey: .screenshot)
        try c.encode(marked, forKey: .marked)
        try c.encode(contact, forKey: .contact)
        try c.encode(at, forKey: .at)
        try c.encode(device, forKey: .device)
        try c.encode(voice, forKey: .voice)
        try c.encode(voiceSeconds, forKey: .voiceSeconds)
    }
}

struct Device: Encodable {
    struct Screen: Encodable { var width: Double; var height: Double; var scale: Double }
    var platform: String, os: String, osVersion: String, model: String, simulator: Bool
    var appVersion: String?, build: String?, bundleId: String?
    var locale: String, languages: [String], timeZone: String
    var screen: Screen
    var orientation: String, darkMode: Bool, textSize: String, lowPower: Bool
    var battery: Double?, charging: Bool?, freeDiskMB: Int?, memoryMB: Int
    var network: String, installSource: String, view: String, appSeconds: Int

    enum CodingKeys: String, CodingKey {
        case platform, os, osVersion, model, simulator, appVersion, build, bundleId, locale, languages, timeZone,
             screen, orientation, darkMode, textSize, lowPower, battery, charging, freeDiskMB, memoryMB,
             network, installSource, view, appSeconds
    }
    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(platform, forKey: .platform); try c.encode(os, forKey: .os)
        try c.encode(osVersion, forKey: .osVersion); try c.encode(model, forKey: .model)
        try c.encode(simulator, forKey: .simulator); try c.encode(appVersion, forKey: .appVersion)
        try c.encode(build, forKey: .build); try c.encode(bundleId, forKey: .bundleId)
        try c.encode(locale, forKey: .locale); try c.encode(languages, forKey: .languages)
        try c.encode(timeZone, forKey: .timeZone); try c.encode(screen, forKey: .screen)
        try c.encode(orientation, forKey: .orientation); try c.encode(darkMode, forKey: .darkMode)
        try c.encode(textSize, forKey: .textSize); try c.encode(lowPower, forKey: .lowPower)
        try c.encode(battery, forKey: .battery); try c.encode(charging, forKey: .charging)
        try c.encode(freeDiskMB, forKey: .freeDiskMB); try c.encode(memoryMB, forKey: .memoryMB)
        try c.encode(network, forKey: .network); try c.encode(installSource, forKey: .installSource)
        try c.encode(view, forKey: .view); try c.encode(appSeconds, forKey: .appSeconds)
    }
}

struct ReplyList: Decodable { var replies: [Reply] }

struct Reply: Decodable {
    struct Build: Decodable { var platform: String?; var version: String?; var build: String?; var link: String? }
    var id: String
    var feedback: String?
    var number: Int?
    var text: String
    var at: Double
    var build: Build?
}

struct ErrorBody: Decodable { var error: String }
struct Created: Decodable { var id: String; var number: Int? }
struct MadeAt: Decodable { var at: Int64 }

// MARK: - UI (compose sheet, "What's sent", markup canvas, sent banner, reply alert). Look and copy live here only.

extension AppDevFeedback {
    /// The app's name as people see it.
    static var appName: String {
        let info = Bundle.main.infoDictionary ?? [:]
        return (info["CFBundleDisplayName"] as? String) ?? (info["CFBundleName"] as? String) ?? "this app"
    }

    static func replyAlert(_ reply: Reply, done: @escaping @MainActor () -> Void) -> UIAlertController {
        var from = "To your feedback"
        if let id = reply.feedback, let at = sentFeedback[id] {
            from += " from " + dayText(Date(timeIntervalSince1970: at / 1000))
        } else if let n = reply.number {
            from += " #\(n)"
        }
        let alert = UIAlertController(title: "The makers of \(appName) replied",
                                      message: "\(from)\n\n\(reply.text)", preferredStyle: .alert)
        if let link = reply.build?.link, let url = URL(string: link) {
            let install = UIAlertAction(title: "Install the Test Build", style: .default) { _ in
                UIApplication.shared.open(url)
                done()
            }
            alert.addAction(install)
            alert.addAction(UIAlertAction(title: "Later", style: .cancel) { _ in done() })
            alert.preferredAction = install
        } else {
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in done() })
        }
        return alert
    }

    /// A length as m:ss ("0:12", "2:00").
    static func clock(_ seconds: Double) -> String {
        let s = max(0, Int(seconds.rounded(.down)))
        return String(format: "%d:%02d", s / 60, s % 60)
    }

    /// "today", "yesterday", a weekday within the week, else a date.
    static func dayText(_ date: Date) -> String {
        let cal = Calendar.current
        if cal.isDateInToday(date) { return "today" }
        if cal.isDateInYesterday(date) { return "yesterday" }
        let f = DateFormatter()
        if let days = cal.dateComponents([.day], from: date, to: Date()).day, days < 7 {
            f.setLocalizedDateFormatFromTemplate("EEEE")
        } else {
            f.dateStyle = .medium
        }
        return f.string(from: date)
    }

    enum BannerKind { case sent, saved, failed }

    /// A pill at the top: icon, title, subtitle; goes away by itself.
    static func banner(_ kind: BannerKind, title: String, subtitle: String) {
        guard let window = keyWindow() else { return }
        let (symbol, color): (String, UIColor) = {
            switch kind {
            case .sent: return ("checkmark.circle.fill", .systemGreen)
            case .saved: return ("arrow.clockwise.circle.fill", .systemOrange)
            case .failed: return ("exclamationmark.circle.fill", .systemRed)
            }
        }()
        let pill = UIView()
        pill.backgroundColor = .secondarySystemGroupedBackground
        pill.layer.cornerRadius = 30
        pill.layer.shadowColor = UIColor.black.cgColor
        pill.layer.shadowOpacity = 0.16
        pill.layer.shadowRadius = 16
        pill.layer.shadowOffset = CGSize(width: 0, height: 6)
        pill.isUserInteractionEnabled = false
        pill.isAccessibilityElement = true
        pill.accessibilityLabel = "\(title). \(subtitle)"
        let icon = UIImageView(image: UIImage(systemName: symbol,
                                              withConfiguration: UIImage.SymbolConfiguration(pointSize: 26, weight: .semibold)))
        icon.tintColor = color
        icon.setContentHuggingPriority(.required, for: .horizontal)
        let titleLabel = UILabel()
        titleLabel.text = title
        titleLabel.font = .systemFont(ofSize: 15, weight: .semibold)
        titleLabel.textColor = .label
        let subtitleLabel = UILabel()
        subtitleLabel.text = subtitle
        subtitleLabel.font = .systemFont(ofSize: 13)
        subtitleLabel.textColor = .secondaryLabel
        subtitleLabel.numberOfLines = 2
        let texts = UIStackView(arrangedSubviews: [titleLabel, subtitleLabel])
        texts.axis = .vertical
        texts.spacing = 1
        let row = UIStackView(arrangedSubviews: [icon, texts])
        row.spacing = 12
        row.alignment = .center
        pill.addSubview(row)
        window.addSubview(pill)
        pill.translatesAutoresizingMaskIntoConstraints = false
        row.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            row.topAnchor.constraint(equalTo: pill.topAnchor, constant: 12),
            row.bottomAnchor.constraint(equalTo: pill.bottomAnchor, constant: -12),
            row.leadingAnchor.constraint(equalTo: pill.leadingAnchor, constant: 16),
            row.trailingAnchor.constraint(equalTo: pill.trailingAnchor, constant: -22),
            pill.heightAnchor.constraint(greaterThanOrEqualToConstant: 60),
            pill.centerXAnchor.constraint(equalTo: window.centerXAnchor),
            pill.topAnchor.constraint(equalTo: window.safeAreaLayoutGuide.topAnchor, constant: 6),
            pill.widthAnchor.constraint(lessThanOrEqualTo: window.widthAnchor, constant: -32),
        ])
        window.layoutIfNeeded()
        pill.transform = CGAffineTransform(translationX: 0, y: -24)
        pill.alpha = 0
        UIAccessibility.post(notification: .announcement, argument: pill.accessibilityLabel)
        UIView.animate(withDuration: 0.3, delay: 0, usingSpringWithDamping: 0.8, initialSpringVelocity: 0, options: [], animations: {
            pill.alpha = 1
            pill.transform = .identity
        }) { _ in
            UIView.animate(withDuration: 0.3, delay: 2.5, options: [], animations: {
                pill.alpha = 0
                pill.transform = CGAffineTransform(translationX: 0, y: -24)
            }) { _ in pill.removeFromSuperview() }
        }
    }
}

final class FeedbackViewController: UIViewController, UITextViewDelegate {
    enum Result { case cancel, send(text: String, contact: String?, jpeg: Data?, marked: Bool, voice: Data?, voiceSeconds: Double?) }

    let canvas: MarkupCanvas
    let device: Device
    let textView = UITextView()
    let placeholder = UILabel()
    let contactField: UITextField?
    let undoButton = UIButton(type: .system)
    let clearButton = UIButton(type: .system)
    let footnote = UITextView()
    let completion: (Result) -> Void
    private var finished = false
    private static let whatsSentURL = URL(string: "appdev-feedback:whats-sent")!

    // Voice note: one at a time, kept in a temp .m4a until the sheet closes.
    let voiceEnabled: Bool
    let recordButton = UIButton(type: .system)
    let playButton = UIButton(type: .system)
    let rerecordButton = UIButton(type: .system)
    let deleteButton = UIButton(type: .system)
    let micMessage = UILabel()
    private var recorder: AVAudioRecorder?
    private var recordingURL: URL?
    private var recordedTime: TimeInterval = 0
    private var player: AVAudioPlayer?
    private var playing = false
    private var voiceURL: URL?
    private var voiceSeconds: Double?
    private var voiceTicker: Task<Void, Never>?
    private var askingMic = false
    private var savedAudio: (category: AVAudioSession.Category, mode: AVAudioSession.Mode, options: AVAudioSession.CategoryOptions)?
    static let maxVoiceSeconds: TimeInterval = 120
    static let maxVoiceBytes = 2_000_000

    init(image: UIImage, device: Device, askContact: Bool, voice: Bool, completion: @escaping (Result) -> Void) {
        canvas = MarkupCanvas(image: image)
        self.device = device
        voiceEnabled = voice
        contactField = askContact ? UITextField() : nil
        self.completion = completion
        super.init(nibName: nil, bundle: nil)
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        title = "Send Feedback"
        view.backgroundColor = .systemGroupedBackground
        navigationItem.leftBarButtonItem = UIBarButtonItem(title: "Cancel", style: .plain, target: self, action: #selector(cancelTapped))
        navigationItem.rightBarButtonItem = UIBarButtonItem(title: "Send", style: .done, target: self, action: #selector(sendTapped))
        navigationItem.backButtonTitle = "Back"
        let bar = UINavigationBarAppearance()
        bar.configureWithTransparentBackground()
        bar.backgroundColor = .systemGroupedBackground
        bar.titleTextAttributes = [.font: UIFont.systemFont(ofSize: 17, weight: .semibold)]
        navigationItem.standardAppearance = bar
        navigationItem.scrollEdgeAppearance = bar

        let hint = label("Draw on the screen to point at it", size: 13, color: .secondaryLabel)
        hint.textAlignment = .center

        // The screenshot: a card the size of the image's aspect, centred in whatever height is left.
        let stage = UIView()
        let card = UIView()
        card.layer.shadowColor = UIColor.black.cgColor
        card.layer.shadowOpacity = 0.14
        card.layer.shadowRadius = 14
        card.layer.shadowOffset = CGSize(width: 0, height: 4)
        canvas.layer.cornerRadius = 22
        canvas.layer.cornerCurve = .continuous
        canvas.clipsToBounds = true
        canvas.onBegin = { [weak self] in self?.view.endEditing(true) }
        canvas.onChange = { [weak self] in self?.updateButtons() }
        stage.addSubview(card)
        card.addSubview(canvas)
        for v in [card, canvas] { v.translatesAutoresizingMaskIntoConstraints = false }
        let size = canvas.image.size
        let aspect = size.height > 0 ? size.width / size.height : 0.46
        let fill = card.heightAnchor.constraint(equalTo: stage.heightAnchor)
        fill.priority = .defaultHigh
        let cardConstraints = [   // activated once the stage is in the view
            card.centerXAnchor.constraint(equalTo: stage.centerXAnchor),
            card.centerYAnchor.constraint(equalTo: stage.centerYAnchor),
            card.widthAnchor.constraint(equalTo: card.heightAnchor, multiplier: aspect),
            card.heightAnchor.constraint(lessThanOrEqualTo: stage.heightAnchor),
            card.widthAnchor.constraint(lessThanOrEqualTo: view.widthAnchor, multiplier: 0.57),
            fill,
            canvas.topAnchor.constraint(equalTo: card.topAnchor),
            canvas.bottomAnchor.constraint(equalTo: card.bottomAnchor),
            canvas.leadingAnchor.constraint(equalTo: card.leadingAnchor),
            canvas.trailingAnchor.constraint(equalTo: card.trailingAnchor),
        ]

        pill(undoButton, title: nil, symbol: "arrow.uturn.backward", action: #selector(undoTapped))
        undoButton.accessibilityLabel = "Undo"
        pill(clearButton, title: "Clear", symbol: nil, action: #selector(clearTapped))
        let tools = UIStackView(arrangedSubviews: [undoButton, clearButton])
        tools.spacing = 12
        let toolsRow = UIView()
        toolsRow.addSubview(tools)
        tools.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            tools.centerXAnchor.constraint(equalTo: toolsRow.centerXAnchor),
            tools.topAnchor.constraint(equalTo: toolsRow.topAnchor),
            tools.bottomAnchor.constraint(equalTo: toolsRow.bottomAnchor),
            undoButton.widthAnchor.constraint(equalToConstant: 56),
            clearButton.widthAnchor.constraint(greaterThanOrEqualToConstant: 88),
        ])

        textView.font = .preferredFont(forTextStyle: .body)
        textView.adjustsFontForContentSizeCategory = true
        textView.backgroundColor = .secondarySystemGroupedBackground
        textView.layer.cornerRadius = 10
        textView.layer.cornerCurve = .continuous
        textView.textContainerInset = UIEdgeInsets(top: 12, left: 8, bottom: 12, right: 8)
        textView.isScrollEnabled = true
        textView.delegate = self
        textView.accessibilityLabel = "What happened?"
        placeholder.text = "What happened?"
        placeholder.font = textView.font
        placeholder.adjustsFontForContentSizeCategory = true
        placeholder.textColor = .placeholderText
        textView.addSubview(placeholder)
        placeholder.translatesAutoresizingMaskIntoConstraints = false

        let with = voiceEnabled ? "this screen, your voice note if you record one," : "this screen"
        let note = NSMutableAttributedString(
            string: "Goes to the makers of \(AppDevFeedback.appName) with \(with) and your device details. No account needed. ",
            attributes: [.font: UIFont.systemFont(ofSize: 13), .foregroundColor: UIColor.secondaryLabel])
        note.append(NSAttributedString(string: "What\u{2019}s sent",
                                       attributes: [.font: UIFont.systemFont(ofSize: 13), .link: Self.whatsSentURL]))
        footnote.attributedText = note
        footnote.linkTextAttributes = [.foregroundColor: view.tintColor ?? UIColor.systemBlue]
        footnote.isEditable = false
        footnote.isScrollEnabled = false
        footnote.backgroundColor = .clear
        footnote.textContainerInset = .zero
        footnote.textContainer.lineFragmentPadding = 0
        footnote.delegate = self

        let via = label("via AppDev", size: 11, color: .secondaryLabel)
        via.textAlignment = .center

        var rows: [UIView] = [hint, stage, toolsRow, textView]
        if voiceEnabled {
            pill(recordButton, title: "Voice note", symbol: "mic", action: #selector(recordTapped))
            pill(playButton, title: "Voice note", symbol: "play.fill", action: #selector(playTapped))
            pill(rerecordButton, title: nil, symbol: "mic", action: #selector(recordTapped))
            rerecordButton.accessibilityLabel = "Record again"
            pill(deleteButton, title: nil, symbol: "trash", action: #selector(deleteVoiceTapped))
            deleteButton.accessibilityLabel = "Delete voice note"
            let voiceRow = UIStackView(arrangedSubviews: [recordButton, playButton, rerecordButton, deleteButton])
            voiceRow.spacing = 12
            let voiceBox = UIView()
            voiceBox.addSubview(voiceRow)
            voiceRow.translatesAutoresizingMaskIntoConstraints = false
            NSLayoutConstraint.activate([
                voiceRow.topAnchor.constraint(equalTo: voiceBox.topAnchor),
                voiceRow.bottomAnchor.constraint(equalTo: voiceBox.bottomAnchor),
                voiceRow.leadingAnchor.constraint(equalTo: voiceBox.leadingAnchor),
                voiceRow.trailingAnchor.constraint(lessThanOrEqualTo: voiceBox.trailingAnchor),
                rerecordButton.widthAnchor.constraint(equalToConstant: 56),
                deleteButton.widthAnchor.constraint(equalToConstant: 56),
            ])
            micMessage.text = "To record a voice note, allow the microphone for \(AppDevFeedback.appName) in Settings."
            micMessage.font = .systemFont(ofSize: 13)
            micMessage.textColor = .secondaryLabel
            micMessage.numberOfLines = 0
            micMessage.isHidden = true
            rows += [voiceBox, micMessage]
            updateVoice()
        }
        if let contactField {
            contactField.placeholder = "Email or name (optional)"
            contactField.backgroundColor = .secondarySystemGroupedBackground
            contactField.layer.cornerRadius = 10
            contactField.leftView = UIView(frame: CGRect(x: 0, y: 0, width: 12, height: 1))
            contactField.leftViewMode = .always
            contactField.autocapitalizationType = .none
            contactField.autocorrectionType = .no
            contactField.textContentType = .emailAddress
            contactField.keyboardType = .emailAddress
            contactField.heightAnchor.constraint(equalToConstant: 44).isActive = true
            rows.append(contactField)
        }
        rows += [footnote, via]
        let stack = UIStackView(arrangedSubviews: rows)
        stack.axis = .vertical
        stack.spacing = 12
        stack.setCustomSpacing(8, after: hint)
        stack.setCustomSpacing(14, after: stage)
        view.addSubview(stack)
        stack.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate(cardConstraints + [
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 4),
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            stack.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor, constant: -6),
            stage.heightAnchor.constraint(greaterThanOrEqualToConstant: 120),
            textView.heightAnchor.constraint(greaterThanOrEqualToConstant: 72),
            textView.heightAnchor.constraint(lessThanOrEqualToConstant: 120),
            placeholder.topAnchor.constraint(equalTo: textView.topAnchor, constant: 12),
            placeholder.leadingAnchor.constraint(equalTo: textView.leadingAnchor, constant: 13),
        ])
        updateButtons()
    }

    private func label(_ text: String, size: CGFloat, color: UIColor) -> UILabel {
        let l = UILabel()
        l.text = text
        l.font = .systemFont(ofSize: size)
        l.textColor = color
        l.numberOfLines = 0
        return l
    }

    private func pill(_ button: UIButton, title: String?, symbol: String?, action: Selector) {
        var config = UIButton.Configuration.filled()
        config.baseBackgroundColor = .secondarySystemGroupedBackground
        config.baseForegroundColor = .label
        config.cornerStyle = .capsule
        config.title = title
        if let symbol {
            config.image = UIImage(systemName: symbol, withConfiguration: UIImage.SymbolConfiguration(pointSize: 15, weight: .semibold))
        }
        config.imagePadding = 6
        config.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 18, bottom: 0, trailing: 18)
        button.configuration = config
        button.addTarget(self, action: action, for: .touchUpInside)
        button.heightAnchor.constraint(equalToConstant: 44).isActive = true
    }

    func updateButtons() {
        let marked = !canvas.strokes.isEmpty
        undoButton.isEnabled = marked
        clearButton.isEnabled = marked
        placeholder.isHidden = !textView.text.isEmpty
        let hasText = !textView.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let hasVoice = voiceURL != nil || recorder != nil
        navigationItem.rightBarButtonItem?.isEnabled = hasText || marked || hasVoice
    }

    func textViewDidChange(_ textView: UITextView) { updateButtons() }

    func textView(_ textView: UITextView, shouldInteractWith URL: URL, in characterRange: NSRange,
                  interaction: UITextItemInteraction) -> Bool {
        if URL == Self.whatsSentURL { showWhatsSent() }
        return false
    }

    func showWhatsSent() {
        view.endEditing(true)
        navigationController?.pushViewController(WhatsSentViewController(device: device, voiceSeconds: voiceSeconds), animated: true)
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        // closed some other way than Send/Cancel: nothing keeps recording or playing, no file is left behind
        if isBeingDismissed || navigationController?.isBeingDismissed == true || navigationController?.presentingViewController == nil {
            discardVoice()
        }
    }

    @objc func undoTapped() { canvas.undo() }
    @objc func clearTapped() { canvas.clear() }

    @objc func cancelTapped() {
        guard !finished else { return }
        finished = true
        view.endEditing(true)
        discardVoice()
        completion(.cancel)
    }

    @objc func sendTapped() {
        guard !finished else { return }
        if recorder != nil { stopRecording() }   // Send while recording keeps what was said
        stopPlayback()
        let text = textView.text.trimmingCharacters(in: .whitespacesAndNewlines)
        let voice = voiceURL.flatMap { try? Data(contentsOf: $0) }.flatMap { $0.count < Self.maxVoiceBytes ? $0 : nil }
        if text.isEmpty && canvas.strokes.isEmpty && voice == nil { textView.becomeFirstResponder(); return }
        finished = true
        view.endEditing(true)
        let seconds = voiceSeconds
        discardVoice()
        let contact = contactField?.text?.trimmingCharacters(in: .whitespacesAndNewlines)
        let jpeg = canvas.composite(maxPixels: 2000).jpegData(compressionQuality: 0.8)
        completion(.send(text: text, contact: (contact?.isEmpty ?? true) ? nil : contact,
                         jpeg: jpeg, marked: !canvas.strokes.isEmpty,
                         voice: voice, voiceSeconds: voice == nil ? nil : seconds))
    }

    // MARK: Voice note

    @objc func recordTapped() {
        if recorder != nil { stopRecording(); return }
        guard !finished, !askingMic else { return }
        view.endEditing(true)
        switch Self.micPermission() {
        case .granted: startRecording()
        case .denied: micMessage.isHidden = false
        case .undetermined:
            askingMic = true
            Task { [weak self] in
                let granted = await FeedbackViewController.requestMic()
                guard let self else { return }
                self.askingMic = false
                if granted { self.startRecording() } else { self.micMessage.isHidden = false }
            }
        }
    }

    @objc func playTapped() {
        guard let url = voiceURL, recorder == nil else { return }
        if let player, playing {
            player.pause()
            playing = false
            endAudio()
            updateVoice()
            return
        }
        let p = player ?? (try? AVAudioPlayer(contentsOf: url))
        if let p, (try? beginAudio()) != nil, p.play() {
            player = p
            playing = true
            startVoiceTicker()
        } else {
            stopPlayback()
        }
        updateVoice()
    }

    @objc func deleteVoiceTapped() {
        stopPlayback()
        removeVoiceFile()
        updateVoice()
        updateButtons()
    }

    private func startRecording() {
        guard !finished, recorder == nil else { return }
        stopPlayback()
        micMessage.isHidden = true
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("appdev-voice-\(UUID().uuidString).m4a")
        let settings: [String: Any] = [   // AAC-LC in .m4a, mono, 22.05 kHz, 32 kbps: about 240 KB a minute
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: 22_050.0,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 32_000,
        ]
        do {
            try beginAudio()
            let r = try AVAudioRecorder(url: url, settings: settings)
            guard r.record(forDuration: Self.maxVoiceSeconds) else { throw CocoaError(.fileWriteUnknown) }
            recorder = r
            recordingURL = url
            recordedTime = 0
        } catch {
            endAudio()
            try? FileManager.default.removeItem(at: url)
            return
        }
        UIAccessibility.post(notification: .announcement, argument: "Recording")
        startVoiceTicker()
        updateVoice()
        updateButtons()
    }

    /// Stop and keep the recording (it replaces the note there was); notes under half a second are dropped.
    private func stopRecording() {
        guard let r = recorder else { return }
        if r.isRecording { recordedTime = r.currentTime }
        r.stop()
        recorder = nil
        endAudio()
        guard let url = recordingURL else { updateVoice(); updateButtons(); return }
        recordingURL = nil
        let length = min((try? AVAudioPlayer(contentsOf: url))?.duration ?? recordedTime, Self.maxVoiceSeconds)
        let bytes = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.intValue ?? 0
        if length >= 0.5, bytes > 0, bytes < Self.maxVoiceBytes {
            removeVoiceFile()
            voiceURL = url
            voiceSeconds = length
        } else {
            try? FileManager.default.removeItem(at: url)
        }
        updateVoice()
        updateButtons()
    }

    private func stopPlayback() {
        player?.stop()
        player = nil
        if playing { playing = false; endAudio() }
    }

    private func removeVoiceFile() {
        if let voiceURL { try? FileManager.default.removeItem(at: voiceURL) }
        voiceURL = nil
        voiceSeconds = nil
    }

    /// Stop everything and delete the temp files (the sheet is closing).
    private func discardVoice() {
        voiceTicker?.cancel()
        voiceTicker = nil
        if let r = recorder { r.stop(); recorder = nil }
        if let recordingURL { try? FileManager.default.removeItem(at: recordingURL) }
        recordingURL = nil
        stopPlayback()
        removeVoiceFile()
        endAudio()
    }

    private func startVoiceTicker() {
        guard voiceTicker == nil else { return }
        voiceTicker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 200_000_000)
                guard let self, !Task.isCancelled else { return }
                if !self.voiceTick() { self.voiceTicker = nil; return }
            }
        }
    }

    /// Elapsed time, the 120 s cap, the end of playback. False when there is nothing left to watch.
    private func voiceTick() -> Bool {
        if let r = recorder {
            if r.isRecording {
                recordedTime = r.currentTime
                if recordedTime < Self.maxVoiceSeconds - 0.1 { updateVoice(); return true }
            }
            stopRecording()   // the cap, or an interruption (a call) stopped it
            return false
        }
        if let player, playing {
            if player.isPlaying { return true }
            stopPlayback()
            updateVoice()
        }
        return false
    }

    private func updateVoice() {
        guard voiceEnabled else { return }
        func set(_ button: UIButton, title: String?, image: UIImage?) {
            var c = button.configuration
            c?.title = title
            c?.image = image
            UIView.performWithoutAnimation {
                button.configuration = c
                button.layoutIfNeeded()
            }
        }
        func symbol(_ name: String, size: CGFloat = 15) -> UIImage? {
            UIImage(systemName: name, withConfiguration: UIImage.SymbolConfiguration(pointSize: size, weight: .semibold))
        }
        let recording = recorder != nil
        let recorded = !recording && voiceURL != nil
        recordButton.isHidden = recorded
        playButton.isHidden = !recorded
        rerecordButton.isHidden = !recorded
        deleteButton.isHidden = !recorded
        if recording {
            let dot = symbol("circle.fill", size: 11)?.withTintColor(.systemRed, renderingMode: .alwaysOriginal)
            set(recordButton, title: "\(AppDevFeedback.clock(recordedTime))  Stop", image: dot)
            recordButton.accessibilityLabel = "Recording, \(AppDevFeedback.clock(recordedTime)). Stop"
        } else {
            set(recordButton, title: "Voice note", image: symbol("mic"))
            recordButton.accessibilityLabel = "Record a voice note"
        }
        if recorded {
            let length = AppDevFeedback.clock(voiceSeconds ?? 0)
            set(playButton, title: "Voice note \(length)", image: symbol(playing ? "pause.fill" : "play.fill"))
            playButton.accessibilityLabel = (playing ? "Pause" : "Play") + " voice note, \(length)"
        }
    }

    private func beginAudio() throws {
        let session = AVAudioSession.sharedInstance()
        if savedAudio == nil { savedAudio = (session.category, session.mode, session.categoryOptions) }
        try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
        try session.setActive(true)
    }

    /// Give the audio session back as the app had it.
    private func endAudio() {
        guard let saved = savedAudio else { return }
        savedAudio = nil
        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        try? session.setCategory(saved.category, mode: saved.mode, options: saved.options)
    }

    enum MicPermission { case granted, denied, undetermined }

    nonisolated static func micPermission() -> MicPermission {
        if #available(iOS 17.0, *) {
            switch AVAudioApplication.shared.recordPermission {
            case .granted: return .granted
            case .denied: return .denied
            default: return .undetermined
            }
        }
        switch AVAudioSession.sharedInstance().recordPermission {
        case .granted: return .granted
        case .denied: return .denied
        default: return .undetermined
        }
    }

    /// The system prompt (the completion comes on another queue, so it is not main-actor code).
    nonisolated static func requestMic() async -> Bool {
        if #available(iOS 17.0, *) { return await AVAudioApplication.requestRecordPermission() }
        return await withCheckedContinuation { (done: CheckedContinuation<Bool, Never>) in
            AVAudioSession.sharedInstance().requestRecordPermission { @Sendable granted in done.resume(returning: granted) }
        }
    }
}

/// What goes with a report, in words, with the real values.
final class WhatsSentViewController: UITableViewController {
    let sections: [(title: String, rows: [(String, String)], footer: String?)]
    let intro: String

    init(device d: Device, voiceSeconds: Double? = nil) {
        let app = AppDevFeedback.appName
        let words = voiceSeconds == nil ? "your words" : "your words, your voice note"
        intro = "With \(words) and the marked screen, these go to the makers of \(app) so they can find the problem. Never your name, contacts, location or anything else on the phone."
        let lang = Locale.current.localizedString(forIdentifier: d.locale) ?? d.locale
        let network = ["wifi": "Wi-Fi", "cellular": "Cellular", "none": "Offline"][d.network] ?? "Unknown"
        var power = d.battery.map { "\(Int(($0 * 100).rounded()))%" + (d.charging == true ? " charging" : "") } ?? "Unknown"
        if d.lowPower { power += ", Low Power" }
        let storage = d.freeDiskMB.map { ByteCountFormatter.string(fromByteCount: Int64($0) * 1_048_576, countStyle: .file) + " free" } ?? "Unknown"
        let source = ["testflight": "TestFlight", "appstore": "App Store", "simulator": "Simulator", "debug": "Xcode"][d.installSource] ?? d.installSource
        let version = [d.appVersion, d.build.map { "(\($0))" }].compactMap { $0 }.joined(separator: " ")
        let scale = d.screen.scale == d.screen.scale.rounded() ? String(Int(d.screen.scale)) : String(d.screen.scale)
        let screen = "\(Int(d.screen.width)) \u{00D7} \(Int(d.screen.height)) pt @\(scale)x, \(d.orientation)"
        let text = (Self.textSizes[d.textSize] ?? d.textSize) + ", " + (d.darkMode ? "Dark" : "Light")
        var voice: [(title: String, rows: [(String, String)], footer: String?)] = []
        if let voiceSeconds {
            voice = [("Your voice note", [("Length", AppDevFeedback.clock(voiceSeconds))],
                      "The recording goes with the report as an audio file.")]
        }
        sections = voice + [
            ("This phone", [("Model", Self.modelName(d.model, simulator: d.simulator)),
                            ("iOS", d.osVersion),
                            ("Language and region", "\(lang), \(d.timeZone)"),
                            ("Network", network),
                            ("Battery, storage", "\(power), \(storage)")], nil),
            ("The app", [("Version", version.isEmpty ? "Unknown" : version),
                         ("Installed from", source),
                         ("Screen", screen),
                         ("Text size, appearance", text),
                         ("Where you were", d.view)], nil),
            ("Replies", [], "When the makers answer, or have a test build with a fix, it shows here in \(app) the next time you open it."),
        ]
        super.init(style: .insetGrouped)
        title = "What\u{2019}s Sent"
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        tableView.allowsSelection = false
        let header = UILabel()
        header.text = intro
        header.font = .preferredFont(forTextStyle: .subheadline)
        header.textColor = .secondaryLabel
        header.numberOfLines = 0
        let wrap = UIView()
        wrap.addSubview(header)
        header.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            header.topAnchor.constraint(equalTo: wrap.topAnchor, constant: 8),
            header.bottomAnchor.constraint(equalTo: wrap.bottomAnchor, constant: -4),
            header.leadingAnchor.constraint(equalTo: wrap.layoutMarginsGuide.leadingAnchor, constant: 4),
            header.trailingAnchor.constraint(equalTo: wrap.layoutMarginsGuide.trailingAnchor, constant: -4),
        ])
        tableView.tableHeaderView = wrap
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard let header = tableView.tableHeaderView else { return }
        let size = header.systemLayoutSizeFitting(CGSize(width: tableView.bounds.width, height: 0),
                                                  withHorizontalFittingPriority: .required, verticalFittingPriority: .fittingSizeLevel)
        if header.frame.height != size.height {
            header.frame.size = CGSize(width: tableView.bounds.width, height: size.height)
            tableView.tableHeaderView = header
        }
    }

    override func numberOfSections(in tableView: UITableView) -> Int { sections.count }
    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { sections[section].rows.count }
    override func tableView(_ tableView: UITableView, titleForHeaderInSection section: Int) -> String? { sections[section].title }
    override func tableView(_ tableView: UITableView, titleForFooterInSection section: Int) -> String? { sections[section].footer }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        let cell = tableView.dequeueReusableCell(withIdentifier: "row") ?? UITableViewCell(style: .value1, reuseIdentifier: "row")
        let (name, value) = sections[indexPath.section].rows[indexPath.row]
        var content = UIListContentConfiguration.valueCell()
        content.text = name
        content.secondaryText = value
        content.prefersSideBySideTextAndSecondaryText = true
        cell.contentConfiguration = content
        return cell
    }

    static let textSizes: [String: String] = [
        "UICTContentSizeCategoryXS": "Extra Small", "UICTContentSizeCategoryS": "Small",
        "UICTContentSizeCategoryM": "Medium", "UICTContentSizeCategoryL": "Default",
        "UICTContentSizeCategoryXL": "Large", "UICTContentSizeCategoryXXL": "Extra Large",
        "UICTContentSizeCategoryXXXL": "Extra Extra Large",
        "UICTContentSizeCategoryAccessibilityM": "Accessibility M", "UICTContentSizeCategoryAccessibilityL": "Accessibility L",
        "UICTContentSizeCategoryAccessibilityXL": "Accessibility XL", "UICTContentSizeCategoryAccessibilityXXL": "Accessibility XXL",
        "UICTContentSizeCategoryAccessibilityXXXL": "Accessibility XXXL",
    ]

    /// Marketing names for common identifiers; the identifier itself otherwise.
    static func modelName(_ id: String, simulator: Bool) -> String {
        let names: [String: String] = [
            "iPhone12,1": "iPhone 11", "iPhone12,3": "iPhone 11 Pro", "iPhone12,5": "iPhone 11 Pro Max", "iPhone12,8": "iPhone SE (2nd generation)",
            "iPhone13,1": "iPhone 12 mini", "iPhone13,2": "iPhone 12", "iPhone13,3": "iPhone 12 Pro", "iPhone13,4": "iPhone 12 Pro Max",
            "iPhone14,4": "iPhone 13 mini", "iPhone14,5": "iPhone 13", "iPhone14,2": "iPhone 13 Pro", "iPhone14,3": "iPhone 13 Pro Max",
            "iPhone14,6": "iPhone SE (3rd generation)", "iPhone14,7": "iPhone 14", "iPhone14,8": "iPhone 14 Plus",
            "iPhone15,2": "iPhone 14 Pro", "iPhone15,3": "iPhone 14 Pro Max", "iPhone15,4": "iPhone 15", "iPhone15,5": "iPhone 15 Plus",
            "iPhone16,1": "iPhone 15 Pro", "iPhone16,2": "iPhone 15 Pro Max", "iPhone17,3": "iPhone 16", "iPhone17,4": "iPhone 16 Plus",
            "iPhone17,1": "iPhone 16 Pro", "iPhone17,2": "iPhone 16 Pro Max", "iPhone17,5": "iPhone 16e",
            "iPhone18,3": "iPhone 17", "iPhone18,1": "iPhone 17 Pro", "iPhone18,2": "iPhone 17 Pro Max", "iPhone18,4": "iPhone Air",
        ]
        if simulator, let name = ProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] { return "\(name) (Simulator)" }
        return names[id] ?? id
    }
}

/// The screenshot, filling its bounds, with red finger strokes kept in image coordinates.
final class MarkupCanvas: UIView {
    struct Stroke { var points: [CGPoint]; var width: CGFloat }
    static let screenWidth: CGFloat = 4   // stroke width on screen, in points

    let image: UIImage
    private(set) var strokes: [Stroke] = []
    var onBegin: (() -> Void)?
    var onChange: (() -> Void)?

    init(image: UIImage) {
        self.image = image
        super.init(frame: .zero)
        contentMode = .redraw
        backgroundColor = .secondarySystemGroupedBackground
        isMultipleTouchEnabled = false
        isAccessibilityElement = true
        accessibilityLabel = "Screenshot. Draw on it to point at something."
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func layoutSubviews() {
        super.layoutSubviews()
        layer.borderWidth = 1 / max(traitCollection.displayScale, 1)
        layer.borderColor = UIColor.separator.resolvedColor(with: traitCollection).cgColor
    }

    var fitRect: CGRect {
        guard image.size.width > 0, image.size.height > 0, bounds.width > 0, bounds.height > 0 else { return .zero }
        let s = min(bounds.width / image.size.width, bounds.height / image.size.height)
        let w = image.size.width * s, h = image.size.height * s
        return CGRect(x: (bounds.width - w) / 2, y: (bounds.height - h) / 2, width: w, height: h)
    }

    func toImage(_ p: CGPoint) -> CGPoint {
        let r = fitRect
        let s = image.size.width / max(r.width, 1)
        return CGPoint(x: min(max((p.x - r.minX) * s, 0), image.size.width),
                       y: min(max((p.y - r.minY) * s, 0), image.size.height))
    }

    func begin(at p: CGPoint) {
        let r = fitRect
        guard r.width > 0 else { return }
        strokes.append(Stroke(points: [toImage(p)], width: Self.screenWidth * image.size.width / r.width))
        setNeedsDisplay()
        onChange?()
    }

    func extend(to p: CGPoint) {
        guard !strokes.isEmpty else { return }
        strokes[strokes.count - 1].points.append(toImage(p))
        setNeedsDisplay()
    }

    func undo() { if !strokes.isEmpty { strokes.removeLast(); setNeedsDisplay(); onChange?() } }
    func clear() { strokes.removeAll(); setNeedsDisplay(); onChange?() }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        onBegin?()
        if let t = touches.first { begin(at: t.location(in: self)) }
    }
    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let t = touches.first else { return }
        for c in event?.coalescedTouches(for: t) ?? [t] { extend(to: c.location(in: self)) }
    }

    override func draw(_ rect: CGRect) {
        let r = fitRect
        guard r.width > 0, let ctx = UIGraphicsGetCurrentContext() else { return }
        image.draw(in: r)
        ctx.translateBy(x: r.minX, y: r.minY)
        ctx.scaleBy(x: r.width / image.size.width, y: r.height / image.size.height)
        Self.drawStrokes(strokes, color: UIColor.systemRed.resolvedColor(with: traitCollection))
    }

    static func drawStrokes(_ strokes: [Stroke], color: UIColor) {
        color.setStroke()
        for s in strokes {
            guard let first = s.points.first else { continue }
            let path = UIBezierPath()
            path.lineWidth = s.width
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.move(to: first)
            if s.points.count == 1 { path.addLine(to: first) }
            for p in s.points.dropFirst() { path.addLine(to: p) }
            path.stroke()
        }
    }

    /// The screenshot with the marks drawn on, longest side at most `maxPixels`.
    func composite(maxPixels: CGFloat) -> UIImage {
        let px = CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
        let f = min(1, maxPixels / max(px.width, px.height, 1))
        let size = CGSize(width: (px.width * f).rounded(), height: (px.height * f).rounded())
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let strokes = strokes, image = image
        let color = UIColor.systemRed.resolvedColor(with: traitCollection)
        return UIGraphicsImageRenderer(size: size, format: format).image { ctx in
            image.draw(in: CGRect(origin: .zero, size: size))
            ctx.cgContext.scaleBy(x: size.width / image.size.width, y: size.height / image.size.height)
            MarkupCanvas.drawStrokes(strokes, color: color)
        }
    }
}
