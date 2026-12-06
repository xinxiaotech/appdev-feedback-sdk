// AppDev feedback for Android: shake to send feedback (a marked-up screenshot and a note) to the
// app's AppDev studio, and see the developer's replies. One file, plain Android Views, no
// dependencies. minSdk 24. Needs <uses-permission android:name="android.permission.INTERNET"/>;
// <uses-permission android:name="android.permission.RECORD_AUDIO"/> as well turns on voice notes.
//
//   AppDevFeedback.start(application, key = "fb_...")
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
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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

    /** Show an optional "Your email or name (optional)" field. */
    @JvmStatic @Volatile var askContact: Boolean = false

    /**
     * Offer a voice note in the feedback screen. It shows only when this is on and the app's
     * manifest also asks for android.permission.RECORD_AUDIO.
     */
    @JvmStatic @Volatile var voiceEnabled: Boolean = true

    /** Open the feedback screen when the phone is shaken. */
    @JvmStatic var shakeEnabled: Boolean = true
        set(value) {
            field = value
            main.post { if (value) resumed()?.let { Shake.register(it) } else Shake.unregister() }
        }

    @Volatile private var app: Application? = null
    @Volatile private var key: String? = null
    @Volatile private var server: String = DEFAULT_SERVER
    private var current: WeakReference<Activity>? = null
    private var isResumed = false
    private var showing = false
    private var replyShowing = false
    private var sheetPaused: (() -> Unit)? = null // the open sheet stops recording and playback when its activity pauses
    private var pollUntil = 0L
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "appdev-feedback").apply { isDaemon = true } }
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
        }
        flushOutbox()
        fetchReplies()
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
            schedulePoll()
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

    /** Longest side at most 2000 px. */
    private fun fit(b: Bitmap): Bitmap {
        val longest = max(b.width, b.height)
        if (longest <= 2000) return b
        val s = 2000f / longest
        val out = Bitmap.createScaledBitmap(b, (b.width * s).roundToInt().coerceAtLeast(1), (b.height * s).roundToInt().coerceAtLeast(1), true)
        if (out !== b) b.recycle()
        return out
    }

    /** Hands one feedback to the background: compress, keep in the outbox, post. */
    private fun submit(activity: Activity, note: String, composite: Bitmap?, marked: Boolean, who: String?, voice: File?, voiceSeconds: Double?) {
        val at = System.currentTimeMillis()
        val device = try { deviceInfo(activity) } catch (e: RuntimeException) { JSONObject().put("platform", "android") }
        val ctx = activity.applicationContext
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
            val body = FeedbackWire.feedbackBody(token(ctx), note, jpeg, marked, who, at, device, audio, voiceSeconds).toString()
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

    // ---- UI: the feedback sheet, the drawing view, the reply dialog. Layout, colours, copy. ----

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

        /** Shows one reply; [done] runs when it is dismissed. Returns false when it could not be shown. */
        fun reply(activity: Activity, reply: FeedbackWire.Reply, sentAt: Long?, done: () -> Unit): Boolean {
            val app = appLabel(activity)
            val from = if (sentAt != null) "To your feedback from ${day(sentAt)}" else "To your feedback"
            val b = AlertDialog.Builder(activity)
                .setTitle("The makers of $app replied")
                .setMessage("$from\n\n${reply.text}")
                .setOnDismissListener { done() }
            val link = reply.installLink
            if (link != null) {
                b.setPositiveButton("Install test build") { _, _ ->
                    try {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
                    } catch (e: ActivityNotFoundException) {
                        Toast.makeText(activity, "No app here can open the test build link.", Toast.LENGTH_LONG).show()
                    }
                }
                b.setNegativeButton("Later", null)
            } else {
                b.setPositiveButton("OK", null)
            }
            return try { b.show(); true } catch (e: RuntimeException) { false }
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

    /** The icons the sheet needs, drawn on a 24-unit grid. */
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
                else -> { paint.style = Paint.Style.FILL; path.addCircle(12f, 12f, 5f, Path.Direction.CW) } // DOT
            }
            canvas.drawPath(path, paint)
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        companion object { const val CLOSE = 0; const val UNDO = 1; const val MIC = 2; const val PLAY = 3; const val PAUSE = 4; const val DOT = 5 }
    }

    private class FeedbackScreen(private val activity: Activity, shot: Bitmap?) {
        private val c = Palette(activity)
        private val app = Ui.appLabel(activity)
        private val dialog = Dialog(
            activity,
            if (c.night) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar,
        )
        private val marks = shot?.let { MarkView(activity, it, c.mark, c.outlineVariant) }
        private val text = EditText(activity)
        private val contact = if (askContact) EditText(activity) else null
        private val sendBg = GradientDrawable()
        private val sendButton = TextView(activity)
        private val tonal = ArrayList<View>()
        private val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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

        private fun pill(view: TextView, bg: GradientDrawable, rippleOn: Int) {
            bg.cornerRadius = dp(20).toFloat()
            view.background = RippleDrawable(ColorStateList.valueOf(withAlpha(rippleOn, 0.12f)), bg, null)
            view.gravity = Gravity.CENTER
            view.minHeight = dp(40)
            view.setPadding(dp(24), 0, dp(24), 0)
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            view.typeface = medium
            view.isAllCaps = false
            view.isClickable = true
            view.isFocusable = true
        }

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
            val with = if (voice != null) "this screen, your voice note and your device details" else "this screen and your device details"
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

        private fun clock(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0)
            return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
        }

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
            head("This phone")
            s.append("Model, Android version, language and region, network, battery, storage\n\n")
            head("The app")
            s.append("Version, installed from, screen, text size, appearance\n\n")
            s.append("When the makers answer, or have a test build with a fix, it shows here in $app the next time you open it.")
            try {
                AlertDialog.Builder(activity).setTitle("What’s sent").setMessage(s).setPositiveButton("OK", null).show()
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

    /** Feedback id -> when it was made, for the last 50 sent: lets a reply say "to your feedback from Tuesday". */
    @Synchronized
    private fun rememberSent(c: Context, id: String, at: Long) {
        val p = prefs(c)
        val map = try { JSONObject(p.getString("sent", "{}") ?: "{}") } catch (e: org.json.JSONException) { JSONObject() }
        map.put(id, at)
        val keys = map.keys().asSequence().toList()
        if (keys.size > 50) keys.sortedBy { map.optLong(it) }.take(keys.size - 50).forEach { map.remove(it) }
        p.edit().putString("sent", map.toString()).apply()
    }

    private fun sentAt(c: Context, id: String?): Long? {
        if (id == null) return null
        val map = try { JSONObject(prefs(c).getString("sent", "{}") ?: "{}") } catch (e: org.json.JSONException) { return null }
        return map.optLong(id, 0L).takeIf { it > 0L }
    }

    private fun showReplies(queue: List<FeedbackWire.Reply>) {
        if (replyShowing || showing) return
        val activity = resumed() ?: return
        val p = prefs(activity)
        val seen = p.getLong("replyAt", 0L)
        val reply = queue.firstOrNull { it.at > seen } ?: return
        val rest = queue.filter { it.at > reply.at }
        val shown = Ui.reply(activity, reply, sentAt(activity, reply.feedback)) {
            replyShowing = false
            if (rest.isNotEmpty()) main.post { showReplies(rest) }
        }
        if (shown) {
            replyShowing = true
            p.edit().putLong("replyAt", reply.at).apply()
        } else {
            Log.w(TAG, "could not show a reply")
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

/** The wire format and the outbox: no Android types, so it runs (and is tested) on a plain JVM. */
internal object FeedbackWire {
    enum class Outcome { SENT, RETRY, DROP }

    class Reply(val id: String, val feedback: String?, val number: Int?, val text: String, val at: Long, val installLink: String?)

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
            val build = r.optJSONObject("build")
            val platform = build?.let { str(it, "platform") }
            val link = build?.let { str(it, "link") }?.takeIf { platform == null || platform == "android" }
            out.add(Reply(str(r, "id") ?: "", str(r, "feedback"), if (r.isNull("number")) null else r.optInt("number"), text, at, link))
        }
        return out
    }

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
