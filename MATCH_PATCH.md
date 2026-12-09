# Match patches and pushes — how a Match app takes them

A **patch** is new code for one or more Match screens (github.com/matchui/Match: TSX screens drawn natively by UIKit
and Compose): a few KB of JavaScript, the same bundles `node match/bin/match.mjs jsx` makes, for the screens a change
touches. AppDev sends a patch two ways, both without a store release:

- **A fix in a feedback reply** (`match_patch`): the people who reported a problem tap **Try the fix** in the app's
  feedback chat, the screens reload with it, and they say whether it works.
- **A push** (`match_push`): the same patch for people AppDev picks: the installs that sent some reports, people by
  who they are in the app (`AppDevFeedback.identify`), every install of some builds, or everyone. It goes in at once
  ("apply", with a way back) or after asking ("offer": "Try it" / "Not now"). The makers see who has it, can take it
  back, and it ends by itself after its days.

When a change is good for everyone it is merged and reaches every phone through the app's next build (or its OTA
bundle updates); the patch was only for the people it was sent to.

This page is for the app's side. The feedback SDK (`AppDevFeedback`, see [the SDK guide](https://appdev.agent4.xyz/feedback/sdk.md))
does the transport and the integrity check; Match's `MatchPatchStore` keeps the patch and its screens use it.

## The Match Starter does all of this already

Apps started in AppDev with the Match framework (xinxiaotech/appdev-starter-match) compile the SDK and the patch store
from `match/` and wire them in `StarterApp` (iOS `ios/Starter/StarterApp.swift`, Android
`android/app/src/main/java/app/appdev/starter/StarterApp.kt`); AppDev's `feedback_setup` only fills in the key.
Other Match apps add the lines below.

## The whole loop

1. Someone reports a problem (shake → feedback), with the Match screen it came from. It reaches the app's AppDev agent.
2. The agent fixes the TSX (`match-screens/screens/<id>/`), checks it with `match_preview` (seconds, no build: the web
   lane, and with `native` Match's Compose renderer), then calls `match_patch` with the feedback numbers and a reply,
   or `match_push` with who should get it. AppDev builds the bundles from the agent's checkout on its build Mac and keeps
   those of the changed screens as a patch (`mp_…`).
3. The SDK downloads the patch manifest and bundles, checks every bundle's SHA-256, and calls the app's `onPatch`.
4. `MatchPatchStore.apply` validates every bundle in the app's own engine and keeps them, all or nothing; the screens
   reload from it at once.
5. The person answers (in the chat, or by shaking: the report says which patch they were trying). Going back
   (`onPatchRevert`) clears the store; a push says what happened to it (applied, declined, reverted, failed).

## What the SDK hands you

```swift
// iOS
public struct AppDevFeedbackPatch: Sendable {
    public let id: String              // "mp_…"
    public let screens: [String]       // screen ids, e.g. ["home"]
    public let bundles: [String: Data] // screen id → bundle bytes (SHA-256 already checked)
    public let manifest: Data          // the manifest JSON as fetched (schemaVersion, each bundle's minSchema, sha256)
}
AppDevFeedback.onPatch: (@MainActor (AppDevFeedbackPatch) -> Bool)?   // load it; true when taken
AppDevFeedback.onPatchRevert: (@MainActor (String) -> Void)?          // go back to the app's own bundles
AppDevFeedback.activePatch: String?   // the patch on show, or nil
AppDevFeedback.activePush: String?    // the push it came in (px_…), or nil
AppDevFeedback.identify(_ user: String?)  // who is using the app, so a push can name them
AppDevFeedback.goBack()               // the app's own screens again (a settings row "Go back to the released version")
```

```kotlin
// Android (object app.appdev.feedback.AppDevFeedback)
class AppDevFeedbackPatch(val id: String, val screens: List<String>, val bundles: Map<String, ByteArray>, val manifest: String)
AppDevFeedback.onPatch: ((AppDevFeedbackPatch) -> Boolean)?
AppDevFeedback.onPatchRevert: ((String) -> Unit)?
AppDevFeedback.activePatch / activePush: String?
AppDevFeedback.identify(user: String?)
AppDevFeedback.goBack()
```

Without `onPatch` the chat shows "This fix comes with the next update" and pushes are answered "unsupported": nothing
breaks.

## Wiring it (any Match app)

iOS (`match/packages/ios/MatchUI/MatchPatchStore.swift` and `AppDevFeedback/AppDevFeedback.swift` in the app target;
`MUAppModel`, the UIKit host's model, already reads the patch first and reloads when it changes):

```swift
MatchPatchStore.shared.validator = { code, id in
    guard let runtime = try? MatchJSXRuntime(script: code) else { return false }
    return runtime.screen() != nil && runtime.lastJsError == nil
}
AppDevFeedback.onPatch = { MatchPatchStore.shared.apply(id: $0.id, manifest: $0.manifest, bundles: $0.bundles) }
AppDevFeedback.onPatchRevert = { _ in MatchPatchStore.shared.clear() }
AppDevFeedback.start(key: "fb_…")
```

Android (`match/packages/android/src/main/kotlin` as a Kotlin source folder; `MatchPatchStore` is `match.MatchPatchStore`):

```kotlin
MatchPatchStore.validator = { code, id -> /* boot it in your JS engine and render one screen */ }
MatchPatchStore.shippedStamp = { id -> MatchBundleStore.builtStamp(yourBundledOrCachedSource(id) ?: "") }
AppDevFeedback.onPatch = { p -> MatchPatchStore.apply(context, p.id, p.manifest, p.bundles) }
AppDevFeedback.onPatchRevert = { MatchPatchStore.clear(context) }
// each screen loads MatchPatchStore.source(context, id) first, and observes MatchPatchStore.changed to reload
```

Attach the Match screen to reports so the agent knows where the person was: `AppDevFeedback.reportTransform` adding
`matchContext: { screenId, sourceFile }` (the Starter does), or `MatchDevLiveReload`'s context in debug builds.

## What the store does

1. **All or nothing.** Every bundle is checked (`minSchema` against the app's, then `validator`) before any is written.
2. **One at a time.** A new patch replaces the old one; the SDK reverts the previous one first.
3. **Out of the OTA cache.** Patches live in `match-patch/`, never in `match-bundles/`.
4. **It ends by itself**: when the app build changes, when the bundle the app would show without it was built later
   than the patch (an update or an OTA bundle made after it: the bundles' `/*match-built:…*/` stamps), when OTA ships
   the same SHA-256 (`clearIfSuperseded`), after 14 days, or when a patched screen does not boot.
5. **Reload.** iOS posts `MatchPatchStore.changedNotification`; Android bumps `MatchPatchStore.changed`.

## Pushes on the wire

At launch and when the app comes to the front (at most once a minute) the SDK asks
`GET https://appdev.agent4.xyz/feedback/v1/<key>/pushes?token=…&platform=ios|android&build=…&version=…&user=…` and gets
`{ pushes: [{ id, mode, note, at, expires, patch: { id, screens, manifest } }], revoked: [ids] }`. It takes the newest
push it has not answered (one at a time; a push it answered is never asked again), applies it through `onPatch`, and
says what happened with `POST …/pushes/<id>/state` `{ token, state, error? }` (delivered, applied, declined, failed,
reverted, unsupported). A push in `revoked` that the app runs is reverted. `user` is what the app passed to
`identify` (an account id or email, at most 120 characters); it is kept by AppDev only for targeting and the push list.

## Checking it

- `match_preview` before sending (and its `native` lane for Compose); `match_pushes` lists who has a push and how it went.
- End to end: send yourself feedback from a debug build, `match_patch` it (or `match_push` with your install), open
  the chat, Try the fix, check the screen, Go back.

## Limits

- Only Match JSX screens: native code (Swift, Kotlin, slots, the hosts) needs a build.
- Strings: a bundle packs the catalog keys the oldest supported app lacks (`__MATCH_STRINGS__`), so new wording works.
- A patch is for the people it was sent to. Everyone else gets the change in the next build or OTA bundle update.
