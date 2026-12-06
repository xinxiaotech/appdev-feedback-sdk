# AppDev Feedback for iOS

Shake to send feedback to AppDev, like TestFlight's: a screenshot the tester can draw on, a few words or a voice note, device details. One Swift file, no dependencies, UIKit (works in SwiftUI apps), iOS 15+, Swift 5.9+ and Swift 6 clean.

**Add it:** drop `AppDevFeedback.swift` into the app target (Xcode, XcodeGen or Bazel: it is just a source file), then once at launch, in `App.init` or `application(_:didFinishLaunchingWithOptions:)`:

```swift
AppDevFeedback.start(key: "fb_...")          // server defaults to https://appdev.agent4.xyz
```

Options: `AppDevFeedback.askContact = true` (an optional contact field), `shakeEnabled = false`, `voiceEnabled = false` (no voice notes), and `AppDevFeedback.show()` to open the sheet from a button.

**Voice notes:** the sheet has a "Voice note" pill under the text field: tap to record (red dot, elapsed time, tap Stop), then play it back, delete it, or record again to replace it. At most 120 s a note (it stops by itself), AAC in .m4a, about 240 KB a minute. A report can be just a voice note. The pill only shows when `voiceEnabled` is true (the default) and the app declares the microphone in its Info.plist (without the key, asking would crash the app):

```xml
<key>NSMicrophoneUsageDescription</key>
<string>Record a voice note with your feedback.</string>
```

The microphone is asked for on the first tap; if it was refused, the sheet says to allow it in Settings. Recording uses the `.playAndRecord` audio session and puts the app's previous category back when it stops; closing the sheet stops recording and playback and deletes the temp file.

**What is sent** (`POST {server}/feedback/v1/{key}`, JSON): the text, the screenshot with the marks (JPEG, at most 2000 px), whether it was marked, an optional contact, the voice note (`voice`: base64 .m4a, AAC-LC mono 22.05 kHz 32 kbps, at most 120 s and under 2 MB; `voiceSeconds`: its length; both `null` without one), a random per-install token, and device details (model, iOS, app version and build, locale, screen, appearance, text size, battery, free disk, network, install source, the screen's view controller, seconds since launch). No name, account or location. A failed send (voice note included) is kept in Application Support/AppDevFeedback/outbox and retried at the next launch or return to the foreground; "What's sent" in the sheet lists the real values.

**Replies:** at launch, on each return to the foreground, and every 60 s for 10 minutes after a send, it asks `GET {server}/feedback/v1/{key}/replies?token=…&after=…` and shows each new reply once in an alert, with "Install the Test Build" (the TestFlight link) when the reply carries a build.
