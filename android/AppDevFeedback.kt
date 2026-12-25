// AppDev feedback for Android: shake to send feedback (a marked-up screenshot and a note) to the
// app's AppDev studio, and talk with the app's makers about it in a small in-app chat. One file,
// plain Android Views, no dependencies. minSdk 24. Needs <uses-permission android:name="android.permission.INTERNET"/>;
// <uses-permission android:name="android.permission.RECORD_AUDIO"/> as well turns on voice notes.
//
//   AppDevFeedback.start(application, key = "fb_...")
//   AppDevFeedback.showConversations(activity)   // the person's feedback and the makers' replies
//   AppDevFeedback.onPatch = { patch -> myBundleStore.tryOverride(patch) }   // optional: "Try the fix"
//   AppDevFeedback.identify(user)   // optional: lets the makers send updates (Match pushes) to this person
//
// With onPatch set, the makers can also push Match screens to chosen people (AppDev's match_push): the SDK asks for
// them when the app comes to the front and applies them like a fix, at once or after asking ("Try it").
//
// Shake detection follows the idea of Square's seismic (sustained acceleration over a short
// window, not a single spike); capture follows the PixelCopy-with-draw-fallback approach used by
// telescope. Both Apache-2.0; no code copied.
package app.appdev.feedback

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.Application
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.ColorFilter
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.util.Linkify
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object AppDevFeedback {
    private const val TAG = "AppDevFeedback"
    private const val DEFAULT_SERVER = "https://appdev.agent4.xyz"
    private const val POLL_EVERY_MS = 60_000L
    private const val POLL_FOR_MS = 10 * 60_000L
    private const val VOICE_MAX_MS = 120_000
    private const val VOICE_MAX_BYTES = 2_000_000L // the encoded file, before base64
    private const val VOICE_PREFIX = "appdev-voice-"
    private const val MIC_REQUEST = 4711
    private const val CHAT_POLL_MS = 10_000L
    private const val BANNER_MS = 6_000L

    /** Show an optional "Your email or name (optional)" field. */
    @JvmStatic @Volatile var askContact: Boolean = false

    /**
     * Offer a voice note in the feedback screen. It shows only when this is on and the app's
     * manifest also asks for android.permission.RECORD_AUDIO.
     */
    @JvmStatic @Volatile var voiceEnabled: Boolean = true

    /**
     * Loads a fix the makers sent in a reply: a Match JSX patch, JavaScript bundles for some of
     * the app's screens. The SDK has fetched every bundle and checked its SHA-256 against the
     * patch's manifest before this is called. Return true when the app took it (it then shows
     * those screens from the patch), false when it could not. Called on the main thread.
     * Without a handler, a reply with a fix says "This fix comes with the next update".
     */
    @JvmStatic @Volatile var onPatch: ((AppDevFeedbackPatch) -> Boolean)? = null

    /** Goes back to the app's own bundles for the patch with this id. Called on the main thread. */
    @JvmStatic @Volatile var onPatchRevert: ((String) -> Unit)? = null

    /** The id of the patch the person is trying, or null. Kept across launches; one at a time. */
    @JvmStatic @Volatile var activePatch: String? = null
        private set
    @Volatile private var activePatchThread: String? = null

    /**
     * The push (px_…) whose screens the app runs now, or null: Match screens the makers sent to this person
     * (AppDev's match_push), applied through [onPatch] like a fix.
     */
    @JvmStatic @Volatile var activePush: String? = null
        private set

    /**
     * Who is using the app, as the app knows them (an account id or an email; null when signed out). It lets the
     * makers send an update to that person (match_push "users"). Kept across launches.
     */
    @JvmStatic
    fun identify(user: String?) {
        val c = app ?: return
        val clean = user?.trim()?.take(120)?.takeIf { it.isNotEmpty() }
        prefs(c).edit().apply { if (clean == null) remove("user") else putString("user", clean) }.apply()
        lastPushFetch = 0L
        fetchPushes()
    }

    /** Go back to the app's own screens (a fix being tried, or a pushed update). Safe to call when there is none. Main thread. */
    @JvmStatic
    fun goBack() {
        val c = app ?: return
        activePatch?.let { revertPatch(c, it) }
    }

    /** Open the feedback screen when the phone is shaken. */
    @JvmStatic var shakeEnabled: Boolean = true
        set(value) {
            field = value
            main.post { if (value) resumed()?.let { Shake.register(it) } else Shake.unregister() }
        }

    @Volatile private var app: Application? = null
    @Volatile private var key: String? = null
    /** Where reports go. A debug build may point it at a local dev server (MatchDevLiveReload.onServerChange). */
    @JvmStatic @Volatile var server: String = DEFAULT_SERVER
        set(value) { field = value.trim().trimEnd('/') }

    /** Rewrites each report's JSON just before it is queued, e.g. to attach the Match screen on show. Off the main thread. */
    @JvmStatic @Volatile var reportTransform: (JSONObject) -> JSONObject = { it }

    /**
     * What was done on the screen being reported, as JSON: for a Match app, `MatchReplay::take`. Asked for on the main thread
     * with `false` as the sheet opens: every value has to be masked then. Asked for with `true` only once the person chose to
     * include what the screen showed. They can read what goes, and leave it out, under "What's sent".
     */
    @JvmStatic @Volatile var replay: ((state: Boolean) -> String?)? = null
    private const val MAX_REPLAY = 400_000
    private var maskedReplay: String? = null
    private var fullReplay: String? = null
    private var sendsReplay = true
    /** Off for every new report: nobody sends values because they once did. */
    private var sendsState = false
        set(on) {
            if (on && fullReplay == null) fullReplay = takeReplay(true)
            field = on && fullReplay != null
        }
    /** What goes, if steps go at all. */
    private val takenReplay: String? get() = if (sendsState) fullReplay else maskedReplay
    private fun takeReplay(state: Boolean): String? =
        try { replay?.invoke(state)?.takeIf { it.length <= MAX_REPLAY } } catch (e: RuntimeException) { null }
    private var current: WeakReference<Activity>? = null
    private var isResumed = false
    private var showing = false
    private var chat: ChatScreen? = null // the open chat, if any
    private var sheetPaused: (() -> Unit)? = null // the open sheet stops recording and playback when its activity pauses
    private var pollUntil = 0L
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "appdev-feedback").apply { isDaemon = true } }
    // the chat's reads and replies, so they never wait behind an upload in [io]
    private val chatIo = Executors.newFixedThreadPool(2) { r -> Thread(r, "appdev-feedback-chat").apply { isDaemon = true } }
    private val flushing = AtomicBoolean(false)
    private val fetching = AtomicBoolean(false)

    /**
     * Call once, from Application.onCreate or from your first Activity's onCreate
     * (with `this.application`). [server] is the AppDev base URL.
     */
    @JvmStatic @JvmOverloads
    fun start(application: Application, key: String, server: String = DEFAULT_SERVER) {
        this.key = key
        this.server = server.trimEnd('/')
        if (app == null) {
            app = application
            application.registerActivityLifecycleCallbacks(Lifecycle)
            restorePatch(application)
        }
        flushOutbox()
        fetchReplies()
        fetchPushes()
    }

    /**
     * Same as the Application form; also treats [activity] as the current one when it is
     * already on screen (for a start call made after onResume).
     */
    @JvmStatic @JvmOverloads
    fun start(activity: Activity, key: String, server: String = DEFAULT_SERVER) {
        start(activity.application, key, server)
        if (!activity.isFinishing && activity.hasWindowFocus()) Lifecycle.onActivityResumed(activity)
    }

    /** Open the feedback screen over [activity] now (for a "Send feedback" menu item). */
    @JvmStatic
    fun show(activity: Activity) {
        main.post { open(activity) }
    }

    /**
     * Open the person's feedback conversations over [activity]: what they sent, the makers'
     * replies, and a way to answer (for a "Your feedback" menu item).
     */
    @JvmStatic
    fun showConversations(activity: Activity) {
        main.post { openChat(activity, null) }
    }

    private fun resumed(): Activity? = if (isResumed) current?.get()?.takeIf { usable(it) } else null

    private fun usable(a: Activity) = !a.isFinishing && !a.isDestroyed

    private object Lifecycle : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (isResumed && current?.get() === activity) return
            current = WeakReference(activity)
            isResumed = true
            if (shakeEnabled) Shake.register(activity)
            flushOutbox()
            fetchReplies()
            fetchPushes()
            schedulePoll()
            chat?.refresh()
        }

        override fun onActivityPaused(activity: Activity) {
            if (current?.get() !== activity) return
            isResumed = false
            Shake.unregister()
            sheetPaused?.invoke()
            main.removeCallbacks(poll)
        }

        override fun onActivityDestroyed(activity: Activity) {
            if (current?.get() === activity) current = null
            if (chat?.activity === activity) chat = null
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    }

    // ---- shake -------------------------------------------------------------------------------

    private object Shake : SensorEventListener {
        private const val THRESHOLD = 15.0 // m/s², gravity included: a firm shake, not a bump
        private const val WINDOW_NS = 500_000_000L
        private const val MIN_SPAN_NS = 250_000_000L
        private const val DEBOUNCE_MS = 2_000L
        private var manager: SensorManager? = null
        private val times = ArrayDeque<Long>()
        private val strong = ArrayDeque<Boolean>()
        private var strongCount = 0
        private var last = 0L

        fun register(context: Context) {
            if (manager != null) return
            val sm = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            if (sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)) manager = sm
        }

        fun unregister() {
            manager?.unregisterListener(this)
            manager = null
            times.clear(); strong.clear(); strongCount = 0
        }

        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0].toDouble(); val y = event.values[1].toDouble(); val z = event.values[2].toDouble()
            val hard = x * x + y * y + z * z > THRESHOLD * THRESHOLD
            val t = event.timestamp
            while (times.isNotEmpty() && t - times.first() > WINDOW_NS) {
                times.removeFirst(); if (strong.removeFirst()) strongCount--
            }
            times.addLast(t); strong.addLast(hard); if (hard) strongCount++
            val n = times.size
            if (n >= 4 && t - times.first() >= MIN_SPAN_NS && strongCount >= (n shr 1) + (n shr 2)) {
                times.clear(); strong.clear(); strongCount = 0
                val now = SystemClock.elapsedRealtime()
                if (now - last < DEBOUNCE_MS) return
                last = now
                resumed()?.let { open(it) }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // ---- capture and the feedback screen -----------------------------------------------------

    private fun open(activity: Activity) {
        if (showing || !usable(activity)) return
        if (key == null) { Log.w(TAG, "call AppDevFeedback.start(...) first"); return }
        showing = true
        maskedReplay = takeReplay(false)
        fullReplay = null
        sendsReplay = true
        sendsState = false
        capture(activity) { shot ->
            if (!usable(activity)) { showing = false; return@capture }
            try {
                FeedbackScreen(activity, shot).show()
            } catch (e: RuntimeException) {
                showing = false
                Log.w(TAG, "could not open feedback: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun capture(activity: Activity, done: (Bitmap?) -> Unit) {
        val window = activity.window
        val decor = window?.peekDecorView()
        if (decor == null || decor.width <= 0 || decor.height <= 0) { done(null); return }
        val bitmap = try {
            Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) { done(null); return }
        fun drawn(): Bitmap? = try { decor.draw(Canvas(bitmap)); fit(bitmap) } catch (e: RuntimeException) { null }
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                PixelCopy.request(window, bitmap, { result ->
                    done(if (result == PixelCopy.SUCCESS) fit(bitmap) else drawn())
                }, main)
                return
            } catch (e: IllegalArgumentException) { /* no surface yet: draw instead */ }
        }
        done(drawn())
    }

    /** Longest side at most [limit] px. */
    private fun fit(b: Bitmap, limit: Int = 2000): Bitmap {
        val longest = max(b.width, b.height)
        if (longest <= limit) return b
        val s = limit.toFloat() / longest
        val out = Bitmap.createScaledBitmap(b, (b.width * s).roundToInt().coerceAtLeast(1), (b.height * s).roundToInt().coerceAtLeast(1), true)
        if (out !== b) b.recycle()
        return out
    }

    /** Hands one feedback to the background: compress, keep in the outbox, post. */
    private fun submit(activity: Activity, note: String, composite: Bitmap?, marked: Boolean, who: String?, voice: File?, voiceSeconds: Double?) {
        val at = System.currentTimeMillis()
        val device = try { deviceInfo(activity) } catch (e: RuntimeException) { JSONObject().put("platform", "android") }
        val ctx = activity.applicationContext
        val steps = if (sendsReplay) takenReplay else null
        maskedReplay = null
        fullReplay = null
        io.execute {
            val jpeg = composite?.let {
                val out = ByteArrayOutputStream()
                it.compress(Bitmap.CompressFormat.JPEG, 80, out)
                it.recycle()
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
            val audio = voice?.let { f ->
                val bytes = try { if (f.length() in 1 until VOICE_MAX_BYTES) f.readBytes() else null } catch (e: IOException) { null }
                f.delete()
                bytes?.takeIf { FeedbackWire.isM4a(it) }?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
            }
            val raw = FeedbackWire.feedbackBody(token(ctx), note, jpeg, marked, who, at, device, audio, voiceSeconds)
            activePatch?.let { raw.put("activePatch", it) }
            steps?.let { raw.put("matchReplay", it) }
            val body = (try { reportTransform(raw) } catch (e: RuntimeException) { Log.w(TAG, "reportTransform threw ${e.javaClass.simpleName}"); raw }).toString()
            val box = FeedbackWire.Outbox(outboxDir(ctx))
            val file = try { box.put(body, at) } catch (e: IOException) { null }
            val outcome = post(ctx, body, at)
            if (outcome != FeedbackWire.Outcome.RETRY) file?.let { box.remove(it) }
            main.post {
                if (outcome == FeedbackWire.Outcome.SENT) {
                    pollUntil = SystemClock.elapsedRealtime() + POLL_FOR_MS
                    schedulePoll()
                }
                Ui.sent(ctx, outcome, queued = file != null)
            }
        }
    }

    // ---- UI: the feedback sheet, the drawing view, the chat, the reply banner. Layout, colours, copy.

    private object Ui {
        fun sent(ctx: Context, outcome: FeedbackWire.Outcome, queued: Boolean) {
            val msg = when (outcome) {
                FeedbackWire.Outcome.SENT -> "Feedback sent. Thank you. A reply will show here."
                FeedbackWire.Outcome.RETRY -> if (queued) "No connection. Your feedback will be sent when you are back online." else "Could not send feedback."
                FeedbackWire.Outcome.DROP -> "Could not send feedback."
            }
            Toast.makeText(ctx, msg, if (outcome == FeedbackWire.Outcome.SENT) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
        }

        fun appLabel(c: Context): String = try { c.applicationInfo.loadLabel(c.packageManager).toString() } catch (e: RuntimeException) { "this app" }

        /** "today", a weekday within the last week, else a date. */
        fun day(at: Long): String {
            val days = (startOfDay(System.currentTimeMillis()) - startOfDay(at)) / 86_400_000L
            return when {
                days <= 0L -> "today"
                days < 7L -> SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(at))
                else -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(at))
            }
        }

        private fun startOfDay(ms: Long): Long = Calendar.getInstance().apply {
            timeInMillis = ms; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        /** For a list or a bubble: the time today, else the day ("Tuesday", a date). */
        fun stamp(at: Long): String {
            val d = day(at)
            return if (d == "today") DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at)) else d
        }

        fun clock(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
        }

        fun openLink(activity: Activity, link: String) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(activity, "No app here can open the test build link.", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Material 3 roles: the host theme's own when it is a Material Components theme, else M3 baseline. */
    private class Palette(activity: Activity) {
        val night = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        private val themed = resolve(activity, "colorSurface") != null
        private fun pick(a: Activity, name: String, light: Int, dark: Int): Int =
            (if (themed) resolve(a, name) else null) ?: if (night) dark else light

        val surface = pick(activity, "colorSurface", 0xFFFEF7FF.toInt(), 0xFF141218.toInt())
        val onSurface = pick(activity, "colorOnSurface", 0xFF1D1B20.toInt(), 0xFFE6E0E9.toInt())
        val onSurfaceVariant = pick(activity, "colorOnSurfaceVariant", 0xFF49454F.toInt(), 0xFFCAC4D0.toInt())
        val primary = pick(activity, "colorPrimary", 0xFF6750A4.toInt(), 0xFFD0BCFF.toInt())
        val onPrimary = pick(activity, "colorOnPrimary", 0xFFFFFFFF.toInt(), 0xFF381E72.toInt())
        val outline = pick(activity, "colorOutline", 0xFF79747E.toInt(), 0xFF938F99.toInt())
        val outlineVariant = pick(activity, "colorOutlineVariant", 0xFFCAC4D0.toInt(), 0xFF49454F.toInt())
        val secondaryContainer = pick(activity, "colorSecondaryContainer", 0xFFE8DEF8.toInt(), 0xFF4A4458.toInt())
        val onSecondaryContainer = pick(activity, "colorOnSecondaryContainer", 0xFF1D192B.toInt(), 0xFFE8DEF8.toInt())
        // the chat: their own bubbles, the makers' bubbles and the reply banner, and a failed send
        val primaryContainer = pick(activity, "colorPrimaryContainer", 0xFFEADDFF.toInt(), 0xFF4F378B.toInt())
        val onPrimaryContainer = pick(activity, "colorOnPrimaryContainer", 0xFF21005D.toInt(), 0xFFEADDFF.toInt())
        val surfaceContainer = pick(activity, "colorSurfaceContainerHighest", 0xFFE6E0E9.toInt(), 0xFF36343B.toInt())
        val error = pick(activity, "colorError", 0xFFB3261E.toInt(), 0xFFF2B8B5.toInt())
        // one strong red in both themes: the marks are burned into the screenshot, which may be light or dark whatever the phone's theme
        val mark = 0xFFE53935.toInt()

        companion object {
            private fun resolve(a: Activity, name: String): Int? {
                @Suppress("DiscouragedApi") // the attrs belong to the host's Material library, not to us
                val id = a.resources.getIdentifier(name, "attr", a.packageName)
                if (id == 0) return null
                val tv = TypedValue()
                if (!a.theme.resolveAttribute(id, tv, true)) return null
                if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) return tv.data
                if (tv.resourceId != 0) return try { a.resources.getColor(tv.resourceId, a.theme) } catch (e: RuntimeException) { null }
                return null
            }
        }
    }

    private fun withAlpha(color: Int, alpha: Float) = (color and 0x00FFFFFF) or ((alpha * 255).roundToInt() shl 24)

    /** The icons the sheet and the chat need, drawn on a 24-unit grid. */
    private class Icon(private val kind: Int, color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val s = min(b.width(), b.height()) / 24f
            canvas.save()
            canvas.translate(b.left + (b.width() - 24 * s) / 2f, b.top + (b.height() - 24 * s) / 2f)
            canvas.scale(s, s)
            paint.strokeWidth = 2f
            paint.style = Paint.Style.STROKE
            path.reset()
            when (kind) {
                CLOSE -> { path.moveTo(6f, 6f); path.lineTo(18f, 18f); path.moveTo(18f, 6f); path.lineTo(6f, 18f) }
                UNDO -> {
                    path.moveTo(8f, 5f); path.lineTo(4f, 9f); path.lineTo(8f, 13f)
                    path.moveTo(4f, 9f); path.lineTo(14f, 9f)
                    path.arcTo(RectF(9f, 9f, 19f, 19f), -90f, 180f, false)
                    path.lineTo(9f, 19f)
                }
                MIC -> {
                    path.addRoundRect(RectF(9f, 3f, 15f, 14f), 3f, 3f, Path.Direction.CW)
                    path.arcTo(RectF(5f, 4f, 19f, 18f), 0f, 180f, true)
                    path.moveTo(12f, 18f); path.lineTo(12f, 21f)
                }
                PLAY -> {
                    paint.style = Paint.Style.FILL_AND_STROKE
                    path.moveTo(8f, 5.5f); path.lineTo(18.5f, 12f); path.lineTo(8f, 18.5f); path.close()
                }
                PAUSE -> {
                    paint.strokeWidth = 2.5f
                    path.moveTo(9f, 6f); path.lineTo(9f, 18f); path.moveTo(15f, 6f); path.lineTo(15f, 18f)
                }
                BACK -> { path.moveTo(20f, 12f); path.lineTo(4f, 12f); path.moveTo(10f, 6f); path.lineTo(4f, 12f); path.lineTo(10f, 18f) }
                CHAT -> {
                    path.moveTo(6f, 4f); path.lineTo(18f, 4f); path.quadTo(21f, 4f, 21f, 7f); path.lineTo(21f, 14f)
                    path.quadTo(21f, 17f, 18f, 17f); path.lineTo(12f, 17f); path.lineTo(8f, 21f); path.lineTo(8f, 17f)
                    path.lineTo(6f, 17f); path.quadTo(3f, 17f, 3f, 14f); path.lineTo(3f, 7f); path.quadTo(3f, 4f, 6f, 4f); path.close()
                }
                NOTE -> {
                    path.addRoundRect(RectF(5f, 3f, 19f, 21f), 2f, 2f, Path.Direction.CW)
                    path.moveTo(8.5f, 8f); path.lineTo(15.5f, 8f); path.moveTo(8.5f, 12f); path.lineTo(15.5f, 12f); path.moveTo(8.5f, 16f); path.lineTo(12.5f, 16f)
                }
                else -> { paint.style = Paint.Style.FILL; path.addCircle(12f, 12f, 5f, Path.Direction.CW) } // DOT
            }
            canvas.drawPath(path, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        companion object {
            const val CLOSE = 0; const val UNDO = 1; const val MIC = 2; const val PLAY = 3; const val PAUSE = 4; const val DOT = 5
            const val BACK = 6; const val CHAT = 7; const val NOTE = 8
        }
    }

    private fun dialogTheme(c: Palette) =
        if (c.night) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar

    private fun dp(c: Context, v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), c.resources.displayMetrics).roundToInt()

    /** The pill every button in the sheet and the chat is: 40 dp high, fully round, medium 14 sp. */
    private fun stylePill(view: TextView, bg: GradientDrawable, rippleOn: Int) {
        val c = view.context
        bg.cornerRadius = dp(c, 20).toFloat()
        view.background = RippleDrawable(ColorStateList.valueOf(withAlpha(rippleOn, 0.12f)), bg, null)
        view.gravity = Gravity.CENTER
        view.minHeight = dp(c, 40)
        view.setPadding(dp(c, 24), 0, dp(c, 24), 0)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        view.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        view.isAllCaps = false
        view.isClickable = true
        view.isFocusable = true
    }

    /** A full-screen dialog window in the palette's surface, edge to edge, with the bars and the keyboard as [root]'s padding. */
    private fun dress(dialog: Dialog, root: View, c: Palette) {
        val m = ViewGroup.LayoutParams.MATCH_PARENT
        dialog.window?.let { win ->
            win.setLayout(m, m)
            win.setBackgroundDrawable(ColorDrawable(c.surface))
            @Suppress("DEPRECATION")
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            @Suppress("DEPRECATION") run {
                win.statusBarColor = if (Build.VERSION.SDK_INT >= 30) Color.TRANSPARENT else c.surface
                win.navigationBarColor = if (Build.VERSION.SDK_INT >= 30) Color.TRANSPARENT else c.surface
            }
            if (Build.VERSION.SDK_INT >= 30) {
                @Suppress("DEPRECATION") // still needed below API 35, where it is not the default
                win.setDecorFitsSystemWindows(false)
                val light = if (c.night) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                win.insetsController?.setSystemBarsAppearance(light, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
                root.setOnApplyWindowInsetsListener { v, insets ->
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                    WindowInsets.CONSUMED
                }
            } else if (!c.night) {
                @Suppress("DEPRECATION")
                win.decorView.systemUiVisibility = win.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
        }
    }

    private class FeedbackScreen(private val activity: Activity, shot: Bitmap?) {
        private val c = Palette(activity)
        private val app = Ui.appLabel(activity)
        private val dialog = Dialog(activity, dialogTheme(c))
        private val marks = shot?.let { MarkView(activity, it, c.mark, c.outlineVariant) }
        private val text = EditText(activity)
        private val contact = if (askContact) EditText(activity) else null
        private val sendBg = GradientDrawable()
        private val sendButton = TextView(activity)
        private val tonal = ArrayList<View>()
        private val consent = TextView(activity)

        // voice note: one pill (record, then stop, then play/pause) and, once there is a note, record-again and delete
        private val voiceOn = voiceEnabled && declaresMic(activity)
        private lateinit var voicePill: TextView
        private lateinit var voiceRedo: View
        private lateinit var voiceDelete: View
        private var recorder: MediaRecorder? = null
        private var recording: File? = null
        private var recordStart = 0L
        private var voice: File? = null
        private var voiceMs = 0L
        private var player: MediaPlayer? = null
        private var playing = false
        private val tick = object : Runnable {
            override fun run() {
                if (recorder == null) return
                if (SystemClock.elapsedRealtime() - recordStart >= VOICE_MAX_MS) { stopRecording(); return }
                showVoice()
                main.postDelayed(this, 250L)
            }
        }

        private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).roundToInt()

        private fun pill(view: TextView, bg: GradientDrawable, rippleOn: Int) = stylePill(view, bg, rippleOn)

        /** [marksOnly]: enabled only while the screenshot has marks (Undo, Clear). */
        private fun tonalButton(label: String, icon: Int?, marksOnly: Boolean = true, onClick: () -> Unit) = TextView(activity).apply {
            text = label
            setTextColor(c.onSecondaryContainer)
            pill(this, GradientDrawable().apply { setColor(c.secondaryContainer) }, c.onSecondaryContainer)
            if (icon != null) {
                val d = Icon(icon, c.onSecondaryContainer).apply { setBounds(0, 0, dp(18), dp(18)) }
                setCompoundDrawables(d, null, null, null)
                compoundDrawablePadding = dp(8)
                setPadding(dp(16), 0, dp(24), 0)
            }
            setOnClickListener { onClick() }
            if (marksOnly) tonal.add(this)
        }

        private fun iconButton(kind: Int, label: String, onClick: () -> Unit) = ImageView(activity).apply {
            setImageDrawable(Icon(kind, c.onSurfaceVariant))
            contentDescription = label
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = RippleDrawable(ColorStateList.valueOf(withAlpha(c.onSurface, 0.12f)), null, null)
            isClickable = true
            setOnClickListener { onClick() }
        }

        private fun outlined(label: String, edit: EditText, minHeight: Int): View {
            val frame = FrameLayout(activity)
            val box = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setStroke(dp(1), c.outline) }
            edit.id = View.generateViewId()
            edit.background = box
            edit.setTextColor(c.onSurface)
            edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            edit.minHeight = minHeight
            edit.gravity = Gravity.TOP or Gravity.START
            edit.setPadding(dp(16), dp(14), dp(16), dp(12))
            frame.addView(edit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            val tag = TextView(activity).apply {
                text = label
                labelFor = edit.id
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(c.onSurfaceVariant)
                setBackgroundColor(c.surface)
                setPadding(dp(4), 0, dp(4), 0)
            }
            frame.addView(tag, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(16)).apply { leftMargin = dp(12) })
            edit.setOnFocusChangeListener { _, focused ->
                box.setStroke(dp(if (focused) 2 else 1), if (focused) c.primary else c.outline)
                tag.setTextColor(if (focused) c.primary else c.onSurfaceVariant)
            }
            return frame
        }

        private fun refresh() {
            val marked = marks?.hasMarks() == true
            val on = text.text.isNotBlank() || marked || voice != null || recorder != null
            sendButton.isEnabled = on
            sendBg.setColor(if (on) c.primary else withAlpha(c.onSurface, 0.12f))
            sendButton.setTextColor(if (on) c.onPrimary else withAlpha(c.onSurface, 0.38f))
            for (t in tonal) { t.isEnabled = marked; t.alpha = if (marked) 1f else 0.38f }
            consent.text = consentNote()
        }

        private fun consentNote(): CharSequence {
            val more = "What’s sent"
            val steps = if (maskedReplay == null || !sendsReplay) "" else if (sendsState) ", your steps on it and what it showed" else ", your steps on it"
            val with = if (voice != null) "this screen$steps, your voice note and your device details" else "this screen$steps and your device details"
            val note = SpannableStringBuilder("Goes to the makers of $app with $with. No account needed. ")
            val st = note.length
            note.append(more)
            note.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) = whatsSent()
                override fun updateDrawState(ds: TextPaint) { ds.color = c.primary; ds.isUnderlineText = false }
            }, st, st + more.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return note
        }

        // ---- voice note ----

        private fun clock(ms: Long) = Ui.clock(ms)

        private fun showVoice() {
            if (!voiceOn || !::voicePill.isInitialized) return
            val rec = recorder != null
            val elapsed = clock(SystemClock.elapsedRealtime() - recordStart)
            val icon = when { rec -> Icon(Icon.DOT, c.mark); voice != null -> Icon(if (playing) Icon.PAUSE else Icon.PLAY, c.onSecondaryContainer); else -> Icon(Icon.MIC, c.onSecondaryContainer) }
            icon.setBounds(0, 0, dp(18), dp(18))
            voicePill.setCompoundDrawables(icon, null, null, null)
            voicePill.text = when { rec -> "$elapsed · Stop"; voice != null -> "Voice note ${clock(voiceMs)}"; else -> "Voice note" }
            voicePill.contentDescription = when {
                rec -> "Recording, $elapsed. Stop"
                voice != null -> "${if (playing) "Pause" else "Play"} voice note, ${clock(voiceMs)}"
                else -> "Record a voice note"
            }
            val after = if (voice != null && !rec) View.VISIBLE else View.GONE
            voiceRedo.visibility = after
            voiceDelete.visibility = after
        }

        private fun voiceTap() = when {
            recorder != null -> stopRecording()
            voice != null -> togglePlayback()
            else -> record()
        }

        /** True when the microphone is allowed. Else asks for it (the answer goes to the host activity, so the person taps again) or points to Settings. */
        private fun micAllowed(): Boolean {
            val perm = Manifest.permission.RECORD_AUDIO
            if (activity.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return true
            val p = prefs(activity)
            if (p.getBoolean("micAsked", false) && !activity.shouldShowRequestPermissionRationale(perm)) {
                // denied for good: only Settings can change it now
                try {
                    AlertDialog.Builder(activity)
                        .setTitle("Microphone is off")
                        .setMessage("To add a voice note, allow the microphone for $app in Settings.")
                        .setPositiveButton("Settings") { _, _ ->
                            try {
                                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
                            } catch (e: ActivityNotFoundException) { /* no settings screen */ }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } catch (e: RuntimeException) { /* window gone */ }
            } else {
                p.edit().putBoolean("micAsked", true).apply()
                try { activity.requestPermissions(arrayOf(perm), MIC_REQUEST) } catch (e: RuntimeException) { /* no permission UI */ }
                Toast.makeText(activity, "Once the microphone is allowed, tap Voice note again.", Toast.LENGTH_LONG).show()
            }
            return false
        }

        /** Starts a new recording; it replaces the note there is. */
        private fun record() {
            if (!micAllowed()) return
            discardVoice()
            val f = File(activity.cacheDir, "$VOICE_PREFIX${System.currentTimeMillis()}.m4a")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else @Suppress("DEPRECATION") MediaRecorder()
            try {
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioChannels(1)
                r.setAudioSamplingRate(22_050)
                r.setAudioEncodingBitRate(32_000)
                r.setMaxDuration(VOICE_MAX_MS)
                r.setMaxFileSize(VOICE_MAX_BYTES * 95 / 100)
                r.setOutputFile(f.path)
                r.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) main.post { stopRecording() }
                }
                r.prepare()
                r.start()
            } catch (e: Exception) { // IOException, IllegalStateException, or a RuntimeException when the mic is busy
                r.release()
                f.delete()
                Log.w(TAG, "voice: could not record: ${e.javaClass.simpleName}")
                Toast.makeText(activity, "Could not start recording.", Toast.LENGTH_SHORT).show()
                return
            }
            recorder = r
            recording = f
            recordStart = SystemClock.elapsedRealtime()
            main.postDelayed(tick, 250L)
            showVoice()
            refresh()
        }

        /** Ends the recording and keeps it as the voice note (unless it is too short or broken). */
        private fun stopRecording() {
            val r = recorder ?: return
            recorder = null
            main.removeCallbacks(tick)
            val f = recording
            recording = null
            val elapsed = SystemClock.elapsedRealtime() - recordStart
            val ok = try { r.stop(); true } catch (e: RuntimeException) { false } // stop() throws when nothing was recorded
            r.release()
            val ms = if (ok && f != null) min(duration(f, elapsed), VOICE_MAX_MS.toLong()) else 0L
            if (ok && f != null && ms >= 500L && f.length() in 1 until VOICE_MAX_BYTES) {
                voice = f
                voiceMs = ms
            } else {
                f?.delete()
                if (elapsed >= 1_000L) Toast.makeText(activity, "Could not record a voice note.", Toast.LENGTH_SHORT).show()
            }
            showVoice()
            refresh()
        }

        private fun duration(f: File, fallback: Long): Long {
            val m = MediaMetadataRetriever()
            return try {
                m.setDataSource(f.path)
                m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: fallback
            } catch (e: RuntimeException) { fallback } finally {
                try { m.release() } catch (e: Exception) { /* nothing to free */ }
            }
        }

        private fun togglePlayback() {
            val f = voice ?: return
            val p = player
            if (p != null) {
                try { if (playing) p.pause() else p.start(); playing = !playing } catch (e: IllegalStateException) { stopPlayback() }
                showVoice()
                return
            }
            val mp = MediaPlayer()
            try {
                mp.setDataSource(f.path)
                mp.prepare()
            } catch (e: Exception) {
                mp.release()
                Toast.makeText(activity, "Could not play the voice note.", Toast.LENGTH_SHORT).show()
                return
            }
            mp.setOnCompletionListener { stopPlayback() }
            mp.start()
            player = mp
            playing = true
            showVoice()
        }

        private fun stopPlayback() {
            player?.let { try { it.stop() } catch (e: IllegalStateException) { /* not started */ }; it.release() }
            player = null
            playing = false
            showVoice()
        }

        private fun discardVoice() {
            stopPlayback()
            voice?.delete()
            voice = null
            voiceMs = 0L
        }

        /** The sheet is going: stop everything and delete the files it made. */
        private fun releaseVoice() {
            main.removeCallbacks(tick)
            recorder?.let { r -> try { r.stop() } catch (e: RuntimeException) { /* nothing recorded */ }; r.release() }
            recorder = null
            recording?.delete()
            recording = null
            discardVoice()
        }

        private fun whatsSent() {
            val s = SpannableStringBuilder()
            fun head(h: String) { val st = s.length; s.append(h).append('\n'); s.setSpan(StyleSpan(Typeface.BOLD), st, st + h.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            head("Your feedback")
            val v = voice
            s.append(if (v != null) "What you wrote, this screen with your marks, and your voice note (${clock(voiceMs)})\n\n" else "What you wrote, and this screen with your marks\n\n")
            if (maskedReplay != null) {
                head("Your steps")
                s.append(when {
                    !sendsReplay -> "Left out\n\n"
                    sendsState -> "What you tapped and what the screen showed, as it was. It may hold names, places and what you typed. Passwords stay masked.\n\n"
                    else -> "What you tapped, so the makers can repeat it. Every text, number and answer is masked on this phone first.\n\n"
                })
            }
            head("This phone")
            s.append("Model, Android version, language and region, network, battery, storage\n\n")
            head("The app")
            s.append("Version, installed from, screen, text size, appearance\n\n")
            s.append("When the makers answer, or have a test build with a fix, it shows here in $app the next time you open it, and you can write back.")
            try {
                val dialog = AlertDialog.Builder(activity).setTitle("What’s sent").setMessage(s).setPositiveButton("OK", null)
                if (maskedReplay != null) dialog.setNeutralButton("Your steps…") { _, _ -> chooseSteps() }
                dialog.show()
            } catch (e: RuntimeException) { /* window gone */ }
        }

        private fun chooseSteps() {
            val items = arrayOf<CharSequence>("Send my steps", "Include what the screen showed, not masked")
            val checked = booleanArrayOf(sendsReplay, sendsState) // the dialog draws from it again and again
            try {
                AlertDialog.Builder(activity).setTitle("Your steps")
                    .setMultiChoiceItems(items, checked) { d, which, on ->
                        if (which == 0) { sendsReplay = on; if (!on) sendsState = false } else { sendsState = on; if (sendsState) sendsReplay = true }
                        // One can change the other, and the values may not be there to send.
                        checked[0] = sendsReplay
                        checked[1] = sendsState
                        (d as AlertDialog).listView.run { setItemChecked(0, sendsReplay); setItemChecked(1, sendsState) }
                        refresh()
                    }
                    .setPositiveButton("Done") { _, _ -> whatsSent() }
                    .setNeutralButton("See what is sent") { _, _ -> if (sendsReplay) seeSteps() else whatsSent() }
                    .show()
            } catch (e: RuntimeException) { /* window gone */ }
        }

        private fun seeSteps() {
            val raw = takenReplay ?: return
            val nice = try { JSONObject(raw).toString(2) } catch (e: org.json.JSONException) { raw }
            try {
                AlertDialog.Builder(activity).setTitle("Your steps").setMessage(nice).setPositiveButton("Back") { _, _ -> chooseSteps() }.show()
            } catch (e: RuntimeException) { /* window gone */ }
        }

        fun show() {
            val m = ViewGroup.LayoutParams.MATCH_PARENT
            val w = ViewGroup.LayoutParams.WRAP_CONTENT
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(c.surface) }

            // top bar: close, title, Send
            val bar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, dp(16), 0)
            }
            bar.addView(ImageView(activity).apply {
                setImageDrawable(Icon(Icon.CLOSE, c.onSurface))
                contentDescription = "Close"
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = RippleDrawable(ColorStateList.valueOf(withAlpha(c.onSurface, 0.12f)), null, null)
                isClickable = true
                setOnClickListener { dialog.dismiss() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            bar.addView(TextView(activity).apply {
                text = "Send feedback"
                setTextColor(c.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setPadding(dp(4), 0, dp(8), 0)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, w, 1f))
            if (hasSent(activity)) {
                // their earlier feedback and the makers' replies
                bar.addView(iconButton(Icon.CHAT, "Your feedback") {
                    dialog.dismiss()
                    main.post { openChat(activity, null) }
                }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(4) })
            }
            sendButton.text = "Send"
            pill(sendButton, sendBg, c.onPrimary)
            sendButton.setOnClickListener { send() }
            bar.addView(sendButton, LinearLayout.LayoutParams(w, dp(40)))
            root.addView(bar, LinearLayout.LayoutParams(m, dp(64)))

            if (marks != null) {
                root.addView(TextView(activity).apply {
                    text = "Draw on the screen to point at it"
                    setTextColor(c.onSurfaceVariant)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(m, w).apply { bottomMargin = dp(8) })
                marks.onChange = { refresh() }
                root.addView(marks, LinearLayout.LayoutParams(m, 0, 1f).apply { setMargins(dp(16), 0, dp(16), 0) })
                val tools = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                tools.addView(tonalButton("Undo", Icon.UNDO) { marks.undo() }, LinearLayout.LayoutParams(w, dp(40)))
                tools.addView(tonalButton("Clear", null) { marks.clear() }, LinearLayout.LayoutParams(w, dp(40)).apply { leftMargin = dp(8) })
                root.addView(tools, LinearLayout.LayoutParams(m, w).apply { topMargin = dp(12); bottomMargin = dp(8) })
            }

            text.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            text.filters = arrayOf(InputFilter.LengthFilter(4000))
            text.maxLines = 5
            text.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = refresh()
            })
            val field = LinearLayout.LayoutParams(m, w).apply { setMargins(dp(16), dp(4), dp(16), 0) }
            root.addView(outlined("What happened?", text, dp(76)), field)
            contact?.let {
                it.isSingleLine = true
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                it.filters = arrayOf(InputFilter.LengthFilter(200))
                root.addView(outlined("Email or name (optional)", it, dp(56)), LinearLayout.LayoutParams(field))
            }

            if (voiceOn) {
                val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                voicePill = tonalButton("Voice note", Icon.MIC, marksOnly = false) { voiceTap() }
                voiceRedo = iconButton(Icon.MIC, "Record again") { record() }
                voiceDelete = iconButton(Icon.CLOSE, "Delete voice note") { discardVoice(); refresh() }
                row.addView(voicePill, LinearLayout.LayoutParams(w, dp(40)))
                row.addView(voiceRedo, LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(4) })
                row.addView(voiceDelete, LinearLayout.LayoutParams(dp(48), dp(48)))
                root.addView(row, LinearLayout.LayoutParams(m, w).apply { setMargins(dp(16), dp(8), dp(16), 0) })
                showVoice()
                // notes left behind by a sheet that never closed (the app was killed while recording)
                val cache = activity.cacheDir
                io.execute {
                    val old = System.currentTimeMillis() - 3_600_000L
                    cache.listFiles { f -> f.name.startsWith(VOICE_PREFIX) && f.lastModified() < old }?.forEach { it.delete() }
                }
            }

            root.addView(consent.apply {
                setTextColor(c.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                movementMethod = LinkMovementMethod.getInstance()
                highlightColor = Color.TRANSPARENT
            }, LinearLayout.LayoutParams(m, w).apply { setMargins(dp(32), dp(4), dp(32), 0) })

            if (marks == null) root.addView(View(activity), LinearLayout.LayoutParams(m, 0, 1f))
            root.addView(TextView(activity).apply {
                text = "via AppDev"
                setTextColor(c.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(m, w).apply { topMargin = dp(8); bottomMargin = dp(12) })
            refresh()

            dialog.setContentView(root)
            sheetPaused = { stopRecording(); if (playing) togglePlayback() }
            dialog.setOnDismissListener {
                showing = false
                sheetPaused = null
                releaseVoice()
                marks?.release()
            }
            dress(dialog, root, c)
            dialog.show()
        }

        private fun send() {
            stopRecording()
            val note = text.text.toString().trim()
            val marked = marks?.hasMarks() == true
            val v = voice
            if (note.isEmpty() && !marked && v == null) return
            val who = contact?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val composite = try { marks?.composite() } catch (e: OutOfMemoryError) { null }
            stopPlayback()
            voice = null // the file is the outbox's now: releaseVoice() must not delete it
            submit(activity, note, composite, marked, who, v, v?.let { voiceMs / 1000.0 })
            dialog.dismiss()
        }
    }

    /** The screenshot with finger strokes, kept in the screenshot's own pixel coordinates. */
    private class MarkView(context: Context, private val shot: Bitmap, markColor: Int, borderColor: Int) : View(context) {
        var onChange: () -> Unit = {}
        private val strokes = ArrayList<Path>()
        private var stroke: Path? = null
        private val toScreen = Matrix()
        private val toShot = Matrix()
        private val pt = FloatArray(2)
        private val density = resources.displayMetrics.density
        private val frameRect = RectF()
        private val clip = Path()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = markColor
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = max(4f, max(shot.width, shot.height) / 160f)
        }
        private val shotPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = borderColor; style = Paint.Style.STROKE; strokeWidth = density }

        init { contentDescription = "Screenshot. Draw on it to point at something." }

        fun hasMarks() = strokes.isNotEmpty()
        fun undo() { if (strokes.isNotEmpty()) strokes.removeAt(strokes.size - 1); invalidate(); onChange() }
        fun clear() { strokes.clear(); stroke = null; invalidate(); onChange() }
        fun release() { if (!shot.isRecycled) shot.recycle() }

        fun composite(): Bitmap {
            val out = shot.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(out)
            for (p in strokes) c.drawPath(p, paint)
            return out
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val s = min(w.toFloat() / shot.width, h.toFloat() / shot.height).coerceAtLeast(0.01f)
            val left = (w - shot.width * s) / 2f
            val top = (h - shot.height * s) / 2f
            toScreen.setScale(s, s)
            toScreen.postTranslate(left, top)
            toScreen.invert(toShot)
            frameRect.set(left, top, left + shot.width * s, top + shot.height * s)
            val r = 20 * density
            clip.reset()
            clip.addRoundRect(frameRect, r, r, Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            if (shot.isRecycled) return
            canvas.save()
            canvas.clipPath(clip)
            canvas.concat(toScreen)
            canvas.drawBitmap(shot, 0f, 0f, shotPaint)
            for (p in strokes) canvas.drawPath(p, paint)
            stroke?.let { canvas.drawPath(it, paint) }
            canvas.restore()
            val r = 20 * density
            canvas.drawRoundRect(frameRect, r, r, border)
        }

        override fun performClick(): Boolean = super.performClick()

        private fun map(x: Float, y: Float): FloatArray {
            pt[0] = x; pt[1] = y
            toShot.mapPoints(pt)
            return pt
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val p = map(e.x, e.y)
                    stroke = Path().apply { moveTo(p[0], p[1]); lineTo(p[0] + 0.1f, p[1]) }
                }
                MotionEvent.ACTION_MOVE -> stroke?.let { path ->
                    for (i in 0 until e.historySize) {
                        val p = map(e.getHistoricalX(i), e.getHistoricalY(i)); path.lineTo(p[0], p[1])
                    }
                    val p = map(e.x, e.y); path.lineTo(p[0], p[1])
                }
                MotionEvent.ACTION_UP -> { stroke?.let { strokes.add(it) }; stroke = null; onChange(); performClick() }
                MotionEvent.ACTION_CANCEL -> stroke = null
                else -> return true
            }
            invalidate()
            return true
        }
    }

    // ---- the chat: the person's feedback, the makers' replies, and their answers -------------

    /** Opens the chat over [activity]: the list of conversations and, with [thread], that one on top of it. */
    private fun openChat(activity: Activity, thread: String?) {
        if (!usable(activity)) return
        if (key == null) { Log.w(TAG, "call AppDevFeedback.start(...) first"); return }
        val open = chat?.takeIf { it.alive() }
        if (open != null) { thread?.let { open.openThread(it) }; return }
        chat = null
        try {
            ChatScreen(activity).also { chat = it }.show(thread)
        } catch (e: RuntimeException) {
            chat = null
            Log.w(TAG, "could not open the chat: ${e.javaClass.simpleName}")
        }
    }

    /** The conversations last loaded, so the chat opens with them at once while it asks again. */
    private var knownThreads: List<FeedbackWire.Conversation>? = null

    /** Screenshots of earlier reports, scaled down and kept in memory. Main thread. */
    private object Shots {
        private const val LONGEST = 540
        private val cache = object : LruCache<String, Bitmap>(min(Runtime.getRuntime().maxMemory() / 16, 16L * 1024 * 1024).toInt()) {
            override fun sizeOf(key: String, value: Bitmap) = value.byteCount
        }
        private val none = HashSet<String>() // threads without one (404)
        private val waiting = HashMap<String, MutableList<(Bitmap?) -> Unit>>()

        fun cached(id: String): Bitmap? = cache.get(id)

        fun load(c: Context, id: String, done: (Bitmap?) -> Unit) {
            cache.get(id)?.let { done(it); return }
            if (id in none) { done(null); return }
            waiting[id]?.let { it.add(done); return }
            val url = shotUrl(c, id) ?: run { done(null); return }
            waiting[id] = mutableListOf(done)
            chatIo.execute {
                var gone = false
                val bmp = try {
                    val (code, bytes) = fetchImage(url)
                    gone = code == 404
                    bytes?.let { decode(it, LONGEST, Bitmap.Config.RGB_565) }
                } catch (e: IOException) { null }
                main.post {
                    if (bmp != null) cache.put(id, bmp) else if (gone) none.add(id)
                    waiting.remove(id)?.forEach { it(bmp) }
                }
            }
        }

        fun shotUrl(c: Context, id: String): String? =
            base()?.let { "$it/threads/${URLEncoder.encode(id, "UTF-8")}/screenshot?token=${token(c)}" }

        /** Decodes at most about [longest] px on the long side. */
        fun decode(bytes: ByteArray, longest: Int, config: Bitmap.Config): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= longest) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = config }
            val b = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) } catch (e: OutOfMemoryError) { null } ?: return null
            return try { fit(b, longest) } catch (e: OutOfMemoryError) { b }
        }
    }

    /** Thread id -> the newest makers' message the person has seen there, for the unread dots. Main thread. */
    private object Seen {
        fun all(c: Context): JSONObject =
            try { JSONObject(prefs(c).getString("threadSeen", "{}") ?: "{}") } catch (e: org.json.JSONException) { JSONObject() }

        fun unread(t: FeedbackWire.Conversation, seen: JSONObject): Boolean {
            val team = t.lastTeamAt ?: return false
            return team > seen.optLong(t.id, 0L)
        }

        fun mark(c: Context, t: FeedbackWire.Conversation) {
            val team = t.lastTeamAt ?: return
            val map = all(c)
            if (map.optLong(t.id, 0L) >= team) return
            map.put(t.id, team)
            val keys = map.keys().asSequence().toList()
            if (keys.size > 100) keys.sortedBy { map.optLong(it) }.take(keys.size - 100).forEach { map.remove(it) }
            val p = prefs(c)
            // read here, so the banner never announces it afterwards
            p.edit().putString("threadSeen", map.toString()).putLong("replyAt", max(p.getLong("replyAt", 0L), team)).apply()
        }
    }

    /** The note at the top of the app that says the makers replied. Never more than one; it goes by itself. */
    private object Banner {
        private var view: WeakReference<View>? = null
        private var replies: List<FeedbackWire.Reply> = emptyList()
        private val hide = Runnable { dismiss() }

        fun show(activity: Activity, fresh: List<FeedbackWire.Reply>): Boolean {
            val decor = activity.window?.peekDecorView() as? ViewGroup ?: return false
            val old = view?.get()?.takeIf { it.parent != null }
            val all = (if (old != null) replies + fresh else fresh).distinctBy { it.id.ifEmpty { "${it.at}" } }
            val c = Palette(activity)
            val app = Ui.appLabel(activity)
            val one = all.singleOrNull()
            val title = when {
                one == null -> "${all.size} new replies"
                one.patch != null -> "$app sent a fix"
                else -> "$app replied"
            }
            val preview = one?.text?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: "Tap to read them."

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 16), dp(activity, 12), dp(activity, 16), dp(activity, 12))
                val bg = GradientDrawable().apply { cornerRadius = dp(activity, 16).toFloat(); setColor(c.surfaceContainer) }
                background = RippleDrawable(ColorStateList.valueOf(withAlpha(c.onSurface, 0.12f)), bg, null)
                elevation = dp(activity, 6).toFloat()
                isClickable = true
                contentDescription = "$title. $preview"
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                setOnClickListener {
                    dismiss()
                    resumed()?.let { a -> openChat(a, one?.feedback) }
                }
            }
            card.addView(ImageView(activity).apply { setImageDrawable(Icon(Icon.CHAT, c.primary)) }, LinearLayout.LayoutParams(dp(activity, 24), dp(activity, 24)))
            val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(activity).apply {
                text = title
                setTextColor(c.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(activity).apply {
                text = preview
                setTextColor(c.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(activity, 16) })

            val frame = FrameLayout(activity).apply { clipToPadding = false; clipChildren = false }
            val top = decor.rootWindowInsets?.let { i ->
                if (Build.VERSION.SDK_INT >= 30) i.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
                else @Suppress("DEPRECATION") i.systemWindowInsetTop
            } ?: 0
            frame.setPadding(dp(activity, 12), top + dp(activity, 8), dp(activity, 12), dp(activity, 8))
            frame.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            try {
                if (old != null) (old.parent as? ViewGroup)?.removeView(old) // replaced in place: never two
                decor.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            } catch (e: RuntimeException) { return false }
            if (old == null) {
                card.translationY = -dp(activity, 120).toFloat() - top
                card.alpha = 0f
                card.animate().translationY(0f).alpha(1f).setDuration(220L).start()
            }
            view = WeakReference(frame)
            replies = all
            main.removeCallbacks(hide)
            main.postDelayed(hide, BANNER_MS)
            return true
        }

        fun dismiss() {
            main.removeCallbacks(hide)
            val v = view?.get() ?: return
            view = null
            replies = emptyList()
            val card = (v as? ViewGroup)?.getChildAt(0) ?: run { (v.parent as? ViewGroup)?.removeView(v); return }
            card.animate().translationY(-card.bottom.toFloat()).alpha(0f).setDuration(180L)
                .withEndAction { (v.parent as? ViewGroup)?.removeView(v) }.start()
        }
    }

    /** A ScrollView that refreshes when pulled down from the top (no SwipeRefreshLayout: no dependencies). */
    private class PullScroll(context: Context) : ScrollView(context) {
        var onPull: () -> Unit = {}
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val trigger = dp(context, 64).toFloat()
        private var startY = 0f
        private var armed = false
        private var pulling = false

        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startY = e.y; armed = !canScrollVertically(-1); pulling = false }
                MotionEvent.ACTION_MOVE -> if (armed) {
                    val dy = e.y - startY
                    if (!pulling && dy > slop && !canScrollVertically(-1)) {
                        pulling = true
                        // the rows under the finger must not take it as a tap
                        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    } else if (!pulling && dy < -slop) {
                        armed = false
                    }
                    if (pulling) { getChildAt(0)?.translationY = (dy / 2f).coerceIn(0f, trigger); return true }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (pulling) {
                    val far = (e.y - startY) / 2f >= trigger
                    getChildAt(0)?.animate()?.translationY(0f)?.setDuration(150L)?.start()
                    pulling = false
                    armed = false
                    if (far && e.actionMasked == MotionEvent.ACTION_UP) onPull()
                    return true
                }
            }
            return super.dispatchTouchEvent(e)
        }
    }

    /** The marked screenshot of a report, full screen; a tap or Back closes it. */
    private fun viewShot(activity: Activity, id: String) {
        val m = ViewGroup.LayoutParams.MATCH_PARENT
        val d = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar)
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            contentDescription = "Your screenshot. Tap to close."
            Shots.cached(id)?.let { setImageBitmap(it) }
            setOnClickListener { d.dismiss() }
        }
        d.setContentView(image)
        d.window?.let { win -> win.setLayout(m, m); win.setBackgroundDrawable(ColorDrawable(Color.BLACK)) }
        try { d.show() } catch (e: RuntimeException) { return }
        val url = Shots.shotUrl(activity.applicationContext, id) ?: return
        chatIo.execute {
            val full = try { fetchImage(url).second?.let { Shots.decode(it, 2000, Bitmap.Config.ARGB_8888) } } catch (e: IOException) { null }
            if (full != null) main.post { if (d.isShowing) image.setImageBitmap(full) }
        }
    }

    /** The chat: "Your feedback" (one row per report) and, on top of it, one conversation. */
    private class ChatScreen(val activity: Activity) {
        private val c = Palette(activity)
        private val app = Ui.appLabel(activity)
        private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        private val dialog = object : Dialog(activity, dialogTheme(c)) {
            @Deprecated("Deprecated in Java")
            @Suppress("DEPRECATION")
            override fun onBackPressed() { if (!back()) super.onBackPressed() }
        }
        private val m = ViewGroup.LayoutParams.MATCH_PARENT
        private val w = ViewGroup.LayoutParams.WRAP_CONTENT

        private val nav = ImageView(activity)
        private val title = TextView(activity)
        private val fixedChip = TextView(activity)
        private val body = FrameLayout(activity)
        private val listView = LinearLayout(activity)
        private val note = TextView(activity) // "Loading…", "Refreshing…", errors, over the list
        private val listScroll = PullScroll(activity)
        private val listBox = LinearLayout(activity)

        private var threads: List<FeedbackWire.Conversation> = knownThreads ?: emptyList()
        private var loaded = knownThreads != null
        private var loading = false
        private var wanted: String? = null // a conversation asked for before the list came
        private var talk: Talk? = null

        // while a conversation is open, it is asked for again every 10 s
        private val tick = object : Runnable {
            override fun run() {
                if (talk != null && resumed() != null) refresh()
                main.postDelayed(this, CHAT_POLL_MS)
            }
        }

        private fun dp(v: Int) = dp(activity, v)

        fun alive() = usable(activity) && dialog.isShowing

        fun show(thread: String?) {
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(c.surface) }

            // top bar: close (back in a conversation), title, "Fixed"
            val bar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, dp(16), 0)
            }
            nav.scaleType = ImageView.ScaleType.CENTER_INSIDE
            nav.setPadding(dp(12), dp(12), dp(12), dp(12))
            nav.background = RippleDrawable(ColorStateList.valueOf(withAlpha(c.onSurface, 0.12f)), null, null)
            nav.isClickable = true
            nav.setOnClickListener { if (!back()) dialog.dismiss() }
            bar.addView(nav, LinearLayout.LayoutParams(dp(48), dp(48)))
            title.setTextColor(c.onSurface)
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            title.setPadding(dp(4), 0, dp(8), 0)
            title.isSingleLine = true
            title.ellipsize = TextUtils.TruncateAt.END
            bar.addView(title, LinearLayout.LayoutParams(0, w, 1f))
            chip(fixedChip, "Fixed")
            fixedChip.visibility = View.GONE
            bar.addView(fixedChip, LinearLayout.LayoutParams(w, w))
            root.addView(bar, LinearLayout.LayoutParams(m, dp(64)))

            listView.orientation = LinearLayout.VERTICAL
            note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            note.gravity = Gravity.CENTER
            note.setPadding(dp(16), dp(4), dp(16), dp(8))
            showNote(null)
            listView.addView(note, LinearLayout.LayoutParams(m, w))
            listBox.orientation = LinearLayout.VERTICAL
            listScroll.isFillViewport = true
            listScroll.onPull = { if (!loading) { showNote("Refreshing…"); refresh() } }
            listScroll.addView(listBox, FrameLayout.LayoutParams(m, w))
            listView.addView(listScroll, LinearLayout.LayoutParams(m, 0, 1f))
            root.addView(body, LinearLayout.LayoutParams(m, 0, 1f))

            dialog.setContentView(root)
            dialog.setOnDismissListener {
                if (chat === this) chat = null
                main.removeCallbacks(tick)
            }
            dress(dialog, root, c)
            showList()
            dialog.show()
            refresh()
            if (thread != null) openThread(thread)
            main.postDelayed(tick, CHAT_POLL_MS)
        }

        /** Back: from a conversation to the list. False when there is nowhere to go back to. */
        private fun back(): Boolean {
            if (talk == null) return false
            showList()
            return true
        }

        private fun chip(v: TextView, label: String) {
            v.text = label
            v.setTextColor(c.onSecondaryContainer)
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            v.typeface = medium
            v.background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(c.secondaryContainer) }
            v.setPadding(dp(8), dp(2), dp(8), dp(2))
        }

        private fun showNote(text: String?, isError: Boolean = false) {
            note.text = text ?: ""
            note.setTextColor(if (isError) c.error else c.onSurfaceVariant)
            note.visibility = if (text == null) View.GONE else View.VISIBLE
        }

        /** A fix started or stopped loading, was taken, failed or was undone: draw what shows it again. */
        fun patchesChanged() {
            if (!alive()) return
            val t = talk
            if (t != null) t.redrawPatches() else renderList()
        }

        fun refresh() {
            if (loading || !alive()) return
            val url = base() ?: return
            val ctx = activity.applicationContext
            loading = true
            if (!loaded) showNote("Loading…")
            chatIo.execute {
                var list: List<FeedbackWire.Conversation>? = null
                var err: String? = null
                try {
                    val (code, text) = http("GET", "$url/threads?token=${token(ctx)}")
                    if (code == 200) list = FeedbackWire.parseThreads(text)
                    else { Log.w(TAG, "threads: HTTP $code"); err = "Could not load your feedback. Pull down to try again." }
                } catch (e: IOException) {
                    err = "No connection. Pull down to try again."
                } catch (e: org.json.JSONException) {
                    err = "Could not load your feedback. Pull down to try again."
                }
                main.post { loaded(list, err) }
            }
        }

        private fun loaded(list: List<FeedbackWire.Conversation>?, err: String?) {
            loading = false
            if (!alive()) return
            if (list == null) {
                showNote(err, isError = true)
                return
            }
            showNote(null)
            threads = list
            loaded = true
            knownThreads = list
            if (list.isNotEmpty()) prefs(activity).edit().putBoolean("threads", true).apply()
            val want = wanted
            val t = talk
            when {
                want != null -> openThread(want)
                t != null -> list.firstOrNull { it.id == t.id }?.let {
                    t.update(it)
                    Seen.mark(activity, it)
                    fixedChip.visibility = if (it.status == "fixed") View.VISIBLE else View.GONE
                }
                else -> renderList()
            }
        }

        private fun showList() {
            talk = null
            body.removeAllViews()
            body.addView(listView, FrameLayout.LayoutParams(m, m))
            nav.setImageDrawable(Icon(Icon.CLOSE, c.onSurface))
            nav.contentDescription = "Close"
            title.text = "Your feedback"
            fixedChip.visibility = View.GONE
            hideKeyboard()
            renderList()
        }

        private fun hideKeyboard() {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
            dialog.window?.decorView?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
        }

        fun openThread(id: String) {
            val t = threads.firstOrNull { it.id == id }
            if (t == null) {
                // not in the list yet: wait for the answer; once it is in and still not there, stay on the list
                wanted = if (loading) id else null
                if (wanted == null) renderList()
                return
            }
            wanted = null
            val view = Talk(t.id)
            talk = view
            body.removeAllViews()
            body.addView(view.root, FrameLayout.LayoutParams(m, m))
            nav.setImageDrawable(Icon(Icon.BACK, c.onSurface))
            nav.contentDescription = "Back"
            title.text = t.number?.let { "Feedback #$it" } ?: "Your feedback"
            fixedChip.visibility = if (t.status == "fixed") View.VISIBLE else View.GONE
            view.update(t)
            Seen.mark(activity, t)
        }

        // ---- the list ----

        private fun renderList() {
            if (talk != null) return
            listBox.removeAllViews()
            if (!loaded) return
            if (threads.isEmpty()) {
                listBox.gravity = Gravity.CENTER
                listBox.addView(ImageView(activity).apply { setImageDrawable(Icon(Icon.CHAT, c.onSurfaceVariant)) }, LinearLayout.LayoutParams(dp(48), dp(48)))
                listBox.addView(TextView(activity).apply {
                    text = "No feedback yet. Shake your phone to send some."
                    setTextColor(c.onSurfaceVariant)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(m, w).apply { setMargins(dp(32), dp(16), dp(32), dp(24)) })
                val bg = GradientDrawable().apply { setColor(c.primary) }
                listBox.addView(TextView(activity).apply {
                    text = "Send feedback"
                    setTextColor(c.onPrimary)
                    stylePill(this, bg, c.onPrimary)
                    setOnClickListener {
                        dialog.dismiss()
                        main.post { open(activity) }
                    }
                }, LinearLayout.LayoutParams(w, dp(40)))
                return
            }
            listBox.gravity = Gravity.TOP
            val seen = Seen.all(activity)
            for (t in threads) listBox.addView(row(t, Seen.unread(t, seen)), LinearLayout.LayoutParams(m, w))
        }

        /** The report's screenshot, or a mic or note glyph when it has none. */
        private fun thumb(t: FeedbackWire.Conversation, size: Int): ImageView = ImageView(activity).apply {
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(c.secondaryContainer) }
            clipToOutline = true
            val glyph = {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                val pad = size / 4
                setPadding(pad, pad, pad, pad)
                setImageDrawable(Icon(if (t.voiceSeconds != null && t.text.isBlank()) Icon.MIC else Icon.NOTE, c.onSecondaryContainer))
            }
            if (t.screenshot) {
                scaleType = ImageView.ScaleType.CENTER_CROP
                tag = t.id
                Shots.load(activity.applicationContext, t.id) { b ->
                    if (tag != t.id) return@load
                    if (b != null) setImageBitmap(b) else glyph()
                }
            } else {
                glyph()
            }
        }

        private fun row(t: FeedbackWire.Conversation, unread: Boolean): View {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(72)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = RippleDrawable(ColorStateList.valueOf(withAlpha(c.onSurface, 0.12f)), null, ColorDrawable(Color.WHITE))
                isClickable = true
                setOnClickListener { openThread(t.id) }
            }
            row.addView(thumb(t, dp(48)), LinearLayout.LayoutParams(dp(48), dp(48)))
            val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            top.addView(TextView(activity).apply {
                text = t.title
                setTextColor(c.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                if (unread) typeface = medium
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, w, 1f))
            top.addView(TextView(activity).apply {
                text = Ui.stamp(t.last)
                setTextColor(if (unread) c.primary else c.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isSingleLine = true
            }, LinearLayout.LayoutParams(w, w).apply { leftMargin = dp(8) })
            col.addView(top)
            val bottom = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val last = t.messages.lastOrNull()
            val preview = when {
                last == null -> "No reply yet"
                last.fromTeam -> last.text
                else -> "You: ${last.text}"
            }
            bottom.addView(TextView(activity).apply {
                text = preview.replace('\n', ' ')
                setTextColor(if (unread) c.onSurface else c.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, w, 1f))
            val trying = activePatch != null && activePatchThread == t.id
            if (trying) {
                bottom.addView(TextView(activity).also { chip(it, "Trying a fix") }, LinearLayout.LayoutParams(w, w).apply { leftMargin = dp(8) })
            }
            if (t.status == "fixed") {
                bottom.addView(TextView(activity).also { chip(it, "Fixed") }, LinearLayout.LayoutParams(w, w).apply { leftMargin = dp(8) })
            }
            if (unread) {
                bottom.addView(View(activity).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c.primary) }
                }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { leftMargin = dp(8) })
            }
            col.addView(bottom, LinearLayout.LayoutParams(m, w).apply { topMargin = dp(2) })
            row.addView(col, LinearLayout.LayoutParams(0, w, 1f).apply { leftMargin = dp(16) })
            row.contentDescription = buildString {
                append(t.title).append(", ").append(Ui.stamp(t.last)).append(". ").append(preview)
                if (trying) append(". Trying a fix")
                if (t.status == "fixed") append(". Fixed")
                if (unread) append(". New reply")
            }
            return row
        }

        // ---- one conversation ----

        /** A fix in a makers' bubble: its box in the bubble, and the hint line under the bubble. */
        private class PatchUi(val patch: FeedbackWire.Patch, val box: LinearLayout, val hint: TextView)

        private inner class Talk(val id: String) {
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            private val scroll = ScrollView(activity)
            private val content = LinearLayout(activity)
            private val error = TextView(activity)
            private val input = EditText(activity)
            private val sendBg = GradientDrawable()
            private val send = TextView(activity)
            private val pending = ArrayList<View>() // their messages on the way, at the end
            private var drawn: String? = null
            private var atBottom = true
            private val patchUis = ArrayList<PatchUi>() // the fixes in the makers' bubbles drawn now
            private val widest = min((activity.resources.displayMetrics.widthPixels * 0.78f).roundToInt(), dp(360))

            init {
                content.orientation = LinearLayout.VERTICAL
                content.setPadding(dp(12), dp(8), dp(12), dp(12))
                scroll.isFillViewport = true
                scroll.addView(content, FrameLayout.LayoutParams(m, w))
                scroll.setOnScrollChangeListener { _, _, _, _, _ -> atBottom = !scroll.canScrollVertically(1) }
                // the keyboard coming up shrinks the list: keep the newest message in sight
                scroll.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom -> if (bottom != oldBottom && atBottom) toBottom() }
                root.addView(scroll, LinearLayout.LayoutParams(m, 0, 1f))

                error.setTextColor(c.error)
                error.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                error.setPadding(dp(16), dp(4), dp(16), 0)
                error.visibility = View.GONE
                root.addView(error, LinearLayout.LayoutParams(m, w))

                // bottom: the reply field (grows to 4 lines) and Send
                val composer = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.BOTTOM
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
                val box = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setStroke(dp(1), c.outline) }
                input.background = box
                input.hint = "Reply to the $app team"
                input.setHintTextColor(c.onSurfaceVariant)
                input.setTextColor(c.onSurface)
                input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                input.minHeight = dp(40)
                input.setPadding(dp(16), dp(8), dp(16), dp(8))
                input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                input.filters = arrayOf(InputFilter.LengthFilter(2000))
                input.minLines = 1
                input.maxLines = 4
                input.setOnFocusChangeListener { _, focused -> box.setStroke(dp(if (focused) 2 else 1), if (focused) c.primary else c.outline) }
                input.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) = refreshSend()
                })
                composer.addView(input, LinearLayout.LayoutParams(0, w, 1f))
                send.text = "Send"
                stylePill(send, sendBg, c.onPrimary)
                send.setOnClickListener { send() }
                composer.addView(send, LinearLayout.LayoutParams(w, dp(40)).apply { leftMargin = dp(8) })
                root.addView(composer, LinearLayout.LayoutParams(m, w))
                refreshSend()
            }

            private fun refreshSend() {
                val on = input.text.isNotBlank()
                send.isEnabled = on
                sendBg.setColor(if (on) c.primary else withAlpha(c.onSurface, 0.12f))
                send.setTextColor(if (on) c.onPrimary else withAlpha(c.onSurface, 0.38f))
            }

            private fun toBottom() { scroll.post { scroll.scrollTo(0, content.height) } }

            private fun append(v: View) = content.addView(v, LinearLayout.LayoutParams(m, w))

            /** Draws [t] again when something in it changed; the messages still on their way stay at the end. */
            fun update(t: FeedbackWire.Conversation) {
                val sig = t.messages.joinToString("|") { "${it.id}@${it.at}" } + "#" + t.status
                if (sig == drawn) return
                val first = drawn == null
                drawn = sig
                content.removeAllViews()
                patchUis.clear()
                append(report(t))
                for (msg in t.messages) append(message(msg))
                for (p in pending) append(p)
                if (first || atBottom) toBottom()
            }

            private fun bubble(mine: Boolean): LinearLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val r = dp(18).toFloat()
                val tail = dp(4).toFloat()
                background = GradientDrawable().apply {
                    setColor(if (mine) c.primaryContainer else c.surfaceContainer)
                    // top-left, top-right, bottom-right, bottom-left: the small corner points at who said it
                    cornerRadii = if (mine) floatArrayOf(r, r, r, r, tail, tail, r, r) else floatArrayOf(r, r, r, r, r, r, tail, tail)
                }
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }

            private fun said(text: String, mine: Boolean) = TextView(activity).apply {
                this.text = text
                setTextColor(if (mine) c.onPrimaryContainer else c.onSurface)
                setLinkTextColor(if (mine) c.onPrimaryContainer else c.primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                maxWidth = widest - dp(28)
                autoLinkMask = Linkify.WEB_URLS
                setTextIsSelectable(true)
            }

            private fun small(text: String) = TextView(activity).apply {
                this.text = text
                setTextColor(c.onSurfaceVariant)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }

            /** A bubble on its side, with a label over it and a line under it. */
            private fun line(mine: Boolean, label: String?, bubble: View, meta: String): LinearLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (mine) Gravity.END else Gravity.START
                setPadding(0, dp(6), 0, dp(6))
                if (label != null) addView(small(label), LinearLayout.LayoutParams(w, w).apply { setMargins(dp(12), 0, dp(12), dp(4)) })
                addView(bubble, LinearLayout.LayoutParams(w, w))
                addView(small(meta), LinearLayout.LayoutParams(w, w).apply { setMargins(dp(12), dp(4), dp(12), 0) })
            }

            /** Their original report, as their own first bubble. */
            private fun report(t: FeedbackWire.Conversation): View {
                val b = bubble(true)
                if (t.screenshot) {
                    val shotW = min(dp(200), widest - dp(28))
                    val image = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(withAlpha(c.onPrimaryContainer, 0.08f)) }
                        clipToOutline = true
                        contentDescription = "Your screenshot. Tap to see it whole."
                        isClickable = true
                        setOnClickListener { viewShot(activity, t.id) }
                    }
                    b.addView(image, LinearLayout.LayoutParams(shotW, dp(260)))
                    Shots.load(activity.applicationContext, t.id) { bmp ->
                        if (bmp == null) { image.visibility = View.GONE; return@load }
                        image.setImageBitmap(bmp)
                        val h = (shotW.toFloat() * bmp.height / bmp.width).roundToInt().coerceIn(dp(120), dp(360))
                        image.layoutParams = image.layoutParams.apply { height = h }
                    }
                }
                val text = t.text.trim()
                if (text.isNotEmpty()) b.addView(said(text, true), LinearLayout.LayoutParams(w, w).apply { if (t.screenshot) topMargin = dp(8) })
                t.voiceSeconds?.let { s ->
                    b.addView(TextView(activity).apply {
                        this.text = FeedbackWire.voiceLabel(s)
                        setTextColor(c.onPrimaryContainer)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = medium
                        val d = Icon(Icon.MIC, c.onPrimaryContainer).apply { setBounds(0, 0, dp(16), dp(16)) }
                        setCompoundDrawables(d, null, null, null)
                        compoundDrawablePadding = dp(6)
                        gravity = Gravity.CENTER_VERTICAL
                    }, LinearLayout.LayoutParams(w, w).apply { if (t.screenshot || text.isNotEmpty()) topMargin = dp(8) })
                    t.transcript?.let { tr ->
                        b.addView(TextView(activity).apply {
                            this.text = tr
                            setTextColor(withAlpha(c.onPrimaryContainer, 0.75f))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                            maxWidth = widest - dp(28)
                        }, LinearLayout.LayoutParams(w, w).apply { topMargin = dp(4) })
                    }
                }
                if (b.childCount == 0) b.addView(said("Feedback", true))
                return line(true, null, b, "Sent ${Ui.stamp(t.at)}")
            }

            private fun message(msg: FeedbackWire.Message, meta: String = Ui.stamp(msg.at)): View {
                val mine = !msg.fromTeam
                val b = bubble(mine)
                b.addView(said(msg.text, mine))
                val patch = msg.patch
                val link = msg.installLink
                var ui: PatchUi? = null
                if (!mine && patch != null) {
                    val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.START }
                    b.addView(box, LinearLayout.LayoutParams(w, w).apply { topMargin = dp(10) })
                    ui = PatchUi(patch, box, small("Does it work? Tell them below."))
                } else if (!mine && link != null) {
                    val bg = GradientDrawable().apply { setColor(c.primary) }
                    b.addView(TextView(activity).apply {
                        this.text = "Install test build"
                        setTextColor(c.onPrimary)
                        stylePill(this, bg, c.onPrimary)
                        setOnClickListener { Ui.openLink(activity, link) }
                    }, LinearLayout.LayoutParams(w, dp(40)).apply { topMargin = dp(10) })
                }
                val shown = line(mine, if (mine) null else "$app team", b, meta)
                ui?.let {
                    shown.addView(it.hint, LinearLayout.LayoutParams(w, w).apply { setMargins(dp(12), dp(2), dp(12), 0) })
                    patchUis.add(it)
                    drawPatch(it)
                }
                return shown
            }

            fun redrawPatches() {
                patchUis.forEach { drawPatch(it) }
                if (atBottom) toBottom()
            }

            /** What a fix in a bubble shows: Try the fix, getting it, trying it (Go back), or no handler. */
            private fun drawPatch(ui: PatchUi) {
                val p = ui.patch
                val box = ui.box
                box.removeAllViews()
                val active = activePatch == p.id
                ui.hint.visibility = if (active && p.id in patchTried) View.VISIBLE else View.GONE
                when {
                    active -> {
                        box.addView(TextView(activity).apply {
                            text = "You're trying this fix"
                            setTextColor(c.onSurface)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            typeface = medium
                        }, LinearLayout.LayoutParams(w, w))
                        val bg = GradientDrawable().apply { setColor(c.secondaryContainer) }
                        box.addView(TextView(activity).apply {
                            text = "Go back"
                            setTextColor(c.onSecondaryContainer)
                            stylePill(this, bg, c.onSecondaryContainer)
                            setOnClickListener {
                                revertPatch(activity.applicationContext, p.id)
                                patchesChanged()
                            }
                        }, LinearLayout.LayoutParams(w, dp(40)).apply { topMargin = dp(8) })
                    }
                    onPatch == null -> box.addView(small("This fix comes with the next update"), LinearLayout.LayoutParams(w, w))
                    p.id in patchLoading -> {
                        // the pill, disabled, with a spinner in it
                        val pill = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(withAlpha(c.onSurface, 0.12f)) }
                            setPadding(dp(16), 0, dp(24), 0)
                            contentDescription = "Getting the fix…"
                        }
                        pill.addView(ProgressBar(activity).apply {
                            isIndeterminate = true
                            indeterminateTintList = ColorStateList.valueOf(c.onSurfaceVariant)
                        }, LinearLayout.LayoutParams(dp(18), dp(18)))
                        pill.addView(TextView(activity).apply {
                            text = "Getting the fix…"
                            setTextColor(c.onSurfaceVariant)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            typeface = medium
                        }, LinearLayout.LayoutParams(w, w).apply { leftMargin = dp(8) })
                        box.addView(pill, LinearLayout.LayoutParams(w, dp(40)))
                    }
                    else -> {
                        val bg = GradientDrawable().apply { setColor(c.primary) }
                        box.addView(TextView(activity).apply {
                            text = "Try the fix"
                            setTextColor(c.onPrimary)
                            stylePill(this, bg, c.onPrimary)
                            setOnClickListener { tryPatch(activity.applicationContext, this@Talk.id, p) }
                        }, LinearLayout.LayoutParams(w, dp(40)))
                        patchErrors[p.id]?.let { why ->
                            box.addView(TextView(activity).apply {
                                text = why
                                setTextColor(c.error)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                maxWidth = widest - dp(28)
                            }, LinearLayout.LayoutParams(w, w).apply { topMargin = dp(6) })
                        }
                    }
                }
            }

            private fun send() {
                val text = input.text.toString().trim()
                if (text.isEmpty()) return
                val url = base() ?: return
                val ctx = activity.applicationContext
                input.setText("")
                error.visibility = View.GONE
                // shown at once as "Sending…", replaced by the server's copy
                val shown = message(FeedbackWire.Message("", false, text, System.currentTimeMillis(), null), meta = "Sending…")
                pending.add(shown)
                append(shown)
                atBottom = true
                toBottom()
                chatIo.execute {
                    var sent: FeedbackWire.Message? = null
                    var err: String? = null
                    try {
                        val body = FeedbackWire.messageBody(token(ctx), text).toString()
                        val (code, answer) = http("POST", "$url/threads/${URLEncoder.encode(id, "UTF-8")}/messages", body)
                        when {
                            code in 200..299 -> sent = FeedbackWire.parseSent(answer) ?: FeedbackWire.Message("", false, text, System.currentTimeMillis(), null)
                            code == 429 -> err = "You are sending a lot. Try again in a minute."
                            code == 404 -> err = "This conversation is no longer there."
                            code == 400 -> err = FeedbackWire.errorText(answer) ?: "Could not send this message."
                            else -> { Log.w(TAG, "reply: HTTP $code"); err = "Could not send. Try again." }
                        }
                    } catch (e: IOException) {
                        err = "No connection. Your message was not sent."
                    }
                    main.post { sent(shown, text, sent, err) }
                }
            }

            private fun sent(shown: View, text: String, msg: FeedbackWire.Message?, err: String?) {
                pending.remove(shown)
                content.removeView(shown)
                if (msg != null) {
                    threads = threads.map { if (it.id == id) it.with(msg) else it }.sortedByDescending { it.last }
                    knownThreads = threads
                    if (talk === this) threads.firstOrNull { it.id == id }?.let { update(it) }
                    return
                }
                // keep what they wrote, and say why it did not go
                if (input.text.isBlank()) { input.setText(text); input.setSelection(input.text.length) }
                error.text = err ?: "Could not send. Try again."
                error.visibility = View.VISIBLE
            }
        }
    }

    // ---- network -----------------------------------------------------------------------------

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("appdev.feedback", Context.MODE_PRIVATE)

    @Synchronized
    private fun token(c: Context): String {
        val p = prefs(c)
        p.getString("token", null)?.let { if (it.length == 32) return it }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val t = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        p.edit().putString("token", t).apply()
        return t
    }

    private fun outboxDir(c: Context) = File(c.filesDir, "appdev-feedback/outbox")

    private fun base(): String? {
        val k = key ?: return null
        return "$server/feedback/v1/${URLEncoder.encode(k, "UTF-8")}"
    }

    private fun post(c: Context, body: String, at: Long): FeedbackWire.Outcome {
        val url = base() ?: return FeedbackWire.Outcome.RETRY
        return try {
            val (code, text) = http("POST", url, body)
            if (code !in 200..299) Log.w(TAG, "feedback not accepted: HTTP $code")
            if (code in 200..299) FeedbackWire.feedbackId(text)?.let { rememberSent(c, it, at) }
            FeedbackWire.outcome(code)
        } catch (e: IOException) {
            Log.w(TAG, "feedback not sent: ${e.javaClass.simpleName}")
            FeedbackWire.Outcome.RETRY
        }
    }

    private fun http(method: String, url: String, body: String? = null): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 30_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.use { s -> s.readBytes().toString(Charsets.UTF_8) } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun flushOutbox() {
        val c = app ?: return
        if (base() == null || !flushing.compareAndSet(false, true)) return
        io.execute {
            try {
                val box = FeedbackWire.Outbox(outboxDir(c))
                for (f in box.list()) {
                    val body = box.read(f) ?: continue
                    val at = try { JSONObject(body).optLong("at", 0L) } catch (e: org.json.JSONException) { 0L }
                    when (post(c, body, at)) {
                        FeedbackWire.Outcome.RETRY -> return@execute
                        else -> box.remove(f)
                    }
                }
            } finally {
                flushing.set(false)
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (resumed() == null || SystemClock.elapsedRealtime() >= pollUntil) return
            fetchReplies()
            main.postDelayed(this, POLL_EVERY_MS)
        }
    }

    private fun schedulePoll() {
        main.removeCallbacks(poll)
        if (isResumed && SystemClock.elapsedRealtime() < pollUntil) main.postDelayed(poll, POLL_EVERY_MS)
    }

    private fun fetchReplies() {
        val c = app ?: return
        val url = base() ?: return
        if (!fetching.compareAndSet(false, true)) return
        io.execute {
            try {
                val after = prefs(c).getLong("replyAt", 0L)
                val (code, text) = http("GET", "$url/replies?token=${token(c)}&after=$after")
                if (code != 200) { Log.w(TAG, "replies: HTTP $code"); return@execute }
                val replies = FeedbackWire.parseReplies(text).filter { it.at > after }.sortedBy { it.at }
                if (replies.isNotEmpty()) main.post { showReplies(replies) }
            } catch (e: IOException) {
                Log.w(TAG, "replies: ${e.javaClass.simpleName}")
            } catch (e: org.json.JSONException) {
                Log.w(TAG, "replies: bad JSON")
            } finally {
                fetching.set(false)
            }
        }
    }

    /** Feedback id -> when it was made, for the last 50 sent: tells the sheet this install has sent feedback before. */
    @Synchronized
    private fun rememberSent(c: Context, id: String, at: Long) {
        val p = prefs(c)
        val map = try { JSONObject(p.getString("sent", "{}") ?: "{}") } catch (e: org.json.JSONException) { JSONObject() }
        map.put(id, at)
        val keys = map.keys().asSequence().toList()
        if (keys.size > 50) keys.sortedBy { map.optLong(it) }.take(keys.size - 50).forEach { map.remove(it) }
        p.edit().putString("sent", map.toString()).apply()
    }

    /** Whether this install has sent feedback (or has conversations): the sheet then offers "Your feedback". */
    private fun hasSent(c: Context): Boolean {
        val p = prefs(c)
        if (p.getBoolean("threads", false)) return true
        return try { JSONObject(p.getString("sent", "{}") ?: "{}").length() > 0 } catch (e: org.json.JSONException) { false }
    }

    /** New replies: announced once, in the banner; the open chat shows them itself. */
    private fun showReplies(queue: List<FeedbackWire.Reply>) {
        if (showing) return // the sheet is open: they are announced after it closes
        val activity = resumed() ?: return
        val p = prefs(activity)
        val seen = p.getLong("replyAt", 0L)
        val fresh = queue.filter { it.at > seen }
        if (fresh.isEmpty()) return
        val open = chat?.takeIf { it.alive() }
        if (open != null) {
            open.refresh()
        } else if (!Banner.show(activity, fresh)) {
            Log.w(TAG, "could not show a reply")
            return
        }
        p.edit().putLong("replyAt", fresh.maxOf { it.at }).apply()
    }

    // ---- fixes (Match JSX patches) -------------------------------------------------------------

    private const val PATCH_FAILED = "The fix could not be loaded"
    private const val PATCH_UNCHECKED = "The fix could not be checked"

    // the chat draws from these; main thread
    private val patchLoading = HashSet<String>() // patch ids being fetched
    private val patchErrors = HashMap<String, String>() // patch id -> why its last try failed
    private val patchTried = HashSet<String>() // tried in this run: its bubble asks whether it works

    private fun restorePatch(c: Context) {
        val saved = try { JSONObject(prefs(c).getString("patch", null) ?: return) } catch (e: org.json.JSONException) { return }
        activePatch = saved.optString("id").takeIf { it.isNotEmpty() }
        activePatchThread = saved.optString("thread").takeIf { it.isNotEmpty() }
        activePush = saved.optString("push").takeIf { it.isNotEmpty() }
    }

    private fun setActivePatch(c: Context, id: String?, thread: String?, push: String? = null) {
        activePatch = id
        activePatchThread = if (id == null) null else thread
        activePush = if (id == null) null else push
        val e = prefs(c).edit()
        if (id == null) e.remove("patch") else e.putString("patch", JSONObject().put("id", id).put("thread", thread ?: JSONObject.NULL).put("push", push ?: JSONObject.NULL).toString())
        e.apply()
    }

    /** "Try the fix": fetch and check it off the main thread, then hand it to [onPatch]. Main thread. */
    private fun tryPatch(c: Context, thread: String, p: FeedbackWire.Patch) {
        if (p.id in patchLoading || activePatch == p.id) return
        patchLoading.add(p.id)
        patchErrors.remove(p.id)
        chat?.patchesChanged()
        chatIo.execute {
            var got: AppDevFeedbackPatch? = null
            var why: String? = null
            try {
                got = loadPatch(p)
            } catch (e: FeedbackWire.PatchCheckFailed) {
                Log.w(TAG, "fix ${p.id}: ${e.message}")
                why = PATCH_UNCHECKED
            } catch (e: IOException) {
                Log.w(TAG, "fix ${p.id}: ${e.javaClass.simpleName}")
                why = PATCH_FAILED
            } catch (e: OutOfMemoryError) {
                why = PATCH_FAILED
            }
            val loaded = got
            val failed = why
            main.post {
                patchLoading.remove(p.id)
                val err = failed ?: loaded?.let { applyPatch(c, thread, it) } ?: PATCH_FAILED
                if (err.isNotEmpty()) patchErrors[p.id] = err
                chat?.patchesChanged()
            }
        }
    }

    /** Hands [p] to the app: "" when it took it, else what to say. Only one is active: the old one goes first. Main thread. */
    private fun applyPatch(c: Context, thread: String, p: AppDevFeedbackPatch): String {
        val handler = onPatch ?: return PATCH_FAILED
        activePatch?.takeIf { it != p.id }?.let { revertPatch(c, it) }
        val took = try { handler(p) } catch (e: RuntimeException) {
            Log.w(TAG, "onPatch threw ${e.javaClass.simpleName}")
            false
        }
        if (!took) return PATCH_FAILED
        setActivePatch(c, p.id, thread)
        patchTried.add(p.id)
        return ""
    }

    /** "Go back": the app returns to its own bundles. Main thread. */
    private fun revertPatch(c: Context, id: String) {
        try { onPatchRevert?.invoke(id) } catch (e: RuntimeException) { Log.w(TAG, "onPatchRevert threw ${e.javaClass.simpleName}") }
        val push = if (activePatch == id) activePush else null
        if (activePatch == id) setActivePatch(c, null, null)
        patchTried.remove(id)
        push?.let { sendPushState(c, it, "reverted") }
    }

    // ---- pushes: Match screens the makers send to this person (GET …/pushes) ---------------------

    @Volatile private var lastPushFetch = 0L
    private val pushFetching = AtomicBoolean(false)

    /** At most once a minute, when the app comes to the front: this install's pushes, and the ones taken back. */
    private fun fetchPushes() {
        val c = app ?: return
        val url = base() ?: return
        val now = SystemClock.elapsedRealtime()
        if (lastPushFetch != 0L && now - lastPushFetch < 60_000L) return
        if (!pushFetching.compareAndSet(false, true)) return
        lastPushFetch = now
        chatIo.execute {
            try {
                val (version, build) = versionOf(c)
                val user = prefs(c).getString("user", null)
                val q = "token=${token(c)}&platform=android&build=${enc(build)}&version=${enc(version)}" + (user?.let { "&user=${enc(it)}" } ?: "")
                val (code, text) = http("GET", "$url/pushes?$q")
                if (code != 200) { Log.w(TAG, "pushes: HTTP $code"); return@execute }
                val (pushes, revoked) = FeedbackWire.parsePushes(text)
                main.post {
                    activePush?.takeIf { it in revoked }?.let { activePatch?.let { p -> revertPatch(c, p) } }
                    val handled = handledPushes(c)
                    pushes.filter { it.id !in handled && it.id != activePush }.maxByOrNull { it.at }?.let { handlePush(c, it) }
                }
            } catch (e: IOException) {
                Log.w(TAG, "pushes: ${e.javaClass.simpleName}")
            } catch (e: org.json.JSONException) {
                Log.w(TAG, "pushes: bad JSON")
            } finally {
                pushFetching.set(false)
            }
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun versionOf(c: Context): Pair<String, String> {
        val info = try { @Suppress("DEPRECATION") c.packageManager.getPackageInfo(c.packageName, 0) } catch (e: PackageManager.NameNotFoundException) { null }
        val code: Long = when { info == null -> 0L; Build.VERSION.SDK_INT >= 28 -> info.longVersionCode; else -> @Suppress("DEPRECATION") info.versionCode.toLong() }
        return (info?.versionName ?: "") to code.toString()
    }

    private fun handledPushes(c: Context): Set<String> =
        try { JSONObject(prefs(c).getString("pushes", "{}") ?: "{}").keys().asSequence().toSet() } catch (e: org.json.JSONException) { emptySet() }

    @Synchronized
    private fun markHandled(c: Context, id: String) {
        val p = prefs(c)
        val map = try { JSONObject(p.getString("pushes", "{}") ?: "{}") } catch (e: org.json.JSONException) { JSONObject() }
        map.put(id, System.currentTimeMillis())
        val keys = map.keys().asSequence().toList()
        if (keys.size > 100) keys.sortedBy { map.optLong(it) }.take(keys.size - 100).forEach { map.remove(it) }
        p.edit().putString("pushes", map.toString()).apply()
    }

    /** A push this install has not answered: put in at once ("apply") or asked first ("offer"). Main thread. */
    private fun handlePush(c: Context, push: FeedbackWire.Push) {
        if (onPatch == null) { markHandled(c, push.id); sendPushState(c, push.id, "unsupported"); return }
        val activity = resumed() ?: return // asked again the next time the app comes to the front
        if (showing) return
        sendPushState(c, push.id, "delivered")
        markHandled(c, push.id)
        val name = appName(activity)
        if (push.mode == "apply") {
            loadPush(c, push) { err ->
                val a = resumed() ?: return@loadPush
                if (err != null) { Toast.makeText(a, "Couldn’t update: $err", Toast.LENGTH_LONG).show(); return@loadPush }
                AlertDialog.Builder(a).setTitle("$name updated for you").setMessage(push.note)
                    .setNegativeButton("Go back") { _, _ -> goBack() }
                    .setPositiveButton("OK", null).show()
            }
            return
        }
        AlertDialog.Builder(activity).setTitle("$name has an update for you").setMessage(push.note)
            .setNegativeButton("Not now") { _, _ -> sendPushState(c, push.id, "declined") }
            .setPositiveButton("Try it") { _, _ ->
                loadPush(c, push) { err ->
                    val a = resumed() ?: return@loadPush
                    Toast.makeText(a, if (err != null) "Couldn’t update: $err" else "You’re trying the update. Shake to tell $name how it is.", Toast.LENGTH_LONG).show()
                }
            }.show()
    }

    /** Fetch and check the push's patch off the main thread, then hand it to [onPatch]; [done] gets null when taken. */
    private fun loadPush(c: Context, push: FeedbackWire.Push, done: (String?) -> Unit) {
        chatIo.execute {
            val got = try { loadPatch(push.patch) } catch (e: FeedbackWire.PatchCheckFailed) { null } catch (e: IOException) { null } catch (e: OutOfMemoryError) { null }
            main.post {
                if (got == null) { sendPushState(c, push.id, "failed", PATCH_UNCHECKED); done(PATCH_UNCHECKED); return@post }
                val handler = onPatch
                if (handler == null) { sendPushState(c, push.id, "unsupported"); done(PATCH_FAILED); return@post }
                activePatch?.let { revertPatch(c, it) }
                val took = try { handler(got) } catch (e: RuntimeException) { Log.w(TAG, "onPatch threw ${e.javaClass.simpleName}"); false }
                if (!took) { sendPushState(c, push.id, "failed", PATCH_FAILED); done(PATCH_FAILED); return@post }
                setActivePatch(c, got.id, null, push.id)
                sendPushState(c, push.id, "applied")
                done(null)
            }
        }
    }

    private fun sendPushState(c: Context, id: String, state: String, error: String? = null) {
        val url = base() ?: return
        chatIo.execute {
            try {
                http("POST", "$url/pushes/${enc(id)}/state", JSONObject().put("token", token(c)).put("state", state).put("error", error ?: JSONObject.NULL).toString())
            } catch (e: IOException) { Log.w(TAG, "push state: ${e.javaClass.simpleName}") }
        }
    }

    private fun appName(c: Context): String =
        try { c.applicationInfo.loadLabel(c.packageManager).toString() } catch (e: RuntimeException) { "The app" }

    /** The manifest, then every bundle in it, each checked against its SHA-256. Off the main thread. */
    private fun loadPatch(p: FeedbackWire.Patch): AppDevFeedbackPatch {
        val allowHttp = server.startsWith("http://") // a studio on a local network, never a public one
        if (!FeedbackWire.fetchable(p.manifest, allowHttp)) throw FeedbackWire.PatchCheckFailed("manifest URL")
        val manifest = String(fetchBytes(p.manifest, FeedbackWire.MAX_MANIFEST_BYTES), Charsets.UTF_8)
        val bundles = LinkedHashMap<String, ByteArray>()
        var total = 0L
        for (entry in FeedbackWire.patchBundles(manifest, p, allowHttp)) {
            val bytes = fetchBytes(entry.url, FeedbackWire.MAX_BUNDLE_BYTES)
            FeedbackWire.checkBundle(entry, bytes)
            total += bytes.size
            if (total > FeedbackWire.MAX_PATCH_BYTES) throw FeedbackWire.PatchCheckFailed("too large")
            bundles[entry.id] = bytes
        }
        return AppDevFeedbackPatch(p.id, p.screens.toList(), java.util.Collections.unmodifiableMap(bundles), manifest)
    }

    /** GET [url]'s body: at most [limit] bytes (more is a check failure), an IOException unless 200. */
    private fun fetchBytes(url: String, limit: Long): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code != 200) throw IOException("HTTP $code")
            if (conn.contentLengthLong > limit) throw FeedbackWire.PatchCheckFailed("too large")
            conn.inputStream.use { s ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > limit) throw FeedbackWire.PatchCheckFailed("too large")
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchImage(url: String): Pair<Int, ByteArray?> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 30_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "image/jpeg, image/png")
            val code = conn.responseCode
            if (code != 200) return code to null
            return code to conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    // ---- device ------------------------------------------------------------------------------

    private fun deviceInfo(a: Activity): JSONObject {
        val c = a.applicationContext
        val res = a.resources
        val cfg = res.configuration
        val dm = res.displayMetrics
        val pm = c.packageManager
        val pkg = c.packageName
        val info = try {
            @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0)
        } catch (e: PackageManager.NameNotFoundException) { null }
        val build: Long = when {
            info == null -> 0L
            Build.VERSION.SDK_INT >= 28 -> info.longVersionCode
            else -> @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        val languages = JSONArray()
        val locales = cfg.locales
        for (i in 0 until min(3, locales.size())) languages.put(locales[i].toLanguageTag())

        val battery = try { c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (e: RuntimeException) { null }
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val power = c.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val mem = ActivityManager.MemoryInfo().also { (c.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(it) }
        val freeDisk = try { StatFs(c.filesDir.path).availableBytes / (1024 * 1024) } catch (e: RuntimeException) { -1L }

        return JSONObject()
            .put("platform", "android")
            .put("os", "Android")
            .put("osVersion", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("simulator", FeedbackWire.isEmulator(Build.FINGERPRINT, Build.HARDWARE, Build.PRODUCT))
            .put("appVersion", info?.versionName ?: JSONObject.NULL)
            .put("build", build)
            .put("bundleId", pkg)
            .put("locale", Locale.getDefault().toLanguageTag())
            .put("languages", languages)
            .put("timeZone", TimeZone.getDefault().id)
            .put("screen", JSONObject()
                .put("width", (dm.widthPixels / dm.density).roundToInt())
                .put("height", (dm.heightPixels / dm.density).roundToInt())
                .put("scale", dm.density.toDouble()))
            .put("orientation", if (cfg.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait")
            .put("darkMode", (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
            .put("textSize", cfg.fontScale.toString())
            .put("lowPower", power?.isPowerSaveMode == true)
            .put("battery", if (level >= 0 && scale > 0) level.toDouble() / scale else JSONObject.NULL)
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("freeDiskMB", freeDisk)
            .put("memoryMB", mem.totalMem / (1024 * 1024))
            .put("network", network(c))
            .put("installSource", installSource(c))
            .put("view", a.javaClass.simpleName)
            .put("appSeconds", (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000)
    }

    /** Whether the app's manifest asks for the microphone (the SDK never adds the permission itself). */
    private fun declaresMic(c: Context): Boolean = try {
        @Suppress("DEPRECATION")
        val info = c.packageManager.getPackageInfo(c.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.contains(Manifest.permission.RECORD_AUDIO) == true
    } catch (e: Exception) { false }

    private fun network(c: Context): String {
        if (c.checkSelfPermission(android.Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) return "unknown"
        return try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "unknown"
            val net = cm.activeNetwork ?: return "none"
            val caps = cm.getNetworkCapabilities(net) ?: return "unknown"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> "unknown"
            }
        } catch (e: RuntimeException) { "unknown" }
    }

    private fun installSource(c: Context): String {
        if (c.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) return "debug"
        val installer = try {
            if (Build.VERSION.SDK_INT >= 30) c.packageManager.getInstallSourceInfo(c.packageName).installingPackageName
            else @Suppress("DEPRECATION") c.packageManager.getInstallerPackageName(c.packageName)
        } catch (e: Exception) { null }
        return FeedbackWire.installSource(installer)
    }
}

/**
 * A fix the app's makers sent in a reply (a Match JSX patch), handed to [AppDevFeedback.onPatch]
 * once every bundle has been fetched and its SHA-256 checked against the manifest.
 * [bundles]: screen id -> the bundle's JavaScript bytes; [manifest]: the manifest JSON as fetched.
 */
class AppDevFeedbackPatch(val id: String, val screens: List<String>, val bundles: Map<String, ByteArray>, val manifest: String)

/** The wire format and the outbox: no Android types, so it runs (and is tested) on a plain JVM. */
internal object FeedbackWire {
    enum class Outcome { SENT, RETRY, DROP }

    /** [patch]: a fix the reply carries instead of a test build link. */
    class Reply(val id: String, val feedback: String?, val number: Int?, val text: String, val at: Long, val installLink: String?, val patch: Patch? = null)

    /** A Match JSX patch: JS bundles that fix [screens] of the app, listed in the manifest at [manifest] (a URL). */
    class Patch(val id: String, val screens: List<String>, val manifest: String)

    /** One bundle a patch's manifest lists. */
    class PatchBundle(val id: String, val sha256: String, val url: String)

    /** The patch did not hold up: its manifest does not match it, or a bundle's bytes are not the ones it lists. */
    class PatchCheckFailed(why: String) : Exception(why)

    const val MAX_MANIFEST_BYTES = 256L * 1024
    const val MAX_BUNDLE_BYTES = 8L * 1024 * 1024
    const val MAX_PATCH_BYTES = 24L * 1024 * 1024
    private val HEX64 = Regex("[0-9a-f]{64}")

    /** One message after a report: [fromTeam] the makers' reply, else the person's own. */
    class Message(val id: String, val fromTeam: Boolean, val text: String, val at: Long, val installLink: String?, val patch: Patch? = null)

    /** One report and what came after it, oldest first. */
    class Conversation(
        val id: String, val number: Int?, val at: Long, val text: String, val marked: Boolean, val screenshot: Boolean,
        val voiceSeconds: Double?, val transcript: String?, val status: String, val last: Long, val messages: List<Message>,
    ) {
        val lastTeamAt: Long? get() = messages.filter { it.fromTeam }.maxOfOrNull { it.at }

        /** The first line of their note, else "Voice note 0:08", else "Screenshot". */
        val title: String get() =
            text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?: voiceSeconds?.let { voiceLabel(it) }
                ?: if (screenshot) "Screenshot" else "Feedback"

        fun with(m: Message) = if (m.id.isNotEmpty() && messages.any { it.id == m.id }) this else Conversation(id, number, at, text, marked, screenshot, voiceSeconds, transcript, status, max(last, m.at), messages + m)
    }

    fun voiceLabel(seconds: Double): String {
        val s = seconds.toLong().coerceAtLeast(1L)
        return "Voice note ${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    fun outcome(code: Int): Outcome = when {
        code in 200..299 -> Outcome.SENT
        code == 429 || code >= 500 -> Outcome.RETRY
        code in 400..499 -> Outcome.DROP
        else -> Outcome.RETRY
    }

    /** [voice]: base64 of an .m4a (AAC-LC, mono), or null; [voiceSeconds] goes with it, to one decimal. */
    fun feedbackBody(
        token: String, text: String, screenshot: String?, marked: Boolean, contact: String?, at: Long, device: JSONObject,
        voice: String? = null, voiceSeconds: Double? = null,
    ): JSONObject =
        JSONObject()
            .put("token", token)
            .put("text", text.take(4000))
            .put("screenshot", screenshot ?: JSONObject.NULL)
            .put("marked", marked && screenshot != null)
            .put("contact", contact ?: JSONObject.NULL)
            .put("at", at)
            .put("device", device)
            .put("voice", voice ?: JSONObject.NULL)
            .put("voiceSeconds", if (voice != null && voiceSeconds != null) Math.round(voiceSeconds * 10) / 10.0 else JSONObject.NULL)

    /** An MPEG-4 file (.m4a) starts with its "ftyp" box: size, then the type at bytes 4..8. */
    fun isM4a(b: ByteArray): Boolean =
        b.size > 8 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() && b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()

    fun feedbackId(response: String): String? =
        try { JSONObject(response).let { if (it.isNull("id")) null else it.optString("id").takeIf { s -> s.isNotEmpty() } } } catch (e: org.json.JSONException) { null }

    private fun str(o: JSONObject, k: String): String? = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotEmpty() }

    fun parseReplies(json: String): List<Reply> {
        val arr = JSONObject(json).optJSONArray("replies") ?: return emptyList()
        val out = ArrayList<Reply>()
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i) ?: continue
            val text = str(r, "text") ?: continue
            val at = r.optLong("at", 0L)
            if (at <= 0L) continue
            out.add(Reply(str(r, "id") ?: "", str(r, "feedback"), if (r.isNull("number")) null else r.optInt("number"), text, at, installLink(r), patch(r)))
        }
        return out
    }

    /** The reply's build, when it is for Android or for no platform in particular. */
    private fun build(o: JSONObject): JSONObject? =
        o.optJSONObject("build")?.takeIf { b -> str(b, "platform").let { it == null || it == "android" } }

    /** A test build's link; a build with a patch is a patch, never a link. */
    private fun installLink(o: JSONObject): String? {
        val build = build(o) ?: return null
        if (build.optJSONObject("patch") != null) return null
        return str(build, "link")
    }

    /** A push: a patch for some screens, put in at once ("apply") or after asking ("offer"). */
    class Push(val id: String, val mode: String, val note: String, val at: Long, val patch: Patch)

    /** GET …/pushes: this install's pushes, and the ids of the ones taken back. */
    fun parsePushes(json: String): Pair<List<Push>, Set<String>> {
        val o = JSONObject(json)
        val out = ArrayList<Push>()
        val arr = o.optJSONArray("pushes")
        if (arr != null) for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val id = str(p, "id") ?: continue
            val patch = p.optJSONObject("patch") ?: continue
            val pid = str(patch, "id") ?: continue
            val manifest = str(patch, "manifest") ?: continue
            val screens = ArrayList<String>()
            patch.optJSONArray("screens")?.let { a -> for (j in 0 until a.length()) (a.opt(j) as? String)?.takeIf { it.isNotEmpty() }?.let { screens.add(it) } }
            out.add(Push(id, if (str(p, "mode") == "apply") "apply" else "offer", str(p, "note") ?: "", p.optLong("at", 0L), Patch(pid, screens, manifest)))
        }
        val revoked = HashSet<String>()
        o.optJSONArray("revoked")?.let { a -> for (i in 0 until a.length()) (a.opt(i) as? String)?.let { revoked.add(it) } }
        return out to revoked
    }

    fun patch(o: JSONObject): Patch? {
        val p = build(o)?.optJSONObject("patch") ?: return null
        val id = str(p, "id") ?: return null
        val manifest = str(p, "manifest") ?: return null
        val screens = ArrayList<String>()
        p.optJSONArray("screens")?.let { a -> for (i in 0 until a.length()) (a.opt(i) as? String)?.takeIf { it.isNotEmpty() }?.let { screens.add(it) } }
        return Patch(id, screens, manifest)
    }

    /** An http(s) URL with a host; plain http only when [allowHttp]. */
    fun fetchable(url: String, allowHttp: Boolean): Boolean {
        val u = try { URI(url) } catch (e: URISyntaxException) { return false }
        val scheme = u.scheme?.lowercase(Locale.ROOT)
        return !u.host.isNullOrEmpty() && (scheme == "https" || (allowHttp && scheme == "http"))
    }

    /** The bundles [json] (the patch's manifest, as fetched) lists, each one checked to belong to [patch]. */
    fun patchBundles(json: String, patch: Patch, allowHttp: Boolean): List<PatchBundle> {
        val o = try { JSONObject(json) } catch (e: org.json.JSONException) { throw PatchCheckFailed("manifest is not JSON") }
        if (o.optInt("schemaVersion", 0) != 1) throw PatchCheckFailed("schemaVersion")
        if (str(o, "patch") != patch.id) throw PatchCheckFailed("manifest is for another patch")
        val arr = o.optJSONArray("bundles")
        if (arr == null || arr.length() == 0) throw PatchCheckFailed("no bundles")
        val out = ArrayList<PatchBundle>()
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: throw PatchCheckFailed("bundle $i")
            val id = str(b, "id") ?: throw PatchCheckFailed("bundle $i has no id")
            if (id !in patch.screens) throw PatchCheckFailed("$id is not a screen of the patch")
            if (out.any { it.id == id }) throw PatchCheckFailed("$id twice")
            val sha = str(b, "sha256")?.takeIf { HEX64.matches(it) } ?: throw PatchCheckFailed("$id: sha256")
            val url = str(b, "url")?.takeIf { fetchable(it, allowHttp) } ?: throw PatchCheckFailed("$id: url")
            if (b.optLong("bytes", 0L) > MAX_BUNDLE_BYTES) throw PatchCheckFailed("$id: too large")
            out.add(PatchBundle(id, sha, url))
        }
        return out
    }

    fun sha256Hex(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun checkBundle(entry: PatchBundle, bytes: ByteArray) {
        if (sha256Hex(bytes) != entry.sha256) throw PatchCheckFailed("${entry.id}: SHA-256 does not match")
    }

    fun parseMessage(o: JSONObject): Message? {
        val text = str(o, "text") ?: return null
        val at = o.optLong("at", 0L)
        if (at <= 0L) return null
        return Message(str(o, "id") ?: "", str(o, "from") == "team", text, at, installLink(o), patch(o))
    }

    /** GET /threads: newest activity first. */
    fun parseThreads(json: String): List<Conversation> {
        val arr = JSONObject(json).optJSONArray("threads") ?: return emptyList()
        val out = ArrayList<Conversation>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val id = str(t, "id") ?: continue
            val messages = ArrayList<Message>()
            t.optJSONArray("messages")?.let { ms -> for (j in 0 until ms.length()) ms.optJSONObject(j)?.let { parseMessage(it) }?.let { messages.add(it) } }
            val at = t.optLong("at", 0L)
            out.add(Conversation(
                id = id,
                number = if (t.isNull("number")) null else t.optInt("number"),
                at = at,
                text = str(t, "text") ?: "",
                marked = t.optBoolean("marked", false),
                screenshot = t.optBoolean("screenshot", false),
                voiceSeconds = if (t.isNull("voiceSeconds")) null else t.optDouble("voiceSeconds").takeIf { !it.isNaN() && it > 0.0 },
                transcript = str(t, "transcript"),
                status = str(t, "status") ?: "new",
                last = max(t.optLong("last", at), messages.maxOfOrNull { it.at } ?: 0L),
                messages = messages.sortedBy { it.at },
            ))
        }
        return out.sortedByDescending { it.last }
    }

    /** POST /threads/{id}/messages answers {"message": {...}}. */
    fun parseSent(json: String): Message? =
        try { JSONObject(json).optJSONObject("message")?.let { parseMessage(it) } } catch (e: org.json.JSONException) { null }

    fun messageBody(token: String, text: String): JSONObject = JSONObject().put("token", token).put("text", text.take(2000))

    /** The server's reason for a 400, when it gives one. */
    fun errorText(json: String): String? =
        try { JSONObject(json).let { str(it, "error") ?: str(it, "message") } } catch (e: org.json.JSONException) { null }

    fun isEmulator(fingerprint: String?, hardware: String?, product: String?): Boolean {
        val fp = fingerprint ?: ""
        return fp.startsWith("generic") || fp.contains("emulator") || fp.contains("sdk_gphone") ||
            hardware == "ranchu" || hardware == "goldfish" || (product ?: "").startsWith("sdk_gphone")
    }

    fun installSource(installer: String?): String = when (installer) {
        null, "" -> "sideload"
        "com.android.vending" -> "play"
        else -> installer
    }

    /** Unsent feedback, one JSON body per file, oldest first; kept until sent or refused. */
    class Outbox(private val dir: File, private val limit: Int = 30) {
        fun put(body: String, at: Long): File {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("no outbox dir")
            val name = "$at-${(Math.random() * 1e9).toLong()}"
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(body, Charsets.UTF_8)
            val f = File(dir, "$name.json")
            if (!tmp.renameTo(f)) { tmp.delete(); throw IOException("outbox rename failed") }
            val all = list()
            if (all.size > limit) all.take(all.size - limit).forEach { it.delete() }
            return f
        }

        fun list(): List<File> =
            (dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
                .sortedBy { it.name.substringBefore('-').toLongOrNull() ?: 0L }

        fun read(f: File): String? = try { f.readText(Charsets.UTF_8) } catch (e: IOException) { null }

        fun remove(f: File) { f.delete() }
    }
}
