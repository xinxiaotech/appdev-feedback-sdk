// AppDevFeedback.swift
// Shake to send feedback to AppDev: a screenshot you can mark up, a few words or a voice note, device details.
// Replies from the developer show as a banner at the top of the app and live in a small chat, "Your feedback",
// where people read them, answer back, and install a TestFlight build when a reply carries one.
// A reply can also carry a fix to try now (a Match JSX patch: JS bundles for some screens). The SDK downloads it and
// checks every bundle's SHA-256; the app loads it through AppDevFeedback.onPatch and drops it in onPatchRevert.
// The makers can also push Match screens to chosen people (AppDev's match_push: by their report, by who they are in the
// app, AppDevFeedback.identify, or by build): the SDK asks for its pushes when the app comes to the front, and applies
// them through the same onPatch handler, at once or after asking ("Try it"), and says how it went.
//
// Drop this one file into the app target (iOS 15+, UIKit; works in SwiftUI apps), then once at launch:
//     AppDevFeedback.start(key: "fb_...")
// No dependencies. Swift 5.9+ and Swift 6 strict concurrency.
// Voice notes need NSMicrophoneUsageDescription in the app's Info.plist; without it the Voice note pill is not shown.

import UIKit
import Network
import AVFoundation
import CryptoKit

// MARK: - Public API

/// A fix from the app's makers, downloaded and checked: every bundle's SHA-256 matched its manifest entry,
/// and every bundle is for one of the patch's screens.
public struct AppDevFeedbackPatch: Sendable {
    /// "mp_…": what `onPatchRevert` gets back and `AppDevFeedback.activePatch` says.
    public let id: String
    /// The screens it fixes.
    public let screens: [String]
    /// Screen id → that screen's JavaScript bundle (verified).
    public let bundles: [String: Data]
    /// The manifest JSON as fetched (schemaVersion, note, each bundle's version, minSchema, sha256, bytes).
    public let manifest: Data
}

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
        _ = chatSince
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
        guard started, !presenting, conversationsNav?.presentingViewController == nil, let window = keyWindow(),
              let top = presenter(from: window.rootViewController) else { return }
        let shot = screenshot(of: window)           // before presenting anything
        maskedReplay = takeReplay(state: false)
        fullReplay = nil
        sendsReplay = true
        sendsState = false
        willShow()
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

    /// Open "Your feedback": the reports sent from this install and the conversations about them, where people answer the makers.
    public static func showConversations() { openConversations(thread: nil) }

    /// What was done on the screen being reported, as JSON: for a Match app, `{ MatchReplay.take(state: $0) }`. Asked for with
    /// `false` as the sheet opens: every value has to be masked then. Asked for with `true` only once the person chose to
    /// include what the screen showed. They can read what goes, and leave it out, under "What's Sent".
    public static var replay: (@MainActor (_ state: Bool) -> String?)?
    static let maxReplay = 400_000
    static var maskedReplay: String?
    static var fullReplay: String?
    static var sendsReplay = true
    /// Off for every new report: nobody sends values because they once did.
    static var sendsState = false {
        didSet {
            guard sendsState, fullReplay == nil else { return }
            fullReplay = takeReplay(state: true)
            if fullReplay == nil { sendsState = false }
        }
    }
    /// What goes, if steps go at all.
    static var takenReplay: String? { sendsState ? fullReplay : maskedReplay }
    private static func takeReplay(state: Bool) -> String? { replay?(state).flatMap { $0.utf8.count <= maxReplay ? $0 : nil } }

    /// Load a fix from the makers in place of the app's own bundles; return true when the app took it.
    /// Called on the main thread after "Try the fix", with bundles already downloaded and SHA-256 checked.
    /// Without a handler, a reply with a fix says "This fix comes with the next update" and offers nothing to try.
    public static var onPatch: (@MainActor (AppDevFeedbackPatch) -> Bool)?
    /// Go back to the app's own bundles for this patch id ("Go back", or before another fix is tried). Main thread.
    public static var onPatchRevert: (@MainActor (String) -> Void)?
    public static var activePatch: String? { UserDefaults.standard.string(forKey: activePatchKey) }
    public static var reportTransform: @MainActor (Data) -> Data = { $0 }
    /// Runs as the sheet opens, before it covers the app: whatever names the screen being reported
    /// (Match's live reload) takes its snapshot here, since the screens below disappear once it is up.
    public static var willShow: @MainActor () -> Void = {}

    // MARK: State

    static var key = ""
    public static var server = URL(string: "https://appdev.agent4.xyz")!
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
    static var replyRetryScheduled = false

    // The chat: this install's conversations, their screenshots, the one reply banner.
    static var threads: [FeedbackThread] = []
    static var threadsLoading: Task<String?, Never>?
    static var thumbs: [String: UIImage] = [:]
    static let fullShots: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 4
        return c
    }()
    static var shotLoads: [String: Task<UIImage?, Never>] = [:]
    static var noShot = Set<String>()
    static weak var conversationsNav: UINavigationController?
    static weak var replyBannerView: UIView?
    static var bannerReplies: [Reply] = []
    static var bannerGeneration = 0

    static let activePatchKey = "appdev.feedback.activePatch"
    static let activePatchThreadKey = "appdev.feedback.activePatchThread"
    static var patchInFlight = false

    /// The conversation the active patch came from (for its "Trying a fix" tag).
    static var activePatchThread: String? { UserDefaults.standard.string(forKey: activePatchThreadKey) }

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

    /// Per conversation, the time of the newest makers' message the person has seen there.
    static let threadSeenKey = "appdev.feedback.threadSeen"
    static var threadSeen: [String: Double] {
        get { (UserDefaults.standard.dictionary(forKey: threadSeenKey) as? [String: Double]) ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: threadSeenKey) }
    }

    /// Replies from before the chat existed were shown as alerts then: they don't count as unread.
    static let chatSinceKey = "appdev.feedback.chatSince"
    static var chatSince: Double {
        let d = UserDefaults.standard
        if d.object(forKey: chatSinceKey) == nil { d.set(Double(lastSeen), forKey: chatSinceKey) }
        return d.double(forKey: chatSinceKey)
    }

    static func nowMs() -> Int64 { Int64((Date().timeIntervalSince1970 * 1000).rounded()) }

    /// Voice notes are offered only when asked for and the app declares the microphone (asking without the key crashes the app).
    static var voiceAvailable: Bool {
        voiceEnabled && Bundle.main.object(forInfoDictionaryKey: "NSMicrophoneUsageDescription") != nil
    }

    static func becameActive() {
        flushOutbox()
        fetchPushes()
        if let last = lastFetch, Date().timeIntervalSince(last) < 10 { presentNextReply(); return }
        fetchReplies()
    }

    // MARK: Sheet result → send

    static func sheetFinished(_ result: FeedbackViewController.Result, device: Device) {
        let nav = currentSheet?.navigationController
        let steps = sendsReplay ? takenReplay : nil
        maskedReplay = nil
        fullReplay = nil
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
                            voiceSeconds: voice == nil ? nil : voiceSeconds.map { ($0 * 10).rounded() / 10 },
                            activePatch: activePatch, matchReplay: steps)
        guard let body = (try? JSONEncoder().encode(report)).map({ reportTransform($0) }) else { return }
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
                .filter { $0.at > (threadSeen[$0.feedback ?? ""] ?? 0) }   // already read in the chat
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

    /// New replies: a banner at the top (one at a time), or nothing when the chat already shows them.
    static func presentNextReply() {
        guard !presenting, !pendingReplies.isEmpty else { return }
        guard UIApplication.shared.applicationState == .active, keyWindow() != nil else {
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
        let replies = pendingReplies
        pendingReplies = []
        for reply in replies {
            shownReplyIDs.insert(reply.id)
            lastSeen = max(lastSeen, Int64(reply.at))
        }
        if let nav = conversationsNav, nav.presentingViewController != nil {
            // the chat is open: the list gets its dots, the open conversation its bubbles
            (nav.viewControllers.first as? ThreadsViewController)?.refresh()
            guard let open = nav.topViewController as? ConversationViewController else { return }
            open.refreshNow()
            let elsewhere = replies.filter { $0.feedback != open.threadID }
            if !elsewhere.isEmpty { showReplyBanner(elsewhere) }
            return
        }
        showReplyBanner(replies)
    }

    // MARK: Chat

    /// The list, and on top of it one conversation when `thread` is given (so Back goes to the list).
    static func openConversations(thread id: String?) {
        guard started else { return }
        if let nav = conversationsNav, nav.presentingViewController != nil, !nav.isBeingDismissed {
            guard let id else { nav.popToRootViewController(animated: true); return }
            if (nav.topViewController as? ConversationViewController)?.threadID == id { return }
            nav.popToRootViewController(animated: false)
            nav.pushViewController(ConversationViewController(threadID: id), animated: true)
            return
        }
        guard let window = keyWindow(), let top = presenter(from: window.rootViewController) else { return }
        let list = ThreadsViewController()
        let nav = UINavigationController(rootViewController: list)
        if let id { nav.viewControllers = [list, ConversationViewController(threadID: id)] }
        nav.modalPresentationStyle = .pageSheet
        if let sheet = nav.sheetPresentationController {
            sheet.detents = [.medium(), .large()]
            sheet.selectedDetentIdentifier = id == nil ? .medium : .large
            sheet.prefersGrabberVisible = true
        }
        conversationsNav = nav
        top.present(nav, animated: true)
    }

    static func threadsURL(_ parts: String...) -> URL? {
        var url = feedbackURL.appendingPathComponent("threads")
        for p in parts { url.appendPathComponent(p) }
        var comps = URLComponents(url: url, resolvingAgainstBaseURL: false)
        comps?.queryItems = [URLQueryItem(name: "token", value: token)]
        return comps?.url
    }

    /// Fetch this install's conversations into `threads`. Nil when it worked, else what to tell the person.
    @discardableResult
    static func loadThreads() async -> String? {
        if let running = threadsLoading { return await running.value }
        let task = Task { await fetchThreads() }
        threadsLoading = task
        let error = await task.value
        threadsLoading = nil
        return error
    }

    static func fetchThreads() async -> String? {
        guard started, let url = threadsURL() else { return "Feedback isn\u{2019}t set up in this app." }
        do {
            let (data, response) = try await session.data(for: URLRequest(url: url, timeoutInterval: 30))
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            if code == 429 { return "Too many tries. Try again in a minute." }
            guard code == 200, let list = try? JSONDecoder().decode(ThreadList.self, from: data) else {
                return "Couldn\u{2019}t load your feedback. Try again later."
            }
            threads = list.threads
            return nil
        } catch {
            return "You seem to be offline. Pull down to try again."
        }
    }

    /// The marked screenshot of a report (kept in memory, a few at a time), or nil when there is none.
    static func screenshot(thread id: String) async -> UIImage? {
        if let image = fullShots.object(forKey: id as NSString) { return image }
        if noShot.contains(id) { return nil }
        if let running = shotLoads[id] { return await running.value }
        let task = Task { await fetchScreenshot(id) }
        shotLoads[id] = task
        let image = await task.value
        shotLoads[id] = nil
        return image
    }

    /// A small copy for rows and bubbles (kept for the whole session).
    static func thumbnail(thread id: String) async -> UIImage? {
        if let thumb = thumbs[id] { return thumb }
        guard let full = await screenshot(thread: id) else { return nil }
        return thumbs[id] ?? full
    }

    static func fetchScreenshot(_ id: String) async -> UIImage? {
        guard let url = threadsURL(id, "screenshot"),
              let result = try? await session.data(for: URLRequest(url: url, timeoutInterval: 30)) else { return nil }
        let code = (result.1 as? HTTPURLResponse)?.statusCode ?? 0
        if code == 404 { noShot.insert(id); return nil }
        guard code == 200, let image = UIImage(data: result.0) else { return nil }
        fullShots.setObject(image, forKey: id as NSString)
        let px = CGSize(width: image.size.width * image.scale, height: image.size.height * image.scale)
        let f = min(1, 360 / max(px.width, px.height, 1))
        thumbs[id] = image.preparingThumbnail(of: CGSize(width: (px.width * f).rounded(), height: (px.height * f).rounded())) ?? image
        return image
    }

    struct ChatError: Error { var message: String }

    /// Answer the makers in a conversation. No outbox: a failed reply stays in the text field.
    static func postMessage(thread id: String, text: String) async -> Result<ThreadMessage, ChatError> {
        var req = URLRequest(url: feedbackURL.appendingPathComponent("threads").appendingPathComponent(id).appendingPathComponent("messages"),
                             timeoutInterval: 30)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONEncoder().encode(["token": token, "text": text])
        do {
            let (data, response) = try await session.data(for: req)
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            if (200..<300).contains(code), let created = try? JSONDecoder().decode(MessageCreated.self, from: data) {
                merge(created.message, into: id)
                return .success(created.message)
            }
            switch code {
            case 429: return .failure(ChatError(message: "Too many messages. Try again in a minute."))
            case 404: return .failure(ChatError(message: "This conversation is no longer there."))
            case 400: return .failure(ChatError(message: (try? JSONDecoder().decode(ErrorBody.self, from: data))?.error
                                                ?? "That message can\u{2019}t be sent."))
            default: return .failure(ChatError(message: "Couldn\u{2019}t send. Try again."))
            }
        } catch {
            return .failure(ChatError(message: "Couldn\u{2019}t send: you seem to be offline."))
        }
    }

    static func merge(_ message: ThreadMessage, into id: String) {
        guard let i = threads.firstIndex(where: { $0.id == id }),
              !threads[i].replies.contains(where: { $0.id == message.id }) else { return }
        threads[i].messages = threads[i].replies + [message]
        threads[i].last = max(threads[i].last ?? 0, message.at)
    }

    static func lastTeamAt(_ t: FeedbackThread) -> Double {
        t.replies.filter { $0.from == "team" }.map(\.at).max() ?? 0
    }

    static func isUnread(_ t: FeedbackThread) -> Bool {
        lastTeamAt(t) > max(threadSeen[t.id] ?? 0, chatSince)
    }

    /// The conversation is on screen: its replies are read, and never announced again.
    static func markSeen(_ t: FeedbackThread) {
        let team = lastTeamAt(t)
        guard team > 0 else { return }
        for m in t.replies where m.from == "team" { shownReplyIDs.insert(m.id) }
        pendingReplies.removeAll { $0.feedback == t.id && $0.at <= team }
        var seen = threadSeen
        guard team > (seen[t.id] ?? 0) else { return }
        seen[t.id] = team
        if seen.count > 100, let oldest = seen.min(by: { $0.value < $1.value }) { seen[oldest.key] = nil }
        threadSeen = seen
    }

    // MARK: Fixes to try (Match JSX patches)

    enum PatchFailure: Error {
        case check, load
        var message: String { self == .check ? "The fix could not be checked" : "The fix could not be loaded" }
    }

    static func setActivePatch(_ id: String?, thread: String?) {
        let d = UserDefaults.standard
        d.set(id, forKey: activePatchKey)
        d.set(id == nil ? nil : thread, forKey: activePatchThreadKey)
    }

    /// "Try the fix": download and check it off the main thread, then hand it to the app. Nil when the app took it,
    /// else what to say under the pill. Only one fix at a time: the one being tried goes back first.
    static func tryPatch(_ ref: PatchRef, thread: String) async -> String? {
        guard onPatch != nil else { return "This fix comes with the next update" }
        guard !patchInFlight else { return nil }
        patchInFlight = true
        defer { patchInFlight = false }
        let result = await fetchPatch(ref, session: session, allowHTTP: server.scheme?.lowercased() == "http")
        let patch: AppDevFeedbackPatch
        switch result {
        case .failure(let failure): return failure.message
        case .success(let p): patch = p
        }
        guard let handler = onPatch else { return PatchFailure.load.message }
        if let old = activePatch, old != patch.id {
            setActivePatch(nil, thread: nil)
            onPatchRevert?(old)
        }
        guard handler(patch) else { return PatchFailure.load.message }
        setActivePatch(patch.id, thread: thread)
        return nil
    }

    /// "Go back": the app returns to its own bundles.
    static func revertPatch() {
        guard let id = activePatch else { return }
        setActivePatch(nil, thread: nil)
        onPatchRevert?(id)
        if let push = activePush {
            UserDefaults.standard.removeObject(forKey: activePushKey)
            sendPushState(push, "reverted")
        }
    }

    /// The manifest, then each bundle; every bundle must be for one of the patch's screens and match its SHA-256.
    nonisolated static func fetchPatch(_ ref: PatchRef, session: URLSession, allowHTTP: Bool) async
        -> Result<AppDevFeedbackPatch, PatchFailure> {
        func url(_ s: String) -> URL? {
            guard let u = URL(string: s), u.host != nil, let scheme = u.scheme?.lowercased(),
                  scheme == "https" || (allowHTTP && scheme == "http") else { return nil }
            return u
        }
        func get(_ u: URL) async -> Data? {
            guard let result = try? await session.data(for: URLRequest(url: u, timeoutInterval: 30)),
                  (result.1 as? HTTPURLResponse)?.statusCode == 200 else { return nil }
            return result.0
        }
        guard !ref.screens.isEmpty, let manifestURL = url(ref.manifest) else { return .failure(.check) }
        guard let manifestData = await get(manifestURL) else { return .failure(.load) }
        guard let manifest = try? JSONDecoder().decode(PatchManifest.self, from: manifestData),
              manifest.patch == nil || manifest.patch == ref.id, !manifest.bundles.isEmpty else { return .failure(.check) }
        let screens = Set(ref.screens)
        var bundles: [String: Data] = [:]
        for entry in manifest.bundles {
            guard screens.contains(entry.id), bundles[entry.id] == nil, let bundleURL = url(entry.url) else { return .failure(.check) }
            guard let data = await get(bundleURL) else { return .failure(.load) }
            let hex = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
            guard hex == entry.sha256.lowercased(), entry.bytes == nil || entry.bytes == data.count else { return .failure(.check) }
            bundles[entry.id] = data
        }
        return .success(AppDevFeedbackPatch(id: ref.id, screens: ref.screens, bundles: bundles, manifest: manifestData))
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

// MARK: - Pushes: Match screens the makers send to this person (GET /feedback/v1/{key}/pushes)

extension AppDevFeedback {
    /// Who is using the app, as the app knows them (an account id or an email; nil when signed out). It lets the
    /// makers send an update to that person (AppDev's match_push "users"). Kept across launches; never shown to anyone
    /// but the app's makers.
    public static func identify(_ user: String?) {
        let clean = user?.trimmingCharacters(in: .whitespacesAndNewlines)
        UserDefaults.standard.set(clean?.isEmpty == false ? String(clean!.prefix(120)) : nil, forKey: userKey)
        lastPushFetch = nil
        fetchPushes()
    }

    /// The push (px_…) whose screens the app is running now, or nil.
    public static var activePush: String? { UserDefaults.standard.string(forKey: activePushKey) }

    /// Go back to the app's own screens (a fix being tried, or a pushed update). Safe to call when there is none.
    public static func goBack() { revertPatch() }

    static let userKey = "appdev.feedback.user"
    static let activePushKey = "appdev.feedback.activePush"
    static let handledPushesKey = "appdev.feedback.handledPushes"
    static var user: String? { UserDefaults.standard.string(forKey: userKey) }
    static var pushFetching = false
    static var lastPushFetch: Date?
    static var handledPushes: [String: Double] {
        get { (UserDefaults.standard.dictionary(forKey: handledPushesKey) as? [String: Double]) ?? [:] }
        set {
            var v = newValue
            while v.count > 100, let oldest = v.min(by: { $0.value < $1.value }) { v[oldest.key] = nil }
            UserDefaults.standard.set(v, forKey: handledPushesKey)
        }
    }

    /// At most once a minute, when the app comes to the front: this install's pushes, and the ones taken back.
    static func fetchPushes() {
        guard started, !pushFetching, !key.isEmpty else { return }
        if let last = lastPushFetch, Date().timeIntervalSince(last) < 60 { return }
        let info = Bundle.main.infoDictionary
        var comps = URLComponents(url: feedbackURL.appendingPathComponent("pushes"), resolvingAgainstBaseURL: false)
        comps?.queryItems = [URLQueryItem(name: "token", value: token), URLQueryItem(name: "platform", value: "ios"),
                             URLQueryItem(name: "build", value: info?["CFBundleVersion"] as? String),
                             URLQueryItem(name: "version", value: info?["CFBundleShortVersionString"] as? String)]
            + (user.map { [URLQueryItem(name: "user", value: $0)] } ?? [])
        guard let url = comps?.url else { return }
        pushFetching = true
        lastPushFetch = Date()
        Task {
            defer { AppDevFeedback.pushFetching = false }
            guard let result = try? await session.data(for: URLRequest(url: url, timeoutInterval: 30)),
                  (result.1 as? HTTPURLResponse)?.statusCode == 200,
                  let list = try? JSONDecoder().decode(PushList.self, from: result.0) else { return }
            // taken back (revoked or expired): the app's own screens again
            if let active = activePush, list.revoked.contains(active) { revertPatch() }
            // one at a time: the newest this install has not answered
            guard !presenting, let push = list.pushes.filter({ handledPushes[$0.id] == nil && $0.id != activePush }).max(by: { $0.at < $1.at }) else { return }
            handlePush(push)
        }
    }

    static func handlePush(_ push: PushItem) {
        guard onPatch != nil else {
            handledPushes[push.id] = Double(nowMs())
            sendPushState(push.id, "unsupported")
            return
        }
        sendPushState(push.id, "delivered")
        if push.mode == "apply" {
            Task {
                if let error = await applyPush(push) { banner(.failed, title: "Couldn\u{2019}t update", subtitle: error); return }
                offerGoBack(push, title: "\(appName) updated for you")
            }
            return
        }
        guard let window = keyWindow(), let top = presenter(from: window.rootViewController) else { return }   // asked again next time
        handledPushes[push.id] = Double(nowMs())
        let alert = UIAlertController(title: "\(appName) has an update for you", message: push.note, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Not now", style: .cancel) { _ in
            Task { @MainActor in sendPushState(push.id, "declined") }
        })
        alert.addAction(UIAlertAction(title: "Try it", style: .default) { _ in
            Task { @MainActor in
                if let error = await applyPush(push) { banner(.failed, title: "Couldn\u{2019}t update", subtitle: error) }
                else { banner(.sent, title: "You\u{2019}re trying the update", subtitle: "Shake to tell \(appName) how it is.") }
            }
        })
        top.present(alert, animated: true)
    }

    /// After an update went in by itself: say so, with a way back.
    static func offerGoBack(_ push: PushItem, title: String) {
        guard let window = keyWindow(), let top = presenter(from: window.rootViewController) else { return }
        let alert = UIAlertController(title: title, message: push.note, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Go back", style: .destructive) { _ in Task { @MainActor in revertPatch() } })
        alert.addAction(UIAlertAction(title: "OK", style: .default))
        alert.preferredAction = alert.actions.last
        top.present(alert, animated: true)
    }

    /// Download, check and hand the push's patch to the app; nil when it took it, else why not.
    static func applyPush(_ push: PushItem) async -> String? {
        handledPushes[push.id] = Double(nowMs())
        guard !patchInFlight else { return "Another update is loading" }
        patchInFlight = true
        defer { patchInFlight = false }
        let result = await fetchPatch(push.patch, session: session, allowHTTP: server.scheme?.lowercased() == "http")
        let patch: AppDevFeedbackPatch
        switch result {
        case .failure(let failure): sendPushState(push.id, "failed", error: failure.message); return failure.message
        case .success(let p): patch = p
        }
        guard let handler = onPatch else { sendPushState(push.id, "unsupported"); return "This app cannot take updates this way" }
        if activePatch != nil { revertPatch() }
        guard handler(patch) else { sendPushState(push.id, "failed", error: PatchFailure.load.message); return PatchFailure.load.message }
        setActivePatch(patch.id, thread: nil)
        UserDefaults.standard.set(push.id, forKey: activePushKey)
        sendPushState(push.id, "applied")
        return nil
    }

    static func sendPushState(_ id: String, _ state: String, error: String? = nil) {
        var req = URLRequest(url: feedbackURL.appendingPathComponent("pushes").appendingPathComponent(id).appendingPathComponent("state"), timeoutInterval: 30)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONEncoder().encode(PushState(token: token, state: state, error: error))
        Task { _ = try? await session.data(for: req) }
    }
}

struct PushList: Decodable { var pushes: [PushItem]; var revoked: [String] }
/// A push: a patch for some screens, and whether to ask first ("offer") or put it in at once ("apply").
struct PushItem: Decodable { var id: String; var mode: String; var note: String; var at: Double; var expires: Double?; var patch: PatchRef }
struct PushState: Encodable { var token: String; var state: String; var error: String? }

// MARK: - Wire format (POST /feedback/v1/{key}, GET /feedback/v1/{key}/replies, …/threads, …/threads/{id}/messages)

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
    var activePatch: String?    // the Match patch (mp_…) being tried when the report was made
    var matchReplay: String? = nil  // JSON: what was done on the screen, masked unless the person included the values (AppDevFeedback.replay)

    enum CodingKeys: String, CodingKey { case token, text, screenshot, marked, contact, at, device, voice, voiceSeconds, activePatch, matchReplay }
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
        try c.encodeIfPresent(activePatch, forKey: .activePatch)
        try c.encodeIfPresent(matchReplay, forKey: .matchReplay)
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
    /// A test build (link), or a fix to try (patch: never an install link). platform nil: any platform.
    struct Build: Decodable { var platform: String?; var version: String?; var build: String?; var link: String?; var patch: PatchRef? }
    var id: String
    var feedback: String?
    var number: Int?
    var text: String
    var at: Double
    var build: Build?
}

/// A reply's fix: the screens it changes and where its manifest is.
struct PatchRef: Decodable, Sendable { var id: String; var screens: [String]; var manifest: String }

/// GET <manifest>: the bundles of a patch.
struct PatchManifest: Decodable {
    struct Entry: Decodable { var id: String; var version: String?; var minSchema: Int?; var sha256: String; var bytes: Int?; var url: String }
    var schemaVersion: Int?
    var patch: String?
    var at: Double?
    var note: String?
    var bundles: [Entry]
}

/// GET …/threads: this install's reports, newest activity first, with what was said since.
struct ThreadList: Decodable { var threads: [FeedbackThread] }

struct FeedbackThread: Decodable {
    var id: String
    var number: Int?
    var at: Double
    var text: String?
    var marked: Bool?
    var screenshot: Bool?
    var voiceSeconds: Double?
    var transcript: String?
    var status: String?
    var last: Double?
    var messages: [ThreadMessage]?

    /// What came after the report, oldest first.
    var replies: [ThreadMessage] { messages ?? [] }
}

struct ThreadMessage: Decodable {
    var id: String
    var from: String            // "team" (the makers) or "you"
    var text: String
    var at: Double
    var build: Reply.Build?
}

struct MessageCreated: Decodable { var message: ThreadMessage }

struct ErrorBody: Decodable { var error: String }
struct Created: Decodable { var id: String; var number: Int? }
struct MadeAt: Decodable { var at: Int64 }

// MARK: - UI (compose sheet, "What's sent", markup canvas, banners, the chat). Look and copy live here only.

extension AppDevFeedback {
    /// The app's name as people see it.
    static var appName: String {
        let info = Bundle.main.infoDictionary ?? [:]
        return (info["CFBundleDisplayName"] as? String) ?? (info["CFBundleName"] as? String) ?? "this app"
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
        pill.isUserInteractionEnabled = false
        dressPill(pill, in: window, symbol: symbol, color: color, title: title, subtitle: subtitle, lines: 2)
        slideIn(pill) { slideOut(pill, delay: 2.5) }
    }

    /// "<App> replied" with the first line, or "N new replies": one at a time, tap to read, gone after 6 s.
    static func showReplyBanner(_ replies: [Reply]) {
        guard let window = keyWindow(), !replies.isEmpty else { return }
        var all = replies
        if let old = replyBannerView {   // never two: the new one says how many there are now
            all = bannerReplies + replies
            old.removeFromSuperview()
        }
        bannerReplies = all
        let one = all.count == 1 ? all[0] : nil
        let title = one.map { $0.build?.patch == nil ? "\(appName) replied" : "\(appName) sent a fix" } ?? "\(all.count) new replies"
        let subtitle = one.map { oneLine($0.text) } ?? "From the makers of \(appName). Tap to read."
        let pill = UIControl()
        dressPill(pill, in: window, symbol: "bubble.left.fill", color: .systemBlue, title: title, subtitle: subtitle, lines: 1)
        pill.accessibilityTraits = .button
        pill.accessibilityHint = "Opens the conversation"
        let thread = one?.feedback
        pill.addAction(UIAction { [weak pill] _ in
            if let pill { AppDevFeedback.hideReplyBanner(pill) }
            AppDevFeedback.openConversations(thread: thread)
        }, for: .touchUpInside)
        replyBannerView = pill
        bannerGeneration += 1
        let generation = bannerGeneration
        slideIn(pill, from: all.count == replies.count ? -24 : 0) {}
        Task {
            try? await Task.sleep(nanoseconds: 6_000_000_000)
            guard generation == AppDevFeedback.bannerGeneration, let shown = AppDevFeedback.replyBannerView else { return }
            AppDevFeedback.hideReplyBanner(shown)
        }
    }

    static func hideReplyBanner(_ pill: UIView) {
        if replyBannerView === pill {
            replyBannerView = nil
            bannerReplies = []
        }
        pill.isUserInteractionEnabled = false
        slideOut(pill, delay: 0)
    }

    /// The banners' look: a rounded card under the status bar with an icon and two lines.
    static func dressPill(_ pill: UIView, in window: UIWindow, symbol: String, color: UIColor,
                          title: String, subtitle: String, lines: Int) {
        pill.backgroundColor = .secondarySystemGroupedBackground
        pill.layer.cornerRadius = 30
        pill.layer.shadowColor = UIColor.black.cgColor
        pill.layer.shadowOpacity = 0.16
        pill.layer.shadowRadius = 16
        pill.layer.shadowOffset = CGSize(width: 0, height: 6)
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
        subtitleLabel.numberOfLines = lines
        let texts = UIStackView(arrangedSubviews: [titleLabel, subtitleLabel])
        texts.axis = .vertical
        texts.spacing = 1
        let row = UIStackView(arrangedSubviews: [icon, texts])
        row.spacing = 12
        row.alignment = .center
        row.isUserInteractionEnabled = false   // a tappable pill gets the touches itself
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
    }

    static func slideIn(_ pill: UIView, from offset: CGFloat = -24, then: @escaping @MainActor () -> Void) {
        pill.transform = CGAffineTransform(translationX: 0, y: offset)
        pill.alpha = 0
        UIAccessibility.post(notification: .announcement, argument: pill.accessibilityLabel)
        UIView.animate(withDuration: 0.3, delay: 0, usingSpringWithDamping: 0.8, initialSpringVelocity: 0, options: [], animations: {
            pill.alpha = 1
            pill.transform = .identity
        }) { _ in then() }
    }

    static func slideOut(_ pill: UIView, delay: TimeInterval) {
        UIView.animate(withDuration: 0.3, delay: delay, options: [.beginFromCurrentState], animations: {
            pill.alpha = 0
            pill.transform = CGAffineTransform(translationX: 0, y: -24)
        }) { _ in pill.removeFromSuperview() }
    }

    /// A pill button like the sheet's (secondary fill, or the tint colour when `prominent`).
    static func pillButton(_ title: String?, symbol: String?, prominent: Bool = false, height: CGFloat = 44,
                           action: @escaping @MainActor () -> Void) -> UIButton {
        var config = UIButton.Configuration.filled()
        if !prominent {
            config.baseBackgroundColor = .secondarySystemGroupedBackground
            config.baseForegroundColor = .label
        }
        config.cornerStyle = .capsule
        config.title = title
        if let symbol {
            config.image = UIImage(systemName: symbol, withConfiguration: UIImage.SymbolConfiguration(pointSize: 15, weight: .semibold))
        }
        config.imagePadding = 6
        config.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 18, bottom: 0, trailing: 18)
        let button = UIButton(configuration: config, primaryAction: UIAction { _ in action() })
        button.heightAnchor.constraint(equalToConstant: height).isActive = true
        return button
    }

    /// The nav bar look of the sheet: no line, the grouped background.
    static func styleBar(_ item: UINavigationItem) {
        let bar = UINavigationBarAppearance()
        bar.configureWithTransparentBackground()
        bar.backgroundColor = .systemGroupedBackground
        bar.titleTextAttributes = [.font: UIFont.systemFont(ofSize: 17, weight: .semibold)]
        item.standardAppearance = bar
        item.scrollEdgeAppearance = bar
    }

    /// A report's name in the list: the first line of the note, else what it was.
    static func threadTitle(_ t: FeedbackThread) -> String {
        let line = (t.text ?? "").split(whereSeparator: \.isNewline).first.map { $0.trimmingCharacters(in: .whitespaces) } ?? ""
        if !line.isEmpty { return line }
        if let s = t.voiceSeconds { return "Voice note \(clock(s))" }
        return "Screenshot"
    }

    static func threadPreview(_ t: FeedbackThread) -> String {
        guard let m = t.replies.last else { return "No reply yet" }
        return (m.from == "team" ? "\(appName) team: " : "You: ") + oneLine(m.text)
    }

    static func oneLine(_ s: String) -> String {
        s.split(whereSeparator: \.isNewline).joined(separator: " ").trimmingCharacters(in: .whitespaces)
    }

    /// A time today, else "Yesterday", a weekday, a date.
    static func whenText(_ ms: Double) -> String {
        let date = Date(timeIntervalSince1970: ms / 1000)
        if Calendar.current.isDateInToday(date) {
            return DateFormatter.localizedString(from: date, dateStyle: .none, timeStyle: .short)
        }
        let day = dayText(date)
        return day.prefix(1).uppercased() + day.dropFirst()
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
        var right = [UIBarButtonItem(title: "Send", style: .done, target: self, action: #selector(sendTapped))]
        if !AppDevFeedback.sentFeedback.isEmpty || !AppDevFeedback.threads.isEmpty {   // sent before: the chat is a tap away
            let chat = UIBarButtonItem(image: UIImage(systemName: "bubble.left.and.bubble.right"), style: .plain,
                                       target: self, action: #selector(conversationsTapped))
            chat.accessibilityLabel = "Your feedback"
            right.append(chat)
        }
        navigationItem.rightBarButtonItems = right   // Send first: it is rightBarButtonItem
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

        let steps = AppDevFeedback.maskedReplay == nil ? "" : ", your steps on it unless you leave them out"
        let with = voiceEnabled ? "this screen\(steps), your voice note if you record one," : "this screen\(steps)"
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

    @objc func conversationsTapped() {
        view.endEditing(true)
        AppDevFeedback.openConversations(thread: nil)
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
    static let stepsTitle = "Your steps"
    private enum Step: Int { case send, state, see }

    init(device d: Device, voiceSeconds: Double? = nil) {
        let app = AppDevFeedback.appName
        let words = voiceSeconds == nil ? "your words" : "your words, your voice note"
        intro = "With \(words) and the marked screen, these go to the makers of \(app) so they can find the problem. Never your name, contacts, location or anything else on the phone\(AppDevFeedback.maskedReplay == nil ? "" : ", unless you include what the screen showed")."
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
        let steps: [(title: String, rows: [(String, String)], footer: String?)] = AppDevFeedback.maskedReplay == nil ? [] : [
            (Self.stepsTitle, [("Send my steps", ""), ("Include what the screen showed", ""), ("See what is sent", "")],
             "What you tapped, so the makers can repeat it. Unless you include what the screen showed, every text, number and answer is masked on this phone first. If you include it, it goes as it is and may hold names, places and what you typed. Passwords stay masked."),
        ]
        sections = voice + steps + [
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
            ("Replies", [], "When the makers answer, or have a test build or a fix to try, a note shows at the top of \(app). Your feedback and their replies are in Your feedback, where you can answer."),
        ]
        super.init(style: .insetGrouped)
        title = "What\u{2019}s Sent"
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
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
        cell.selectionStyle = .none
        cell.accessoryView = nil
        cell.accessoryType = .none
        if sections[indexPath.section].title == Self.stepsTitle {
            if let step = Step(rawValue: indexPath.row), step != .see {
                let toggle = UISwitch()
                toggle.isOn = step == .send ? AppDevFeedback.sendsReplay : AppDevFeedback.sendsReplay && AppDevFeedback.sendsState
                toggle.isEnabled = step == .send || AppDevFeedback.sendsReplay
                toggle.accessibilityLabel = name
                toggle.addAction(UIAction { [weak self] action in
                    let on = (action.sender as? UISwitch)?.isOn ?? false
                    if step == .state { AppDevFeedback.sendsState = on } else {
                        AppDevFeedback.sendsReplay = on
                        if !on { AppDevFeedback.sendsState = false }
                    }
                    self?.tableView.reloadSections([indexPath.section], with: .none)
                }, for: .valueChanged)
                cell.accessoryView = toggle
            } else {
                cell.accessoryType = .disclosureIndicator
                cell.selectionStyle = .default
            }
        }
        return cell
    }

    override func tableView(_ tableView: UITableView, shouldHighlightRowAt indexPath: IndexPath) -> Bool {
        sections[indexPath.section].title == Self.stepsTitle && indexPath.row == Step.see.rawValue && AppDevFeedback.sendsReplay
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        guard sections[indexPath.section].title == Self.stepsTitle, indexPath.row == Step.see.rawValue, AppDevFeedback.sendsReplay, let raw = AppDevFeedback.takenReplay else { return }
        let text = UITextView()
        text.isEditable = false
        text.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        text.textContainerInset = UIEdgeInsets(top: 16, left: 12, bottom: 16, right: 12)
        let nice = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)))
            .flatMap { try? JSONSerialization.data(withJSONObject: $0, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]) }
        text.text = nice.flatMap { String(data: $0, encoding: .utf8) } ?? raw
        let page = UIViewController()
        page.view = text
        page.title = "Your Steps"
        navigationController?.pushViewController(page, animated: true)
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

// MARK: - The chat ("Your feedback": the list, one conversation, a screenshot)

/// "Your feedback": every report sent from this install, newest activity first; each opens its conversation.
final class ThreadsViewController: UITableViewController {
    private var threads = AppDevFeedback.threads
    private var loaded = !AppDevFeedback.threads.isEmpty
    private var loading = false
    private var error: String?

    init() {
        super.init(style: .insetGrouped)
        title = "Your feedback"
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        navigationItem.rightBarButtonItem = UIBarButtonItem(barButtonSystemItem: .done, target: self, action: #selector(doneTapped))
        navigationItem.backButtonTitle = "Back"
        AppDevFeedback.styleBar(navigationItem)
        tableView.backgroundColor = .systemGroupedBackground
        tableView.register(ThreadCell.self, forCellReuseIdentifier: ThreadCell.reuseID)
        let pull = UIRefreshControl()
        pull.addTarget(self, action: #selector(pulled), for: .valueChanged)
        refreshControl = pull
        updateBackground()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        if loaded { threads = AppDevFeedback.threads }   // back from a conversation: its dot, its last message
        tableView.reloadData()
        updateBackground()
        refresh()
    }

    @objc private func doneTapped() { dismiss(animated: true) }
    @objc private func pulled() { refresh() }

    func refresh() {
        guard !loading else { return }
        loading = true
        Task { [weak self] in
            let error = await AppDevFeedback.loadThreads()
            guard let self else { return }
            self.loading = false
            self.loaded = true
            self.error = error
            if error == nil { self.threads = AppDevFeedback.threads }
            self.refreshControl?.endRefreshing()
            self.tableView.reloadData()
            self.updateBackground()
        }
    }

    /// Nothing to list: a spinner the first time, else why, with what to do.
    private func updateBackground() {
        guard threads.isEmpty else { tableView.backgroundView = nil; return }
        guard loaded else {
            let spinner = UIActivityIndicatorView(style: .medium)
            spinner.startAnimating()
            tableView.backgroundView = spinner
            return
        }
        let failed = error != nil
        let message = UILabel()
        message.text = error ?? "No feedback yet. Shake your phone to send some."
        message.font = .systemFont(ofSize: 15)
        message.textColor = .secondaryLabel
        message.textAlignment = .center
        message.numberOfLines = 0
        let button = AppDevFeedback.pillButton(failed ? "Try again" : "Send feedback", symbol: failed ? "arrow.clockwise" : nil) { [weak self] in
            if failed { self?.refresh() } else { self?.sendFeedback() }
        }
        let stack = UIStackView(arrangedSubviews: [message, button])
        stack.axis = .vertical
        stack.alignment = .center
        stack.spacing = 16
        let wrap = UIView()
        wrap.addSubview(stack)
        stack.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            stack.centerXAnchor.constraint(equalTo: wrap.centerXAnchor),
            stack.centerYAnchor.constraint(equalTo: wrap.centerYAnchor, constant: -30),
            stack.widthAnchor.constraint(lessThanOrEqualTo: wrap.widthAnchor, constant: -64),
        ])
        tableView.backgroundView = wrap
    }

    /// Close the chat, then the usual sheet (with a screenshot of the app, not of this list).
    private func sendFeedback() {
        (navigationController ?? self).dismiss(animated: true) {
            if !AppDevFeedback.presenting { AppDevFeedback.show() }
        }
    }

    override func numberOfSections(in tableView: UITableView) -> Int { 1 }
    override func tableView(_ tableView: UITableView, numberOfRowsInSection section: Int) -> Int { threads.count }

    override func tableView(_ tableView: UITableView, cellForRowAt indexPath: IndexPath) -> UITableViewCell {
        guard let cell = tableView.dequeueReusableCell(withIdentifier: ThreadCell.reuseID, for: indexPath) as? ThreadCell else {
            return UITableViewCell()
        }
        cell.show(threads[indexPath.row])
        return cell
    }

    override func tableView(_ tableView: UITableView, didSelectRowAt indexPath: IndexPath) {
        tableView.deselectRow(at: indexPath, animated: true)
        navigationController?.pushViewController(ConversationViewController(threadID: threads[indexPath.row].id), animated: true)
    }
}

/// A row: the screenshot (or a mic or note glyph), the note's first line, the last message, when, unread, Fixed, Trying a fix.
final class ThreadCell: UITableViewCell {
    static let reuseID = "thread"
    private let thumb = UIImageView()
    private let titleLabel = UILabel()
    private let previewLabel = UILabel()
    private let dateLabel = UILabel()
    private let dot = UIView()
    private let fixedLabel = PaddedLabel()
    private let tryingLabel = PaddedLabel()
    private let tags = UIStackView()
    private var threadID: String?

    override init(style: UITableViewCell.CellStyle, reuseIdentifier: String?) {
        super.init(style: style, reuseIdentifier: reuseIdentifier)
        accessoryType = .disclosureIndicator
        thumb.layer.cornerRadius = 8
        thumb.layer.cornerCurve = .continuous
        thumb.clipsToBounds = true
        thumb.backgroundColor = .tertiarySystemFill
        thumb.tintColor = .secondaryLabel
        titleLabel.font = .systemFont(ofSize: 16, weight: .semibold)
        previewLabel.font = .systemFont(ofSize: 14)
        previewLabel.textColor = .secondaryLabel
        previewLabel.numberOfLines = 2
        dateLabel.font = .systemFont(ofSize: 13)
        dateLabel.textColor = .secondaryLabel
        dateLabel.setContentHuggingPriority(.required, for: .horizontal)
        dateLabel.setContentCompressionResistancePriority(.required, for: .horizontal)
        dot.backgroundColor = .systemBlue
        dot.layer.cornerRadius = 4.5
        fixedLabel.text = "Fixed"
        fixedLabel.font = .systemFont(ofSize: 12, weight: .semibold)
        fixedLabel.textColor = .systemGreen
        fixedLabel.backgroundColor = UIColor.systemGreen.withAlphaComponent(0.15)
        fixedLabel.layer.cornerRadius = 9
        fixedLabel.clipsToBounds = true
        tryingLabel.text = "Trying a fix"
        tryingLabel.font = .systemFont(ofSize: 12, weight: .semibold)
        tryingLabel.textColor = .systemOrange
        tryingLabel.backgroundColor = UIColor.systemOrange.withAlphaComponent(0.15)
        tryingLabel.layer.cornerRadius = 9
        tryingLabel.clipsToBounds = true
        tags.addArrangedSubview(fixedLabel)
        tags.addArrangedSubview(tryingLabel)
        tags.spacing = 6
        let top = UIStackView(arrangedSubviews: [titleLabel, dot, dateLabel])
        top.spacing = 6
        top.alignment = .center
        let texts = UIStackView(arrangedSubviews: [top, previewLabel, tags])
        texts.axis = .vertical
        texts.alignment = .leading
        texts.spacing = 3
        let row = UIStackView(arrangedSubviews: [thumb, texts])
        row.spacing = 12
        row.alignment = .center
        contentView.addSubview(row)
        for v in [row, thumb, dot] { v.translatesAutoresizingMaskIntoConstraints = false }
        NSLayoutConstraint.activate([
            row.topAnchor.constraint(equalTo: contentView.layoutMarginsGuide.topAnchor, constant: 2),
            row.bottomAnchor.constraint(equalTo: contentView.layoutMarginsGuide.bottomAnchor, constant: -2),
            row.leadingAnchor.constraint(equalTo: contentView.layoutMarginsGuide.leadingAnchor),
            row.trailingAnchor.constraint(equalTo: contentView.layoutMarginsGuide.trailingAnchor),
            thumb.widthAnchor.constraint(equalToConstant: 44),
            thumb.heightAnchor.constraint(equalToConstant: 60),
            dot.widthAnchor.constraint(equalToConstant: 9),
            dot.heightAnchor.constraint(equalToConstant: 9),
            top.widthAnchor.constraint(equalTo: texts.widthAnchor),
            previewLabel.widthAnchor.constraint(equalTo: texts.widthAnchor),
        ])
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    func show(_ t: FeedbackThread) {
        threadID = t.id
        let unread = AppDevFeedback.isUnread(t)
        titleLabel.text = AppDevFeedback.threadTitle(t)
        previewLabel.text = AppDevFeedback.threadPreview(t)
        previewLabel.textColor = unread ? .label : .secondaryLabel
        dateLabel.text = AppDevFeedback.whenText(t.last ?? t.at)
        dot.isHidden = !unread
        fixedLabel.isHidden = t.status != "fixed"
        let trying = AppDevFeedback.activePatch != nil && AppDevFeedback.activePatchThread == t.id
        tryingLabel.isHidden = !trying
        tags.isHidden = fixedLabel.isHidden && tryingLabel.isHidden
        accessibilityLabel = [unread ? "Unread" : nil, titleLabel.text, previewLabel.text, dateLabel.text,
                              t.status == "fixed" ? "Fixed" : nil, trying ? "Trying a fix" : nil].compactMap { $0 }.joined(separator: ", ")
        guard t.screenshot == true else {
            glyph(t.voiceSeconds != nil ? "mic.fill" : "text.bubble.fill")
            return
        }
        if let cached = AppDevFeedback.thumbs[t.id] { photo(cached); return }
        glyph("photo")
        let id = t.id
        Task { [weak self] in
            let image = await AppDevFeedback.thumbnail(thread: id)
            guard let self, self.threadID == id, let image else { return }
            self.photo(image)
        }
    }

    private func glyph(_ name: String) {
        thumb.contentMode = .center
        thumb.image = UIImage(systemName: name, withConfiguration: UIImage.SymbolConfiguration(pointSize: 17, weight: .semibold))
    }

    private func photo(_ image: UIImage) {
        thumb.contentMode = .scaleAspectFill
        thumb.image = image
    }
}

/// A one-line label with room around the text (the "Fixed" tag).
private final class PaddedLabel: UILabel {
    var insets = UIEdgeInsets(top: 2, left: 8, bottom: 2, right: 8)
    override func drawText(in rect: CGRect) { super.drawText(in: rect.inset(by: insets)) }
    override var intrinsicContentSize: CGSize {
        let s = super.intrinsicContentSize
        return CGSize(width: s.width + insets.left + insets.right, height: s.height + insets.top + insets.bottom)
    }
}

/// One report and what was said since, as bubbles: theirs on the right, the makers' on the left; answer at the bottom.
final class ConversationViewController: UIViewController, UITextViewDelegate {
    let threadID: String
    private var thread: FeedbackThread?
    private var loadError: String?
    private var pending: String?          // the reply being sent ("Sending…")
    private var rendered = ""
    private var scrolledOnce = false
    private var poll: Task<Void, Never>?
    private let scroll = UIScrollView()
    private let stack = UIStackView()
    private let input = UITextView()
    private let placeholder = UILabel()
    private let errorLabel = UILabel()
    private var sendButton: UIButton?
    private var inputHeight: NSLayoutConstraint?
    private var lastScrollHeight: CGFloat = 0
    private var patchBusy: String?                 // the message whose fix is being fetched
    private var patchErrors: [String: String] = [:]   // message id → why its fix didn't load
    static let maxLength = 2000

    init(threadID: String) {
        self.threadID = threadID
        thread = AppDevFeedback.threads.first { $0.id == threadID }
        super.init(nibName: nil, bundle: nil)
        title = "Your feedback"
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemGroupedBackground
        navigationItem.backButtonTitle = "Back"
        AppDevFeedback.styleBar(navigationItem)

        scroll.alwaysBounceVertical = true
        scroll.keyboardDismissMode = .interactive
        stack.axis = .vertical
        stack.spacing = 10
        scroll.addSubview(stack)

        input.font = .preferredFont(forTextStyle: .body)
        input.adjustsFontForContentSizeCategory = true
        input.backgroundColor = .secondarySystemGroupedBackground
        input.layer.cornerRadius = 20
        input.layer.cornerCurve = .continuous
        input.textContainerInset = UIEdgeInsets(top: 10, left: 10, bottom: 10, right: 10)
        input.delegate = self
        input.accessibilityLabel = "Reply"
        placeholder.text = "Reply"
        placeholder.font = input.font
        placeholder.adjustsFontForContentSizeCategory = true
        placeholder.textColor = .placeholderText
        input.addSubview(placeholder)
        let send = AppDevFeedback.pillButton("Send", symbol: nil, prominent: true, height: 40) { [weak self] in self?.sendTapped() }
        send.setContentHuggingPriority(.required, for: .horizontal)
        send.setContentCompressionResistancePriority(.required, for: .horizontal)
        sendButton = send
        errorLabel.font = .systemFont(ofSize: 13)
        errorLabel.textColor = .systemRed
        errorLabel.numberOfLines = 0
        errorLabel.isHidden = true
        let row = UIStackView(arrangedSubviews: [input, send])
        row.spacing = 8
        row.alignment = .bottom
        let bar = UIStackView(arrangedSubviews: [errorLabel, row])
        bar.axis = .vertical
        bar.spacing = 6
        let line = UIView()
        line.backgroundColor = .separator

        for v in [scroll, bar, line] { view.addSubview(v) }
        for v in [scroll, stack, bar, line, placeholder] { v.translatesAutoresizingMaskIntoConstraints = false }
        let height = input.heightAnchor.constraint(equalToConstant: 40)
        inputHeight = height
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.topAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            scroll.bottomAnchor.constraint(equalTo: bar.topAnchor, constant: -8),
            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 12),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -12),
            stack.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor, constant: 16),
            stack.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor, constant: -32),
            line.topAnchor.constraint(equalTo: scroll.bottomAnchor),
            line.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            line.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            line.heightAnchor.constraint(equalToConstant: 1 / max(UIScreen.main.scale, 1)),
            bar.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 12),
            bar.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -12),
            bar.bottomAnchor.constraint(equalTo: view.keyboardLayoutGuide.topAnchor, constant: -8),   // above the keyboard
            height,
            placeholder.topAnchor.constraint(equalTo: input.topAnchor, constant: 10),
            placeholder.leadingAnchor.constraint(equalTo: input.leadingAnchor, constant: 15),
        ])
        render(scrollToEnd: true)
        updateSend()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        if let sheet = navigationController?.sheetPresentationController, sheet.selectedDetentIdentifier != .large {
            sheet.animateChanges { sheet.selectedDetentIdentifier = .large }
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if let thread { AppDevFeedback.markSeen(thread) }
        poll?.cancel()
        poll = Task { [weak self] in   // fresh now, then every 10 s while it is on screen
            await self?.refresh()
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                if Task.isCancelled { return }
                guard let self else { return }
                if UIApplication.shared.applicationState == .active { await self.refresh() }
            }
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        poll?.cancel()
        poll = nil
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        resizeInput()
        // the keyboard (or a taller field) took room: keep the newest message in sight
        if lastScrollHeight > 0, scroll.bounds.height < lastScrollHeight - 1 { scrollToBottom(animated: false) }
        lastScrollHeight = scroll.bounds.height
    }

    /// A reply came in for this conversation (the poll found it).
    func refreshNow() { Task { [weak self] in await self?.refresh() } }

    private func refresh() async {
        let error = await AppDevFeedback.loadThreads()
        if let fresh = AppDevFeedback.threads.first(where: { $0.id == threadID }) {
            thread = fresh
            loadError = nil
        } else if thread == nil {
            loadError = error ?? "This conversation is no longer here."
        }
        if let thread, viewIfLoaded?.window != nil { AppDevFeedback.markSeen(thread) }
        render(scrollToEnd: isNearBottom)
        updateSend()
    }

    private var isNearBottom: Bool {
        scroll.contentOffset.y + scroll.bounds.height - scroll.adjustedContentInset.bottom >= scroll.contentSize.height - 60
    }

    private func scrollToBottom(animated: Bool) {
        view.layoutIfNeeded()
        let y = max(-scroll.adjustedContentInset.top,
                    scroll.contentSize.height - scroll.bounds.height + scroll.adjustedContentInset.bottom)
        scroll.setContentOffset(CGPoint(x: 0, y: y), animated: animated)
    }

    // MARK: Bubbles

    private func render(scrollToEnd: Bool) {
        let patchKey = [AppDevFeedback.activePatch ?? "", AppDevFeedback.onPatch == nil ? "-" : "+", patchBusy ?? "",
                        patchErrors.sorted { $0.key < $1.key }.map { "\($0.key)=\($0.value)" }.joined(separator: ",")]
            .joined(separator: ";")
        let key = [thread?.id ?? "", thread?.replies.map(\.id).joined(separator: ",") ?? "", pending ?? "", loadError ?? "", patchKey]
            .joined(separator: "|")
        guard key != rendered else { return }
        rendered = key
        stack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        if let t = thread {
            title = t.number.map { "Feedback #\($0)" } ?? "Your feedback"
            stack.addArrangedSubview(caption("Sent " + AppDevFeedback.whenText(t.at), align: .center))
            stack.addArrangedSubview(row(reportBubble(t), mine: true))
            for m in t.replies {
                if m.from == "team" {
                    let name = caption("\(AppDevFeedback.appName) team \u{00B7} \(AppDevFeedback.whenText(m.at))", align: .natural)
                    var views = [name, teamBubble(m)]
                    if let patch = m.build?.patch, patch.id == AppDevFeedback.activePatch, AppDevFeedback.onPatch != nil {
                        views.append(caption("Does it work? Tell them below.", align: .natural))   // the reply box is right there
                    }
                    stack.addArrangedSubview(row(column(views, alignment: .leading), mine: false))
                } else {
                    stack.addArrangedSubview(row(textBubble(m.text), mine: true))
                }
            }
            if let pending {
                let bubble = textBubble(pending)
                bubble.alpha = 0.6
                stack.addArrangedSubview(row(column([bubble, caption("Sending\u{2026}", align: .right)], alignment: .trailing), mine: true))
            }
        } else if let loadError {
            stack.addArrangedSubview(caption(loadError, align: .center))
        } else {
            let spinner = UIActivityIndicatorView(style: .medium)
            spinner.startAnimating()
            stack.addArrangedSubview(spinner)
        }
        if scrollToEnd || !scrolledOnce {
            scrollToBottom(animated: scrolledOnce)
            scrolledOnce = thread != nil
        }
    }

    private var mineColor: UIColor { view.tintColor ?? .systemBlue }

    private func bubble(_ content: UIView, mine: Bool) -> UIView {
        let b = UIView()
        b.backgroundColor = mine ? mineColor : .secondarySystemGroupedBackground
        b.layer.cornerRadius = 18
        b.layer.cornerCurve = .continuous
        b.addSubview(content)
        content.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            content.topAnchor.constraint(equalTo: b.topAnchor, constant: 10),
            content.bottomAnchor.constraint(equalTo: b.bottomAnchor, constant: -10),
            content.leadingAnchor.constraint(equalTo: b.leadingAnchor, constant: 14),
            content.trailingAnchor.constraint(equalTo: b.trailingAnchor, constant: -14),
        ])
        return b
    }

    private func text(_ s: String, mine: Bool, style: UIFont.TextStyle = .body) -> UILabel {
        let l = UILabel()
        l.text = s
        l.font = .preferredFont(forTextStyle: style)
        l.adjustsFontForContentSizeCategory = true
        l.textColor = mine ? .white : .label
        l.numberOfLines = 0
        return l
    }

    private func textBubble(_ s: String) -> UIView { bubble(text(s, mine: true), mine: true) }

    private func caption(_ s: String, align: NSTextAlignment) -> UILabel {
        let l = UILabel()
        l.text = s
        l.font = .systemFont(ofSize: 12)
        l.textColor = .secondaryLabel
        l.textAlignment = align
        l.numberOfLines = 0
        return l
    }

    private func column(_ views: [UIView], alignment: UIStackView.Alignment) -> UIStackView {
        let c = UIStackView(arrangedSubviews: views)
        c.axis = .vertical
        c.spacing = 4
        c.alignment = alignment
        return c
    }

    /// Theirs hug the right edge, the makers' the left; neither runs wider than the screen less 48 pt.
    private func row(_ content: UIView, mine: Bool) -> UIView {
        let r = UIView()
        r.addSubview(content)
        content.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            content.topAnchor.constraint(equalTo: r.topAnchor),
            content.bottomAnchor.constraint(equalTo: r.bottomAnchor),
            mine ? content.trailingAnchor.constraint(equalTo: r.trailingAnchor)
                 : content.leadingAnchor.constraint(equalTo: r.leadingAnchor),
            mine ? content.leadingAnchor.constraint(greaterThanOrEqualTo: r.leadingAnchor, constant: 48)
                 : content.trailingAnchor.constraint(lessThanOrEqualTo: r.trailingAnchor, constant: -48),
        ])
        return r
    }

    /// The report itself: the marked screenshot (tap for the full one), the note, the voice note and its transcript.
    private func reportBubble(_ t: FeedbackThread) -> UIView {
        var parts: [UIView] = []
        if t.screenshot == true {
            let image = UIImageView()
            image.contentMode = .scaleAspectFill
            image.clipsToBounds = true
            image.layer.cornerRadius = 12
            image.layer.cornerCurve = .continuous
            image.backgroundColor = UIColor.white.withAlphaComponent(0.2)
            image.isUserInteractionEnabled = true
            image.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(screenshotTapped)))
            image.isAccessibilityElement = true
            image.accessibilityLabel = "Your screenshot"
            image.accessibilityTraits = [.image, .button]
            image.translatesAutoresizingMaskIntoConstraints = false
            let aspect = AppDevFeedback.thumbs[t.id].map { $0.size.width / max($0.size.height, 1) } ?? 0.46
            NSLayoutConstraint.activate([
                image.widthAnchor.constraint(equalToConstant: 120),
                image.heightAnchor.constraint(equalTo: image.widthAnchor, multiplier: 1 / max(aspect, 0.2)),
            ])
            if let cached = AppDevFeedback.thumbs[t.id] {
                image.image = cached
            } else {
                let id = t.id
                Task { [weak image] in
                    let loaded = await AppDevFeedback.thumbnail(thread: id)
                    image?.image = loaded
                }
            }
            parts.append(image)
        }
        let note = (t.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !note.isEmpty { parts.append(text(note, mine: true)) }
        if let seconds = t.voiceSeconds {
            let mic = UIImageView(image: UIImage(systemName: "mic.fill",
                                                 withConfiguration: UIImage.SymbolConfiguration(pointSize: 13, weight: .semibold)))
            mic.tintColor = .white
            let length = UILabel()
            length.text = "Voice note \(AppDevFeedback.clock(seconds))"
            length.font = .systemFont(ofSize: 15, weight: .semibold)
            length.textColor = .white
            let voice = UIStackView(arrangedSubviews: [mic, length])
            voice.spacing = 6
            voice.alignment = .center
            parts.append(voice)
            if let transcript = t.transcript?.trimmingCharacters(in: .whitespacesAndNewlines), !transcript.isEmpty {
                let small = text("\u{201C}\(transcript)\u{201D}", mine: true, style: .footnote)
                small.textColor = UIColor.white.withAlphaComponent(0.85)
                parts.append(small)
            }
        }
        if parts.isEmpty { parts.append(text("Feedback", mine: true)) }
        let c = column(parts, alignment: .leading)
        c.spacing = 8
        return bubble(c, mine: true)
    }

    /// A makers' message; "Install test build" when it carries a build for iOS (or for any platform),
    /// "Try the fix" when it carries a patch instead.
    private func teamBubble(_ m: ThreadMessage) -> UIView {
        var parts: [UIView] = [text(m.text, mine: false)]
        if let build = m.build, build.platform == nil || build.platform == "ios" {
            if let patch = build.patch {
                parts += patchViews(patch, messageID: m.id)
            } else if let link = build.link, !link.isEmpty, let url = URL(string: link) {
                parts.append(AppDevFeedback.pillButton("Install test build", symbol: "arrow.down.circle", prominent: true, height: 40) {
                    UIApplication.shared.open(url)
                })
            }
        }
        let c = column(parts, alignment: .leading)
        c.spacing = 10
        return bubble(c, mine: false)
    }

    /// A fix in a makers' bubble: "Try the fix", "Getting the fix…", or "You're trying this fix" with "Go back".
    private func patchViews(_ patch: PatchRef, messageID: String) -> [UIView] {
        guard AppDevFeedback.onPatch != nil else {
            let line = text("This fix comes with the next update", mine: false, style: .footnote)
            line.textColor = .secondaryLabel
            return [line]
        }
        if AppDevFeedback.activePatch == patch.id {
            let trying = text("You\u{2019}re trying this fix", mine: false, style: .footnote)
            trying.font = .systemFont(ofSize: UIFont.preferredFont(forTextStyle: .footnote).pointSize, weight: .semibold)
            trying.textColor = .systemGreen
            let back = AppDevFeedback.pillButton("Go back", symbol: "arrow.uturn.backward", height: 40) { [weak self] in
                self?.goBackTapped()
            }
            return [trying, back]
        }
        let busy = patchBusy == messageID
        let button = AppDevFeedback.pillButton(busy ? "Getting the fix\u{2026}" : "Try the fix", symbol: busy ? nil : "wand.and.stars",
                                               prominent: true, height: 40) { [weak self] in
            self?.tryTapped(patch, messageID: messageID)
        }
        if busy {
            button.configuration?.showsActivityIndicator = true
            button.isUserInteractionEnabled = false
        }
        var views: [UIView] = [button]
        if let error = patchErrors[messageID] {
            let line = text(error, mine: false, style: .footnote)
            line.textColor = .systemRed
            views.append(line)
        }
        return views
    }

    private func tryTapped(_ patch: PatchRef, messageID: String) {
        guard patchBusy == nil, !AppDevFeedback.patchInFlight else { return }
        patchBusy = messageID
        patchErrors[messageID] = nil
        render(scrollToEnd: false)
        let id = threadID
        Task { [weak self] in
            let error = await AppDevFeedback.tryPatch(patch, thread: id)
            guard let self else { return }
            self.patchBusy = nil
            self.patchErrors[messageID] = error
            self.render(scrollToEnd: false)
            if error == nil { UIAccessibility.post(notification: .announcement, argument: "You\u{2019}re trying this fix") }
        }
    }

    private func goBackTapped() {
        AppDevFeedback.revertPatch()
        render(scrollToEnd: false)
    }

    @objc private func screenshotTapped() {
        view.endEditing(true)
        navigationController?.pushViewController(ScreenshotViewController(threadID: threadID), animated: true)
    }

    // MARK: Answering

    func textViewDidChange(_ textView: UITextView) {
        placeholder.isHidden = !input.text.isEmpty
        resizeInput()
        updateSend()
    }

    func textViewDidBeginEditing(_ textView: UITextView) {
        if let sheet = navigationController?.sheetPresentationController, sheet.selectedDetentIdentifier != .large {
            sheet.animateChanges { sheet.selectedDetentIdentifier = .large }
        }
    }

    /// One line to about four, then it scrolls.
    private func resizeInput() {
        guard input.bounds.width > 0, let font = input.font else { return }
        let fit = input.sizeThatFits(CGSize(width: input.bounds.width, height: .greatestFiniteMagnitude)).height
        let most = (font.lineHeight * 4 + input.textContainerInset.top + input.textContainerInset.bottom).rounded(.up)
        let h = min(max(fit, 40), most)
        if let inputHeight, abs(inputHeight.constant - h) > 0.5 { inputHeight.constant = h }
    }

    private func updateSend() {
        let hasText = !input.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        sendButton?.isEnabled = hasText && pending == nil && thread != nil
    }

    private func showError(_ message: String?) {
        errorLabel.text = message
        errorLabel.isHidden = message == nil
    }

    private func sendTapped() {
        let words = input.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !words.isEmpty, pending == nil, thread != nil else { return }
        guard words.count <= Self.maxLength else { showError("Keep it under 2,000 characters."); return }
        showError(nil)
        pending = words
        input.text = ""
        textViewDidChange(input)
        render(scrollToEnd: true)
        let id = threadID
        Task { [weak self] in
            let result = await AppDevFeedback.postMessage(thread: id, text: words)
            guard let self else { return }
            self.pending = nil
            switch result {
            case .success(let message):
                if var t = AppDevFeedback.threads.first(where: { $0.id == id }) ?? self.thread {
                    if !t.replies.contains(where: { $0.id == message.id }) { t.messages = t.replies + [message] }
                    self.thread = t
                }
            case .failure(let error):   // the words come back to the field, the reason under it
                if self.input.text.isEmpty {
                    self.input.text = words
                    self.textViewDidChange(self.input)
                }
                self.showError(error.message)
            }
            self.render(scrollToEnd: true)
            self.updateSend()
        }
    }
}

/// The marked screenshot of a report, full size; pinch or double-tap to zoom.
final class ScreenshotViewController: UIViewController, UIScrollViewDelegate {
    let threadID: String
    private let scroll = UIScrollView()
    private let imageView = UIImageView()
    private let spinner = UIActivityIndicatorView(style: .medium)

    init(threadID: String) {
        self.threadID = threadID
        super.init(nibName: nil, bundle: nil)
        title = "Screenshot"
    }
    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemGroupedBackground
        AppDevFeedback.styleBar(navigationItem)
        scroll.delegate = self
        scroll.minimumZoomScale = 1
        scroll.maximumZoomScale = 4
        scroll.contentInsetAdjustmentBehavior = .never
        imageView.contentMode = .scaleAspectFit
        imageView.isAccessibilityElement = true
        imageView.accessibilityLabel = "Your screenshot"
        scroll.addSubview(imageView)
        view.addSubview(scroll)
        view.addSubview(spinner)
        for v in [scroll, spinner] { v.translatesAutoresizingMaskIntoConstraints = false }
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 8),
            scroll.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -8),
            scroll.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 16),
            scroll.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            spinner.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            spinner.centerYAnchor.constraint(equalTo: view.centerYAnchor),
        ])
        let double = UITapGestureRecognizer(target: self, action: #selector(doubleTapped(_:)))
        double.numberOfTapsRequired = 2
        scroll.addGestureRecognizer(double)

        imageView.image = AppDevFeedback.fullShots.object(forKey: threadID as NSString) ?? AppDevFeedback.thumbs[threadID]
        if AppDevFeedback.fullShots.object(forKey: threadID as NSString) == nil {
            spinner.startAnimating()
            let id = threadID
            Task { [weak self] in
                let image = await AppDevFeedback.screenshot(thread: id)
                guard let self else { return }
                self.spinner.stopAnimating()
                if let image { self.imageView.image = image }
                else if self.imageView.image == nil { self.title = "No screenshot" }
            }
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        guard scroll.zoomScale == 1 else { return }
        imageView.frame = CGRect(origin: .zero, size: scroll.bounds.size)
        scroll.contentSize = scroll.bounds.size
    }

    func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }

    @objc private func doubleTapped(_ tap: UITapGestureRecognizer) {
        if scroll.zoomScale > 1 { scroll.setZoomScale(1, animated: true); return }
        let p = tap.location(in: imageView)
        let size = CGSize(width: scroll.bounds.width / 2.5, height: scroll.bounds.height / 2.5)
        scroll.zoom(to: CGRect(x: p.x - size.width / 2, y: p.y - size.height / 2, width: size.width, height: size.height), animated: true)
    }
}
