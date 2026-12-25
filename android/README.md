# AppDev feedback for Android

Shake the phone to send feedback to the app's makers in AppDev: a screenshot you can draw on, a note and, if the app allows the microphone, a voice note. No login, no account. One Kotlin file, plain Android Views, no dependencies (minSdk 24); works in Compose and View apps alike.

**Add it:** copy `AppDevFeedback.kt` into the app module (package `app.appdev.feedback`), add `<uses-permission android:name="android.permission.INTERNET"/>` to the manifest, and call once in `Application.onCreate` (or the first activity's `onCreate` with `this.application`):

```kotlin
AppDevFeedback.start(application, key = "fb_...")   // server defaults to https://appdev.agent4.xyz
```

**Voice notes:** add `<uses-permission android:name="android.permission.RECORD_AUDIO"/>` to the manifest and the sheet gets a "Voice note" pill (without that line it never shows, and the SDK never asks for the microphone). The first tap asks for the microphone; the answer goes to your activity, so the person taps again once it is allowed (after a lasting no, it points them to Settings). Up to 120 s per note (AAC in .m4a, mono, 22.05 kHz, 32 kbps, well under 2 MB), recorded into `cacheDir`, playable and deletable before sending; recording again replaces it. A voice note alone is enough to send. Recording and playback stop when the sheet closes or the app goes to the background, and the file is deleted once sent or discarded.

Options: `AppDevFeedback.askContact = true` (optional email/name field), `voiceEnabled = false` (no voice notes even with `RECORD_AUDIO`), `shakeEnabled = false`, `AppDevFeedback.show(activity)` for a "Send feedback" menu item, and `AppDevFeedback.showConversations(activity)` for a "Your feedback" one. `ACCESS_NETWORK_STATE`, if the app has it, adds the network type.

**What is sent** (`POST /feedback/v1/{key}`): the note, the marked screenshot (JPEG, at most 2000 px), the voice note if there is one (`voice`: base64 of the .m4a, and `voiceSeconds`: its length; both `null` without one), a random install token, and device details: model, Android version, language and region, time zone, screen, text size, dark mode, battery, storage, memory, network, app version and build, install source, the current activity's name. In a Match app that sets `AppDevFeedback.replay`, also `matchReplay`: what the person tapped, with every value masked on the phone. They can leave it out, or turn on "Include what the screen showed" (off for every new report), and then the values go as they were and may hold names, places and what they typed; only passwords stay masked. Unsent feedback waits in `filesDir/appdev-feedback/outbox/` and is retried on the next start or resume.

**Your feedback (the chat):** `AppDevFeedback.showConversations(activity)` opens a full-screen list, "Your feedback": one row per report this install sent (newest activity first, at most 50) with its screenshot or a mic/note glyph, the first line of the note, the last message, a date, a dot when the makers wrote something not yet read, and "Fixed" once it is. Pull down to refresh; it also refreshes on open. A row opens the conversation: their report as their own first bubble (screenshot, tap to see it whole; note; voice note length and transcript), then the makers' replies on the left ("<App> team", with an "Install test build" pill when a reply carries an Android test build) and their own answers on the right. They can write back (up to 2000 characters): the message shows as "Sending…" at once; if it fails, the text goes back into the field with the reason under it. An open conversation refreshes every 10 s; Back goes to the list. The feedback sheet gets a chat icon to the same list once this install has sent feedback. Empty list: "No feedback yet. Shake your phone to send some." and a "Send feedback" pill.

**How replies appear:** on start, on each resume, and every minute for ten minutes after a send, it asks `GET /feedback/v1/{key}/replies` with the install token. A new reply shows once, as a small banner at the top of the app ("<App> replied" and its first line) that goes after 6 s; a tap opens that conversation (the list under it). Several at once make one "N new replies" banner that opens the list. Nothing pops up while the feedback sheet is open; with the chat open, it just refreshes.

**Fixes to try (Match JSX patches):** for an app built on Match JSX (TSX screens bundled to JavaScript, rendered natively), a reply can carry a patch instead of a test build: a few JS bundles that fix some screens, which the app itself loads in place of its own. The SDK stays generic: it fetches the patch and checks it, the app loads it. Three members:

- `AppDevFeedback.onPatch: ((AppDevFeedbackPatch) -> Boolean)?`: loads a patch; return `true` when the app took it. `AppDevFeedbackPatch` has `id` (`mp_…`), `screens` (screen ids), `bundles` (screen id → the bundle's bytes) and `manifest` (the manifest JSON as fetched).
- `AppDevFeedback.onPatchRevert: ((String) -> Unit)?`: go back to the app's own bundles for that patch id.
- `AppDevFeedback.activePatch: String?` (read-only): the patch the person is trying, or `null`. Kept across launches (with its conversation), so keep your override across launches too.

Both handlers are called on the main thread. In the conversation, a makers' bubble with a patch shows a "Try the fix" pill (without `onPatch`, just "This fix comes with the next update"). A tap shows "Getting the fix…" while the SDK downloads the manifest and every bundle off the main thread and **checks them itself**: the manifest must be for that patch, every bundle's `id` must be one of the patch's `screens`, and the SHA-256 of its bytes must equal the manifest's `sha256`; otherwise "The fix could not be checked" and `onPatch` is never called. A download failure, or `onPatch` returning `false`, says "The fix could not be loaded" and the pill comes back. Once taken, the bubble says "You're trying this fix" with a "Go back" pill (calls `onPatchRevert`), a line under it asks "Does it work? Tell them below.", and the conversation's row in the list says "Trying a fix". One patch at a time: trying another first calls `onPatchRevert` for the old one. The banner for such a reply says "<App> sent a fix".

A handler for an app with an over-the-air bundle store (which already verifies and smoke-renders bundles):

```kotlin
AppDevFeedback.onPatch = { patch ->
    val dir = File(filesDir, "matchjsx/override/${patch.id}").apply { deleteRecursively(); mkdirs() }
    patch.bundles.forEach { (screen, js) -> File(dir, "$screen.js").writeBytes(js) }
    // your renderer's own check: every bundle loads and renders before any screen switches to it
    if (bundleStore.validate(dir, patch.screens)) {
        bundleStore.useOverride(patch.id, dir, patch.screens)   // persisted: survives a relaunch
        patch.screens.forEach { screenHost.reload(it) }
        true
    } else {
        dir.deleteRecursively()
        false
    }
}
AppDevFeedback.onPatchRevert = { id ->
    bundleStore.clearOverride(id)
    File(filesDir, "matchjsx/override/$id").deleteRecursively()
    screenHost.reloadAll()
}
```

The wire: a team message's (or reply's) `build` with a `patch` (`{"id","screens","manifest"}`, `"platform": null` for any platform) is a patch, never an install link. `GET <manifest>` → `{"schemaVersion":1,"patch","at","note","bundles":[{"id","version","minSchema","sha256","bytes","url"}]}`; each `url` gives the bundle's bytes. URLs must be https (plain http only when the SDK's `server` is http). Limits: 8 MB a bundle, 24 MB a patch.

**Endpoints the chat uses** (all with the install token): `GET {base}/threads?token=`, `GET {base}/threads/{id}/screenshot?token=` (thumbnails, kept in memory), `POST {base}/threads/{id}/messages` with `{"token","text"}`, where `{base}` is `{server}/feedback/v1/{key}`. Read state stays on the phone (`SharedPreferences` "appdev.feedback").

**Updates pushed to you (Match apps):** with `onPatch` set, the makers can also send new Match screens to chosen people without a store release (AppDev's `match_push`): the installs that sent some reports, people by who they are in the app (`AppDevFeedback.identify(user: String?)`: an account id or email, kept across launches), every install of some builds, or everyone. At launch and on each return to the foreground (at most once a minute) the SDK asks `GET {server}/feedback/v1/{key}/pushes?token=…&platform=android&build=…&version=…&user=…`, takes the newest push it has not answered, and either applies it through `onPatch` at once ("<App name> updated for you", with a Go back button) or asks first ("<App name> has an update for you": Try it / Not now). It reports what happened (`POST …/pushes/{id}/state`: delivered, applied, declined, failed, reverted, unsupported), reverts a push the makers took back, and `activePush` says which push the app runs. `AppDevFeedback.goBack()` returns to the app's own screens (a fix or a push). Every report carries `activePatch`, so the makers know what the person was trying. How a Match app takes patches: https://appdev.agent4.xyz/feedback/match-patch.md
