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

**What is sent** (`POST {server}/feedback/v1/{key}`, JSON): the text, the screenshot with the marks (JPEG, at most 2000 px), whether it was marked, an optional contact, the voice note (`voice`: base64 .m4a, AAC-LC mono 22.05 kHz 32 kbps, at most 120 s and under 2 MB; `voiceSeconds`: its length; both `null` without one), a random per-install token, and device details (model, iOS, app version and build, locale, screen, appearance, text size, battery, free disk, network, install source, the screen's view controller, seconds since launch). No name, account or location. A failed send (voice note included) is kept in Application Support/AppDevFeedback/outbox and retried at the next launch or return to the foreground; "What's sent" in the sheet lists the real values.

**Replies:** at launch, on each return to the foreground, and every 60 s for 10 minutes after a send, it asks `GET {server}/feedback/v1/{key}/replies?token=…&after=…` for anything new. A new reply shows once as a banner at the top of the app (the same pill as "Feedback sent", not a modal): "<App name> replied" and its first line; tap it to open that conversation (Back goes to the list). It hides itself after about 6 s; there is never more than one: several new replies say "N new replies" and open the list. Nothing is announced while the feedback sheet is open (it waits until the sheet closes), nor for a conversation that is on screen, which just shows the new bubble.

**The chat ("Your feedback"):** a page sheet (medium and large) with every report this install sent, newest activity first (`GET …/threads?token=…`, at most 50): the marked screenshot as a thumbnail (`GET …/threads/{id}/screenshot?token=…`, kept in memory for the session) or a mic or note glyph, the note's first line (or "Voice note 0:08" / "Screenshot"), the last message, when, a blue dot when the makers wrote since the person last looked, and a green "Fixed" tag. Pull to refresh; it also refreshes each time it shows. With nothing sent yet it says "No feedback yet. Shake your phone to send some." with a "Send feedback" pill. A conversation shows the report as the person's own bubble on the right (screenshot, tap for the full one with zoom; the note; "Voice note 0:08" and its transcript in small print), then the messages: the makers' on the left under "<App name> team", with an "Install test build" pill when a message carries a build for iOS (or for no platform in particular), the person's own on the right. At the bottom a field (grows to about four lines, stays above the keyboard) and a Send pill: the reply shows at once as "Sending…" (`POST …/threads/{id}/messages` with `{token, text}`, at most 2000 characters) and is replaced by the server's message; if it fails the text goes back in the field with the reason under it (offline, "Too many messages. Try again in a minute.", the server's own error for a bad text). There is no outbox for replies. An open conversation refreshes every 10 s and counts as read. The sheet's nav bar has a chat-bubble button to the list once this install has sent feedback. Replies shown before this version (as alerts) are not counted as unread.
