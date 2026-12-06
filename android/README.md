# AppDev feedback for Android

Shake the phone to send feedback to the app's makers in AppDev: a screenshot you can draw on, a note and, if the app allows the microphone, a voice note. No login, no account. One Kotlin file, plain Android Views, no dependencies (minSdk 24); works in Compose and View apps alike.

**Add it:** copy `AppDevFeedback.kt` into the app module (package `app.appdev.feedback`), add `<uses-permission android:name="android.permission.INTERNET"/>` to the manifest, and call once in `Application.onCreate` (or the first activity's `onCreate` with `this.application`):

```kotlin
AppDevFeedback.start(application, key = "fb_...")   // server defaults to https://appdev.agent4.xyz
```

**Voice notes:** add `<uses-permission android:name="android.permission.RECORD_AUDIO"/>` to the manifest and the sheet gets a "Voice note" pill (without that line it never shows, and the SDK never asks for the microphone). The first tap asks for the microphone; the answer goes to your activity, so the person taps again once it is allowed (after a lasting no, it points them to Settings). Up to 120 s per note (AAC in .m4a, mono, 22.05 kHz, 32 kbps, well under 2 MB), recorded into `cacheDir`, playable and deletable before sending; recording again replaces it. A voice note alone is enough to send. Recording and playback stop when the sheet closes or the app goes to the background, and the file is deleted once sent or discarded.

Options: `AppDevFeedback.askContact = true` (optional email/name field), `voiceEnabled = false` (no voice notes even with `RECORD_AUDIO`), `shakeEnabled = false`, and `AppDevFeedback.show(activity)` for a menu item. `ACCESS_NETWORK_STATE`, if the app has it, adds the network type.

**What is sent** (`POST /feedback/v1/{key}`): the note, the marked screenshot (JPEG, at most 2000 px), the voice note if there is one (`voice`: base64 of the .m4a, and `voiceSeconds`: its length; both `null` without one), a random install token, and device details: model, Android version, language and region, time zone, screen, text size, dark mode, battery, storage, memory, network, app version and build, install source, the current activity's name. Unsent feedback waits in `filesDir/appdev-feedback/outbox/` and is retried on the next start or resume.

**Replies:** on start, on each resume, and every minute for ten minutes after a send, it asks `GET /feedback/v1/{key}/replies` with the install token and shows each new reply once in a dialog, with "Install test build" when the reply carries an Android test build link.
