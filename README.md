# AppDev Feedback SDK

In-app feedback for iPhone and Android apps. People shake the phone (or tap your "Send feedback" button), draw on a
screenshot of the screen they are on, type a note or **record a voice note**, and send. Replies come back inside the
app as a small chat ("Your feedback"), where they can answer back. No account, login or contact details needed from them.

- **iOS** — [`ios/AppDevFeedback.swift`](ios/AppDevFeedback.swift): one Swift file, UIKit or SwiftUI, iOS 15+, Swift 6 clean, no dependencies. [README](ios/README.md)
- **Android** — [`android/AppDevFeedback.kt`](android/AppDevFeedback.kt): one Kotlin file, Views or Compose, minSdk 24, no dependencies. [README](android/README.md)
- **Anything else** — a small JSON-over-HTTP protocol, documented in [AGENTS.md](AGENTS.md).

## Get a key

Sign in at [appdev.agent4.xyz](https://appdev.agent4.xyz/?apps=feedback), open **Feedback SDK** and make a key
(`fb_…`). The page gives you a one-paragraph instruction to paste to your coding agent (Claude Code, Codex, Cursor…);
it reads [AGENTS.md](AGENTS.md) and adds the SDK for you.

Reports (screenshot, note, voice note and its transcript, device details) show up on the Feedback page and through a
REST API. Connect the key to an app imported from GitHub on AppDev and its agent triages the reports, fixes what it
can, ships a test build and replies.

## Fixes without a store build (Match JSX apps)

Apps built on Match JSX can take a fix straight from a reply: the person taps **Try the fix** and the app loads the
patched screens through its `onPatch` handler. See [MATCH_PATCH.md](MATCH_PATCH.md).

## By hand

```swift
// iOS: add AppDevFeedback.swift to the app target, NSMicrophoneUsageDescription to Info.plist (for voice notes)
AppDevFeedback.start(key: "fb_…")
```

```kotlin
// Android: add AppDevFeedback.kt (package app.appdev.feedback), INTERNET and RECORD_AUDIO to the manifest
AppDevFeedback.start(application, key = "fb_…")
```

## License

MIT
