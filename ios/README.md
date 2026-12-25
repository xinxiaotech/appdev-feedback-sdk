# AppDev Feedback for iOS

Shake to send feedback to AppDev, like TestFlight's: a screenshot the tester can draw on, a few words or a voice note, device details. One Swift file, no dependencies, UIKit (works in SwiftUI apps), iOS 15+, Swift 5.9+ and Swift 6 clean.

**Add it:** drop `AppDevFeedback.swift` into the app target (Xcode, XcodeGen or Bazel: it is just a source file), then once at launch, in `App.init` or `application(_:didFinishLaunchingWithOptions:)`:

```swift
AppDevFeedback.start(key: "fb_...")          // server defaults to https://appdev.agent4.xyz
```

Options: `AppDevFeedback.askContact = true` (an optional contact field), `shakeEnabled = false`, `voiceEnabled = false` (no voice notes), `AppDevFeedback.show()` to open the sheet from a button, and `AppDevFeedback.showConversations()` to open the chat ("Your feedback", below) from a button or a menu.

**Voice notes:** the sheet has a "Voice note" pill under the text field: tap to record (red dot, elapsed time, tap Stop), then play it back, delete it, or record again to replace it. At most 120 s a note (it stops by itself), AAC in .m4a, about 240 KB a minute. A report can be just a voice note. The pill only shows when `voiceEnabled` is true (the default) and the app declares the microphone in its Info.plist (without the key, asking would crash the app):

```xml
<key>NSMicrophoneUsageDescription</key>
<string>Record a voice note with your feedback.</string>
```

The microphone is asked for on the first tap; if it was refused, the sheet says to allow it in Settings. Recording uses the `.playAndRecord` audio session and puts the app's previous category back when it stops; closing the sheet stops recording and playback and deletes the temp file.

**What is sent** (`POST {server}/feedback/v1/{key}`, JSON): the text, the screenshot with the marks (JPEG, at most 2000 px), whether it was marked, an optional contact, the voice note (`voice`: base64 .m4a, AAC-LC mono 22.05 kHz 32 kbps, at most 120 s and under 2 MB; `voiceSeconds`: its length; both `null` without one), a random per-install token, and device details (model, iOS, app version and build, locale, screen, appearance, text size, battery, free disk, network, install source, the screen's view controller, seconds since launch). No name, account or location. In a Match app that sets `AppDevFeedback.replay`, also `matchReplay`: what the person tapped, with every value masked on the phone. They can leave it out, or turn on "Include what the screen showed" (off for every new report), and then the values go as they were and may hold names, places and what they typed; only passwords stay masked. A failed send (voice note included) is kept in Application Support/AppDevFeedback/outbox and retried at the next launch or return to the foreground; "What's sent" in the sheet lists the real values.

**Replies:** at launch, on each return to the foreground, and every 60 s for 10 minutes after a send, it asks `GET {server}/feedback/v1/{key}/replies?token=…&after=…` for anything new. A new reply shows once as a banner at the top of the app (the same pill as "Feedback sent", not a modal): "<App name> replied" and its first line; tap it to open that conversation (Back goes to the list). It hides itself after about 6 s; there is never more than one: several new replies say "N new replies" and open the list. Nothing is announced while the feedback sheet is open (it waits until the sheet closes), nor for a conversation that is on screen, which just shows the new bubble.

**The chat ("Your feedback"):** a page sheet (medium and large) with every report this install sent, newest activity first (`GET …/threads?token=…`, at most 50): the marked screenshot as a thumbnail (`GET …/threads/{id}/screenshot?token=…`, kept in memory for the session) or a mic or note glyph, the note's first line (or "Voice note 0:08" / "Screenshot"), the last message, when, a blue dot when the makers wrote since the person last looked, and a green "Fixed" tag. Pull to refresh; it also refreshes each time it shows. With nothing sent yet it says "No feedback yet. Shake your phone to send some." with a "Send feedback" pill. A conversation shows the report as the person's own bubble on the right (screenshot, tap for the full one with zoom; the note; "Voice note 0:08" and its transcript in small print), then the messages: the makers' on the left under "<App name> team", with an "Install test build" pill when a message carries a build for iOS (or for no platform in particular), the person's own on the right. At the bottom a field (grows to about four lines, stays above the keyboard) and a Send pill: the reply shows at once as "Sending…" (`POST …/threads/{id}/messages` with `{token, text}`, at most 2000 characters) and is replaced by the server's message; if it fails the text goes back in the field with the reason under it (offline, "Too many messages. Try again in a minute.", the server's own error for a bad text). There is no outbox for replies. An open conversation refreshes every 10 s and counts as read. The sheet's nav bar has a chat-bubble button to the list once this install has sent feedback. Replies shown before this version (as alerts) are not counted as unread.

**Fixes to try (Match JSX patches):** a reply can carry a fix instead of a test build: a few JavaScript bundles for some of the app's screens (TSX screens bundled to JS and rendered natively), which the app loads in place of its own. In the wire format the message's `build` has a `patch` (`{id: "mp_…", screens: [...], manifest: "https://…/manifest.json"}`, `platform: null` for any platform); a build with a patch is never shown as an install link. The SDK stays generic: it downloads the manifest and each bundle, checks every bundle itself (its SHA-256 must equal the manifest entry's `sha256`, its size the entry's `bytes`, and its id must be one of the patch's `screens`; otherwise "The fix could not be checked"), and hands the result to a handler the app registers. Loading the bundles is the app's job:

- `AppDevFeedback.onPatch: (@MainActor (AppDevFeedbackPatch) -> Bool)?` loads a patch (`id`, `screens`, `bundles`: screen id → verified JS bytes, `manifest`: the manifest JSON as fetched) and returns true when the app took it. Main thread.
- `AppDevFeedback.onPatchRevert: (@MainActor (String) -> Void)?` puts the app back on its own bundles for that patch id. Main thread.
- `AppDevFeedback.activePatch: String?` (read-only) is the patch the person is trying, kept across launches. Only one at a time: trying another first calls `onPatchRevert` for the old one.

In the conversation, a makers' bubble with a fix has a "Try the fix" pill (without an `onPatch` handler it just says "This fix comes with the next update"). Tap: "Getting the fix…" while it downloads and checks off the main thread, then `onPatch`. If the app took it, the bubble says "You're trying this fix" with a "Go back" pill (calls `onPatchRevert`), with "Does it work? Tell them below." under it, and the list tags that conversation "Trying a fix"; otherwise the bubble says "The fix could not be loaded" (or "could not be checked") and the pill comes back. The reply banner says "<App name> sent a fix".

For an app with its own over-the-air bundle store: write the bundles to an override location, validate them with the app's own renderer, and reload the screen. Keep the override across launches the way the store keeps its own bundles; `activePatch` remembers which fix it is.

```swift
AppDevFeedback.onPatch = { patch in
    let dir = BundleStore.overrideDirectory(patch: patch.id)       // e.g. Application Support/bundles/override/mp_…
    for (screen, js) in patch.bundles {
        guard (try? js.write(to: dir.appendingPathComponent("\(screen).js"), options: .atomic)) != nil,
              MatchRenderer.smokeRender(js, screen: screen)          // the app's own check, as for any OTA bundle
        else { BundleStore.removeOverride(patch: patch.id); return false }
    }
    BundleStore.useOverride(patch: patch.id, screens: patch.screens)
    MatchRenderer.reload(screens: patch.screens)
    return true
}
AppDevFeedback.onPatchRevert = { id in
    BundleStore.removeOverride(patch: id)
    MatchRenderer.reloadAll()
}
```

**Updates pushed to you (Match apps):** with `onPatch` set, the makers can also send new Match screens to chosen people without a store release (AppDev's `match_push`): the installs that sent some reports, people by who they are in the app (`AppDevFeedback.identify(_ user: String?)`: an account id or email, kept across launches), every install of some builds, or everyone. At launch and on each return to the foreground (at most once a minute) the SDK asks `GET {server}/feedback/v1/{key}/pushes?token=…&platform=ios&build=…&version=…&user=…`, takes the newest push it has not answered, and either applies it through `onPatch` at once ("<App name> updated for you", with a Go back button) or asks first ("<App name> has an update for you": Try it / Not now). It reports what happened (`POST …/pushes/{id}/state`: delivered, applied, declined, failed, reverted, unsupported), reverts a push the makers took back, and `activePush` says which push the app runs. `AppDevFeedback.goBack()` returns to the app's own screens (a fix or a push). Every report carries `activePatch`, so the makers know what the person was trying. How a Match app takes patches: https://appdev.agent4.xyz/feedback/match-patch.md
