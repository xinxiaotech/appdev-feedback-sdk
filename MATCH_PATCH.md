# Match JSX patches — how a Match app adopts them

A **patch** is a fix to one or more Match JSX screens, sent to the people who reported a problem instead of a
TestFlight or Play build. It is a few KB of JavaScript: the same bundles `node match/jsx/build.mjs` makes, for the
screens the fix touches. The person taps **Try the fix** in the app's feedback chat, the app loads the patched
screens in place of its own, and they say whether it works. When it does, the change is pushed and reaches every
phone through the app's normal bundle updates (`/api/match-bundles/manifest`); the patch was only for them.

This page is for the app's side. The feedback SDK (`AppDevFeedback`, see [AGENTS.md](AGENTS.md))
does the transport and the integrity check; the app decides how its screens load the bundles, because only it knows
its renderer.

## The whole loop

1. Someone reports a problem (shake → feedback). It reaches the app's AppDev agent.
2. The agent fixes the TSX in `match/jsx/`, checks it with `match_preview` (a quick render, seconds), then calls
   `match_patch` with the feedback numbers and a reply. AppDev builds the bundles from the agent's checkout on its
   build Mac, keeps the bundles of the changed screens as a patch (`mp_…`), and replies to each report.
3. In the app's feedback chat the reply has a **Try the fix** button (only if the app registered a patch handler).
4. The SDK downloads the patch manifest and bundles, checks every bundle's SHA-256, then calls the app's handler.
5. The app validates and installs the bundles as a **patch tier** above its own bundles, and the screens use them.
6. The person answers in the chat ("works now" / "still wrong"); the answer reaches the agent.
7. Confirmed: the agent pushes the change; the app's normal OTA update ships it to everyone. The patch ends.

## What the SDK hands you

The reply's `build` carries `patch: { id, screens, manifest }`. The manifest has the shape of the app's own OTA
manifest, plus the patch's id and note:

```json
{
  "schemaVersion": 1,
  "patch": "mp_3f…",
  "at": 1796575472563,
  "note": "Fixed the padding of Choose photo",
  "bundles": [
    { "id": "trail_detail", "version": "1.0.0", "minSchema": 1, "sha256": "5124…", "bytes": 20709,
      "url": "https://appdev.agent4.xyz/feedback/v1/fb_…/patches/mp_3f…/trail_detail.js" }
  ]
}
```

The SDK fetches it, downloads each bundle, refuses the patch if any SHA-256 differs or a bundle names a screen
outside `screens`, and then calls your handler on the main thread:

```swift
// iOS
public struct AppDevFeedbackPatch: Sendable {
    public let id: String             // "mp_…"
    public let screens: [String]      // screen ids, e.g. ["trail_detail"]
    public let bundles: [String: Data] // screen id → bundle bytes (SHA-256 already checked)
    public let manifest: Data         // the manifest JSON as fetched (minSchema, version, note)
}
AppDevFeedback.onPatch: (@MainActor (AppDevFeedbackPatch) -> Bool)?   // load it; true when taken
AppDevFeedback.onPatchRevert: (@MainActor (String) -> Void)?          // go back to your own bundles
AppDevFeedback.activePatch: String?                                   // the patch being tried, or nil
```

```kotlin
// Android
class AppDevFeedbackPatch(val id: String, val screens: List<String>, val bundles: Map<String, ByteArray>, val manifest: String)
AppDevFeedback.onPatch: ((AppDevFeedbackPatch) -> Boolean)?
AppDevFeedback.onPatchRevert: ((String) -> Unit)?
AppDevFeedback.activePatch: String?
```

Without `onPatch` the chat shows "This fix comes with the next update" and no button: nothing breaks.

## What the app does: a patch tier

OnlyTrails loads each JSX screen through a two-tier cascade (`MatchJSXCore.makeWithFallback`: validated OTA cache,
then the compiled-in bundle). A patch adds a tier **in front**:

```
1. patch       Application Support/match-patch/<screen>.js   (filesDir/match-patch/ on Android)   ← new
2. OTA cache   Application Support/match-bundles/<screen>.js
3. bundled     the app's own Shared/match-bundles/<screen>.js
```

Rules the handler and the tier keep:

1. **All or nothing.** Validate every bundle before writing any: `minSchema <= MatchBundleStore.supportedSchemaVersion`
   (read it from `manifest`), and `MatchJSXCore.validateBundle(code:expectedId:)` (Android:
   `MatchJSXCore.validateBundle(code, expectedId)`), the same smoke render the OTA store uses. Any failure → return
   `false`, write nothing.
2. **One patch at a time.** Taking a new patch replaces the old one (the SDK also reverts the previous one first).
3. **Atomic write, then remember.** Write the bundles to a temporary folder, move it into place, and store the patch
   id, its screens, and the app build that took it (`CFBundleVersion` / `versionCode`).
4. **Reload what is on screen.** Screens build their core when they appear (`makeCore:`), so a patch shows the next
   time a patched screen opens. Better: post a notification (`.matchPatchChanged`) that `MatchHostView` /
   `MatchScreenHost` observe to make their core again, so the person sees the fix at once.
5. **A fault ends the patch.** If a patched core faults at runtime, drop the whole patch (not only that screen), the
   way the OTA tier quarantines: the screens fall back to the cache or the bundled bundle.
6. **It ends by itself.** Drop the patch when the app build changes (an update shipped), when the OTA manifest brings a
   bundle with the same SHA-256 as the patch's (the fix reached everyone), or after 14 days.
7. **Go back.** `onPatchRevert(id)` deletes the patch folder and posts the same reload notification.
8. **Never in the OTA cache.** Keep patches out of `match-bundles/`: the OTA store's SHA bookkeeping must stay true.

### iOS sketch (OnlyTrails)

```swift
// OnlyTrails/MatchUI/MatchPatchStore.swift
@MainActor
final class MatchPatchStore {
    static let shared = MatchPatchStore()
    private let defaults = UserDefaults.standard
    private var dir: URL? { FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?.appendingPathComponent("match-patch", isDirectory: true) }

    /// The patched source for a screen, if a live patch covers it.
    func source(for id: String) -> String? {
        guard isLive, (defaults.stringArray(forKey: "matchPatch.screens") ?? []).contains(id),
              let url = dir?.appendingPathComponent("\(id).js") else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }

    private var isLive: Bool {
        guard defaults.string(forKey: "matchPatch.id") != nil else { return false }
        let build = Bundle.main.infoDictionary?["CFBundleVersion"] as? String
        let fresh = Date().timeIntervalSince1970 - defaults.double(forKey: "matchPatch.at") < 14 * 86400
        if defaults.string(forKey: "matchPatch.build") != build || !fresh { clear(); return false }
        return true
    }

    func apply(_ patch: AppDevFeedbackPatch) -> Bool {
        struct M: Decodable { struct B: Decodable { let id: String; let minSchema: Int }; let bundles: [B] }
        guard let m = try? JSONDecoder().decode(M.self, from: patch.manifest),
              m.bundles.allSatisfy({ $0.minSchema <= MatchBundleStore.supportedSchemaVersion }) else { return false }
        var sources: [String: Data] = [:]
        for (id, data) in patch.bundles {
            guard let code = String(data: data, encoding: .utf8), MatchJSXCore.validateBundle(code: code, expectedId: id) else { return false }
            sources[id] = data
        }
        guard let dir else { return false }
        let tmp = dir.deletingLastPathComponent().appendingPathComponent("match-patch.tmp", isDirectory: true)
        try? FileManager.default.removeItem(at: tmp)
        do {
            try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
            for (id, data) in sources { try data.write(to: tmp.appendingPathComponent("\(id).js"), options: .atomic) }
            try? FileManager.default.removeItem(at: dir)
            try FileManager.default.moveItem(at: tmp, to: dir)
        } catch { return false }
        defaults.set(patch.id, forKey: "matchPatch.id")
        defaults.set(Array(sources.keys), forKey: "matchPatch.screens")
        defaults.set(Bundle.main.infoDictionary?["CFBundleVersion"] as? String, forKey: "matchPatch.build")
        defaults.set(Date().timeIntervalSince1970, forKey: "matchPatch.at")
        NotificationCenter.default.post(name: .matchPatchChanged, object: nil)
        return true
    }

    func clear() {
        if let dir { try? FileManager.default.removeItem(at: dir) }
        for k in ["matchPatch.id", "matchPatch.screens", "matchPatch.build", "matchPatch.at"] { defaults.removeObject(forKey: k) }
        NotificationCenter.default.post(name: .matchPatchChanged, object: nil)
    }
}
extension Notification.Name { static let matchPatchChanged = Notification.Name("matchPatchChanged") }

// MatchJSXCore.makeWithFallback: the patch tier first
if let patched = MatchPatchStore.shared.source(for: screenId),
   let core = MatchJSXCore(code: patched, expectedId: screenId) {
    let probe = core.screenJSON("")
    if !core.hasFaulted, MatchScreen.decode(probe) != nil { return core }
    MatchPatchStore.shared.clear()          // a fault ends the whole patch
}

// at launch, after AppDevFeedback.start(…)
AppDevFeedback.onPatch = { MatchPatchStore.shared.apply($0) }
AppDevFeedback.onPatchRevert = { _ in MatchPatchStore.shared.clear() }
```

In `MatchBundleStore.refreshIfStale`, after an OTA bundle is accepted, end the patch if that bundle's SHA-256 equals
the patch's for the same screen (keep the patch's SHA-256s from `manifest` when applying).

### Android sketch (OnlyTrails)

```kotlin
// android/app/src/main/java/com/onlytrails/data/MatchPatchStore.kt
object MatchPatchStore {
    private fun dir(c: Context) = File(c.filesDir, "match-patch")
    private fun prefs(c: Context) = c.getSharedPreferences("match.patch", Context.MODE_PRIVATE)
    val changed = MutableStateFlow(0)   // MatchScreenHost collects it and makes its core again

    fun source(c: Context, id: String): String? {
        val p = prefs(c)
        if (p.getString("id", null) == null) return null
        val build = c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode
        if (p.getLong("build", -1) != build || System.currentTimeMillis() - p.getLong("at", 0) > 14 * 86_400_000L) { clear(c); return null }
        if (id !in (p.getStringSet("screens", emptySet()) ?: emptySet())) return null
        return File(dir(c), "$id.js").takeIf { it.exists() }?.readText()
    }

    fun apply(c: Context, patch: AppDevFeedbackPatch): Boolean {
        val m = JSONObject(patch.manifest).getJSONArray("bundles")
        for (i in 0 until m.length()) if (m.getJSONObject(i).optInt("minSchema", 1) > MatchBundleStore.SUPPORTED_SCHEMA) return false
        val codes = patch.bundles.mapValues { it.value.toString(Charsets.UTF_8) }
        if (!codes.all { (id, code) -> MatchJSXCore.validateBundle(code, id) }) return false
        val tmp = File(c.filesDir, "match-patch.tmp").apply { deleteRecursively(); mkdirs() }
        codes.forEach { (id, code) -> File(tmp, "$id.js").writeText(code) }
        dir(c).deleteRecursively()
        if (!tmp.renameTo(dir(c))) return false
        prefs(c).edit().putString("id", patch.id).putStringSet("screens", codes.keys)
            .putLong("build", c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode)
            .putLong("at", System.currentTimeMillis()).apply()
        changed.value++
        return true
    }

    fun clear(c: Context) { dir(c).deleteRecursively(); prefs(c).edit().clear().apply(); changed.value++ }
}

// MatchJSXCore.makeWithFallback: the patch tier first
MatchPatchStore.source(context, screenId)?.let { patched ->
    MatchCore.fromBundle(screenId, patched)?.let { core ->
        if (runCatching { MScreen.parse(core.screenJson("")); !core.fellBack }.getOrDefault(false)) {
            core.onFellBack = { MatchPatchStore.clear(context) }
            return core.withLocale()
        }
        core.close()
    }
    MatchPatchStore.clear(context)
}

// Application.onCreate, after AppDevFeedback.start(…)
AppDevFeedback.onPatch = { MatchPatchStore.apply(this, it) }
AppDevFeedback.onPatchRevert = { MatchPatchStore.clear(this) }
```

(`MatchBundleStore.SUPPORTED_SCHEMA` stands for wherever the Android store keeps its schema version.)

## Checking it

- Unit: a patch with a bad SHA-256 never reaches `onPatch` (the SDK refuses it); a bundle that fails
  `validateBundle` makes `apply` return false and leaves no folder; `makeWithFallback` prefers the patch, and a
  faulting patched core clears the patch.
- End to end: send yourself feedback from a debug build, have the agent `match_patch` it (or call the tool on a test
  report), open the chat, Try the fix, check the screen, Go back.

## Limits

- Only Match JSX screens: a Rust Match UI core, native slots, or anything outside `match/jsx` needs a build.
- Strings: a bundle packs catalog keys the oldest supported app lacks (`__MATCH_STRINGS__`), so new wording works.
- If the app ends a patch by itself (a fault, an app update, 14 days), the feedback chat still says "You're trying this
  fix" until the person taps Go back, which then only calls `onPatchRevert` on a patch already gone: make `clear()`
  safe to call twice.
- A patch is for the people it was sent to. Everyone else gets the fix when it is pushed and the OTA manifest serves it.
