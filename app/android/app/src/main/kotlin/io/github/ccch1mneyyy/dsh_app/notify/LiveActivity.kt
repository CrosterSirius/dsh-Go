package io.github.ccch1mneyyy.dsh_app.notify

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import io.github.ccch1mneyyy.dsh_app.MainActivity
import io.github.ccch1mneyyy.dsh_app.R
import io.github.ccch1mneyyy.dsh_app.phone.PhoneNotificationMarker
import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.pet.PetOverlay
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.a11y.IconPainter
import io.github.ccch1mneyyy.dsh_app.phone.a11y.StatusLines
import io.github.ccch1mneyyy.dsh_app.runtime.DshService
import io.github.ccch1mneyyy.dsh_app.runtime.VendorSettings
import io.github.ccch1mneyyy.dsh_app.theme.ThemeAccent

/**
 * The live activity: one ongoing notification (channel [CHANNEL], id [ID]) while DSH works, waits
 * on the person or drives the phone, asking Android 16 to promote it to a Live Update: the status
 * bar chip, the top of the shade, the lock screen. HyperOS 3.1+, ColorOS 16 and MagicOS 10 draw
 * promoted notifications in their islands; HyperOS's focus template rides along where SystemUI
 * takes it ([XiaomiFocus]). vivo's 原子岛 and Samsung's Now Bar take allowlisted apps only (on
 * OriginOS 6 the extras are stripped from anyone else's notification), so nothing here aims at them.
 *
 * Posted only where it is more than one more ongoing notification: promotion allowed for this app
 * (`canPostPromotedNotifications`, Android 16 QPR1+), or HyperOS taking the focus template.
 * Elsewhere — OriginOS 6's QPR0 framework compiles promotion out — nothing is posted.
 *
 * 空闲时不发（老板 2026-12-05 定的）：没有在跑的、没有等待、不在听、没有完成/失败，就收掉。
 *
 * Content: [LiveContent]. The agent's part comes from Dart ([update]); phone control's is read
 * here ([PhoneControl.liveTask]) whenever it changes ([refresh]): the app's icon, 「微信 · 点「发送」」,
 * 暂停 / 继续 and 停止, and a tap that goes back to the chat (pausing a task on the person's own
 * screen first, as the floating bar's 回到 DSH Go does).
 *
 * 大图标是「悠悠玻璃珠」：状态色的径向渐变、左上高光、细边，宠物或目标 App 图标在中间。
 * 系统胶囊的壳是系统画的，渐变/模糊改不了；能做的是这张图标和自家悬浮玻璃（OverlayLook）。
 *
 * Where the phone's own island shows it ([islandShows]), the floating bar steps aside for it
 * (「用系统灵动岛显示」, ControlOverlay).
 */
object LiveActivity {
    const val CHANNEL = "dsh-live"
    const val ID = 3083

    /** `Notification.EXTRA_REQUEST_PROMOTED_ONGOING` (SDK 36.1). */
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    private const val PREFS = "dsh_live"
    private const val K_ENABLED = "enabled"
    private const val MIN_GAP_MS = 600L
    private const val REFRESH_MS = 4 * 60_000L
    private const val TIMEOUT_MS = 10 * 60_000L

    /** A terminal state's dwell (8 s done, 30 s failed); a listening state's safety cap is 20 s. */
    private const val DONE_MS = 8_000L
    private const val FAILED_MS = 30_000L
    private const val LISTEN_MAX_MS = 20_000L

    /** A listening state stays at least this long, so a quick local command doesn't flash it. */
    private const val MIN_LISTEN_MS = 1_200L

    /** 一段工作和下一段之间留点宽限：连续几次手机操作之间胶囊不要一闪一闪。 */
    private const val GRACE_MS = 20_000L
    private const val PORTRAIT_DP = 64
    private const val ISLAND_TTL_MS = 60_000L

    /** Where SystemUI draws promoted notifications in an island: HyperOS 3.1+, ColorOS 16 (OPPO, OnePlus, realme), MagicOS 10. */
    private val ISLAND_VENDORS = setOf(VendorSettings.XIAOMI, VendorSettings.OPPO, VendorSettings.HONOR)

    private val handler: Handler by lazy { Handler(HandlerThread("dsh-live").apply { start() }.looper) }

    @Volatile private var app: Context? = null
    @Volatile private var agent: LiveContent? = null
    @Volatile private var packId: String? = null

    // Live thread only.
    private var shown: LiveContent? = null
    /** Unknown at start: a post of an earlier process may still be up. */
    private var posted = true
    private var postedAt = 0L
    /** When the current terminal/listening/phone-grace post should come down; 0: no such timer. */
    private var endAt = 0L
    private var phoneTask = 0L
    private var phoneSince = 0L
    private var portraitKey: String? = null
    private var portrait: Bitmap? = null
    private var phoneBead: Bitmap? = null
    private var phoneBeadKey: String? = null

    /** The app DSH works in and its icon as the island shows it (the floating bar found it; [setPhoneIcon]). */
    @Volatile private var phoneIcon: Pair<String, Bitmap>? = null

    /** Whether the phone's own island shows the live activity; null until checked ([islandShows]). */
    @Volatile private var island: Boolean? = null
    @Volatile private var islandAt = 0L
    @Volatile private var islandChecking = false

    /** Told (on the live thread) when [islandShows] changes. */
    @Volatile var islandListener: (() -> Unit)? = null

    private val applyNow = Runnable { apply() }
    private val repost = Runnable {
        shown = null
        apply()
    }

    /**
     * 一轮工作结束（彩光灭 / 会话回合结束）：把可能残留的手机操控状态一并收尾，别让
     * 「DSH 正在操作手机」赖在通知栏。不动用户的 enabled 设置。
     */
    fun finishWork(context: Context) {
        val ctx = attach(context)
        runCatching { PhoneControl.peek()?.endLiveSelection("work-ended") }
        agent = null
        refresh(ctx)
    }

    /**
     * Dart's part: whether the live activity is on ([enabled], kept for phone control while no
     * engine runs), the pet pack the pictures come from, and what the agent is doing (null: nothing).
     */
    fun update(context: Context, enabled: Boolean, packId: String?, agent: LiveContent?) {
        val ctx = attach(context)
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(K_ENABLED, true) != enabled) prefs.edit().putBoolean(K_ENABLED, enabled).apply()
        this.packId = packId?.takeIf { it.isNotEmpty() && it != "none" }
        this.agent = agent
        refresh(ctx)
    }

    /**
     * A brought pet's files changed (imported again, removed): its cached portrait is stale though
     * its id isn't. Drawn again from the files, and a post showing it is redone. Any thread.
     */
    fun forgetPack(context: Context, pack: String) {
        val ctx = attach(context)
        handler.post {
            if (portraitKey?.startsWith("$pack/") != true) return@post
            portraitKey = null
            portrait = null
            // The post carries the old picture; the same content would not be posted again.
            shown = null
            refresh(ctx)
        }
    }

    /** Something it shows changed: post the latest within [MIN_GAP_MS] of the last post. Any thread. */
    fun refresh(context: Context) {
        attach(context)
        handler.removeCallbacks(applyNow)
        val wait = (postedAt + MIN_GAP_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        handler.postDelayed(applyNow, wait)
    }

    /**
     * What the person's phone offers: `supported` (promotion exists here, or HyperOS takes the
     * focus template), `allowed` (and it is on for this app), `settings` (the system page to turn
     * it on opens). A binder call into SystemUI on HyperOS: call off the main thread.
     */
    fun status(context: Context): Map<String, Any?> {
        val ctx = attach(context)
        val canPost = canPromote(ctx)
        val page = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            settingsIntent(ctx).resolveActivity(ctx.packageManager) != null
        val xiaomi = XiaomiFocus.allowed(ctx)
        return mapOf(
            "supported" to (canPost || page || xiaomi),
            "allowed" to (canPost || xiaomi),
            "settings" to page,
            "xiaomiFocus" to xiaomi,
            "sdk" to Build.VERSION.SDK_INT,
        )
    }

    /**
     * The phone's own island shows the live activity now: it is on, and either HyperOS takes the
     * focus template, or the system promotes it on a phone whose SystemUI draws promoted
     * notifications in an island ([ISLAND_VENDORS]). Read from a cache any thread may use; checked
     * again on the live thread when stale, [islandListener] hearing a change.
     */
    fun islandShows(context: Context): Boolean {
        val ctx = attach(context)
        if ((island == null || SystemClock.elapsedRealtime() - islandAt > ISLAND_TTL_MS) && !islandChecking) {
            islandChecking = true
            handler.post { checkIsland(ctx) }
        }
        return island == true
    }

    /**
     * For the settings page: `vendor` (this phone has an island the live activity can use) and
     * `shows` (it does now). A binder call into SystemUI on HyperOS: call off the main thread.
     */
    fun islandSupport(context: Context): Map<String, Any?> {
        val ctx = attach(context)
        return mapOf("vendor" to (islandVendor() || XiaomiFocus.allowed(ctx)), "shows" to checkIsland(ctx))
    }

    private fun islandVendor(): Boolean = VendorSettings.vendorOf(Build.MANUFACTURER, Build.BRAND) in ISLAND_VENDORS

    private fun checkIsland(ctx: Context): Boolean {
        val shows = enabled(ctx) && posts(ctx) && (XiaomiFocus.allowed(ctx) || (islandVendor() && canPromote(ctx)))
        islandAt = SystemClock.elapsedRealtime()
        islandChecking = false
        if (island != shows) {
            island = shows
            islandListener?.invoke()
        }
        return shows
    }

    /**
     * The icon of the app DSH works in ([label]), as the floating bar draws it: a rounded square,
     * for the island. Any thread; drawn once per app.
     */
    fun setPhoneIcon(context: Context, label: String, icon: Drawable) {
        if (phoneIcon?.first == label) return
        val ctx = attach(context)
        val px = portraitPx(ctx)
        val bitmap = runCatching {
            Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { b ->
                IconPainter().draw(Canvas(b), icon.constantState?.newDrawable(ctx.resources)?.mutate() ?: icon, px / 2f, px / 2f, px.toFloat(), 1f)
            }
        }.getOrNull() ?: return
        phoneIcon = label to bitmap
        handler.post {
            phoneBead = null
            phoneBeadKey = null
            refresh(ctx)
        }
    }

    /** The system page with this app's 「实时活动」 switch (Android 16 QPR1+); check it resolves. */
    @SuppressLint("InlinedApi")
    fun settingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    private fun attach(context: Context): Context = context.applicationContext.also { app = it }

    private fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_ENABLED, true)

    private fun canPromote(ctx: Context): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
        runCatching { nm(ctx).canPostPromotedNotifications() }.getOrDefault(false)

    private fun nm(ctx: Context) = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Notifications are allowed and the live channel is above 最低 (a minimum-importance channel is never promoted to the island). */
    private fun posts(ctx: Context): Boolean = runCatching {
        val nm = nm(ctx)
        nm.areNotificationsEnabled() &&
            (nm.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_DEFAULT) > NotificationManager.IMPORTANCE_MIN
    }.getOrDefault(false)

    private fun apply() {
        val ctx = app ?: return
        checkIsland(ctx)
        if (!enabled(ctx)) {
            handler.removeCallbacks(repost)
            handler.removeCallbacks(endNow)
            endAt = 0L
            handler.post(endNow)
            return
        }
        val content = if (canPromote(ctx) || XiaomiFocus.allowed(ctx)) {
            LiveContent.pick(phoneContent(ctx), agent)
        } else {
            null
        }
        val now = SystemClock.elapsedRealtime()

        // 在听至少留 1.2 秒：本地快命令（在听→搞定啦）别一闪而过。
        if (shown?.kind == LiveContent.Kind.LISTENING && content != shown && now - postedAt < MIN_LISTEN_MS) {
            handler.removeCallbacks(applyNow)
            handler.postDelayed(applyNow, MIN_LISTEN_MS - (now - postedAt))
            return
        }

        if (content == null) {
            handler.removeCallbacks(repost)
            val current = shown
            // A finish keeps its 8/30 s even if Dart moves on (the pet's mood returns to idle).
            if (current?.ending == true && now < endAt) return
            // 手机操控是一条条工具调用，中间停顿时先留着，宽限期内没新内容再收掉。
            if (current?.kind == LiveContent.Kind.PHONE && posted) {
                if (now < endAt) return
                endAt = now + GRACE_MS
                handler.removeCallbacks(endNow)
                handler.postDelayed(endNow, GRACE_MS)
                return
            }
            handler.removeCallbacks(endNow)
            endAt = 0L
            handler.post(endNow)
            return
        }
        if (content == shown) return
        handler.removeCallbacks(endNow)
        runCatching { post(ctx, content) }.onFailure { return }
        posted = true
        shown = content
        postedAt = now
        handler.removeCallbacks(repost)
        when {
            content.ending -> {
                val dwell = if (content.kind == LiveContent.Kind.FAILED) FAILED_MS else DONE_MS
                endAt = now + dwell
                handler.postDelayed(endNow, dwell)
            }
            content.kind == LiveContent.Kind.LISTENING -> {
                endAt = now + LISTEN_MAX_MS
                handler.postDelayed(endNow, LISTEN_MAX_MS)
            }
            else -> {
                endAt = 0L
                handler.postDelayed(repost, REFRESH_MS)
            }
        }
    }

    private val endNow: Runnable = object : Runnable {
        override fun run() {
            val ctx = app ?: return
            handler.removeCallbacks(this)
            if (posted) nm(ctx).cancel(ID)
            posted = false
            shown = null
            endAt = 0L
        }
    }

    private fun phoneContent(ctx: Context): LiveContent? {
        val task = PhoneControl.peek()?.liveTask() ?: return null
        if (task.id != phoneTask) {
            phoneTask = task.id
            phoneSince = System.currentTimeMillis()
        }
        val paused = task.paused
        val app = task.app
        val title = if (paused) {
            AppStrings.get(ctx, R.string.phone_paused_title)
        } else {
            app?.let { AppStrings.get(ctx, R.string.phone_running_app, it) }
                ?: AppStrings.get(ctx, R.string.phone_running_live)
        }
        // 「微信 · 点「发送」」: the line without its 「DSH 正在操作 · 」, after the app.
        val step = task.line?.let {
            StatusLines(AppStrings.get(ctx, R.string.phone_waived_status), AppStrings.get(ctx, R.string.phone_acting)).parse(it).text
        }?.takeIf { it.isNotBlank() }
        val text = if (paused) {
            AppStrings.get(ctx, R.string.phone_paused_text)
        } else {
            step ?: AppStrings.get(ctx, R.string.live_phone_step_next)
        }
        return LiveContent(
            kind = LiveContent.Kind.PHONE,
            title = title,
            text = text,
            chip = AppStrings.get(ctx, if (paused) R.string.live_chip_paused else R.string.live_chip_phone),
            publicText = AppStrings.get(ctx, if (paused) R.string.live_public_paused else R.string.live_public_phone),
            sinceMs = if (paused) null else phoneSince,
            packId = packId,
            mood = "working",
            phoneTaskId = task.id,
            phonePaused = paused,
            iconApp = app?.takeIf { it == phoneIcon?.first },
        )
    }

    private fun post(ctx: Context, c: LiveContent) {
        val nm = nm(ctx)
        ensureChannel(ctx, nm)
        val color = stateColor(ctx, c.kind)
        val body = if (c.kind == LiveContent.Kind.DONE && c.sinceMs != null) {
            c.text + " · " + LiveContent.durationText(System.currentTimeMillis() - c.sinceMs)
        } else {
            c.text
        }
        val content = if (body == c.text) c else c.copy(text = body)
        // Phone control shows the app DSH works in; otherwise the pet doing what the activity says.
        val picture = content.iconApp?.let { appLabel ->
            phoneIcon?.takeIf { it.first == appLabel }?.second?.let { raw ->
                val key = "$appLabel/${content.kind.wire}"
                if (key != phoneBeadKey) {
                    phoneBead = glassBead(content.kind, raw, portraitPx(ctx), pixelArt = false)
                    phoneBeadKey = key
                }
                phoneBead
            }
        } ?: content.packId?.let { portraitOf(ctx, it, content.mood, content.kind) }
        val builder = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setColor(color)

            .setContentTitle(PhoneNotificationMarker.label(c.title))
            .setContentText(c.text.ifEmpty { null })

            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(if (content.busy) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(ctx, content, color))
            .setContentIntent(openIntent(ctx, content))
            .setTimeoutAfter(timeoutFor(content.kind))
            .addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) })
        val since = content.sinceMs
        if (since != null && !content.ending) {
            builder.setWhen(since).setShowWhen(true).setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }
        picture?.let(builder::setLargeIcon)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setStyle(
                if (content.busy) {
                    Notification.ProgressStyle()
                        .setProgressSegments(listOf(Notification.ProgressStyle.Segment(1).setColor(color)))
                        .setProgressIndeterminate(true)
                } else {
                    Notification.BigTextStyle().bigText(content.text)
                },
            )
            content.chipWords?.let(builder::setShortCriticalText)
        } else if (content.busy) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setStyle(Notification.BigTextStyle().bigText(content.text))
        }
        if (content.kind == LiveContent.Kind.PHONE && content.phoneTaskId != null) {
            // 暂停 / 继续 first, as on the floating bar; 停止 after it.
            val pause = PendingIntent.getService(
                ctx, ID + 1, DshService.phonePauseIntent(ctx, content.phoneTaskId, !content.phonePaused),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            val pauseLabel = AppStrings.get(ctx, if (c.phonePaused) R.string.live_phone_resume else R.string.live_phone_pause)
            builder.addAction(Notification.Action.Builder(null, PhoneNotificationMarker.label(pauseLabel), pause).build())

            val stop = PendingIntent.getService(
                ctx, ID, DshService.phoneStopIntent(ctx, content.phoneTaskId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(Notification.Action.Builder(null, PhoneNotificationMarker.label(AppStrings.get(ctx, R.string.service_stop_phone)), stop).build())
        }
        val icon = picture?.let(Icon::createWithBitmap) ?: Icon.createWithResource(ctx, R.mipmap.ic_launcher)
        XiaomiFocus.apply(ctx, builder, content, icon)
        nm.notify(ID, builder.build())
    }

    /** The lock screen's version when it hides sensitive content: no title, no line. */
    private fun publicVersion(ctx: Context, c: LiveContent, color: Int): Notification {
        val builder = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_dsh)
            .setColor(color)
            .setContentTitle(PhoneNotificationMarker.label(AppStrings.APP_NAME))
            .setContentText(c.publicText)
            .setOngoing(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) c.chipWords?.let(builder::setShortCriticalText)
        return builder.build()
    }

    private fun openIntent(ctx: Context, c: LiveContent): PendingIntent {
        // Phone control: 回到 DSH Go, pausing a task on the person's own screen first.
        if (c.kind == LiveContent.Kind.PHONE && c.phoneTaskId != null) {
            return PendingIntent.getService(ctx, ID + 2, DshService.phoneBackIntent(ctx, c.phoneTaskId), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val session = c.sessionId
        val host = c.host
        if (session != null && host != null) return ChatNotifier(ctx).sessionIntent(session, host, "live", c.eventId, ID)
        return PendingIntent.getActivity(
            ctx, ID, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** The pet doing what the activity says, in the shade and in HyperOS's island. */
    private fun portraitOf(ctx: Context, pack: String, mood: String, kind: LiveContent.Kind): Bitmap? {
        val key = "$pack/$mood/${kind.wire}"
        if (key == portraitKey) return portrait
        val px = portraitPx(ctx)
        // 在听用歪头听的帧；宠物包没有这帧就退回 idle。
        val pet = PetOverlay.portrait(pack, if (kind == LiveContent.Kind.LISTENING) "listening" else mood, px) ?: return null
        portrait = glassBead(kind, pet, px, pixelArt = true)
        portraitKey = key
        return portrait
    }

    private fun portraitPx(ctx: Context): Int =
        (PORTRAIT_DP * ctx.resources.displayMetrics.density).toInt().coerceIn(96, 256)

    private fun timeoutFor(kind: LiveContent.Kind): Long = when (kind) {
        LiveContent.Kind.LISTENING -> LISTEN_MAX_MS
        LiveContent.Kind.DONE -> DONE_MS
        LiveContent.Kind.FAILED -> FAILED_MS
        else -> TIMEOUT_MS
    }

    /** The notification accent: semantic states keep their own colour; the rest follows the theme. */
    private fun stateColor(ctx: Context, kind: LiveContent.Kind): Int {
        val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (kind) {
            LiveContent.Kind.LISTENING,
            LiveContent.Kind.PHONE -> if (night) 0xFF7EE0D0.toInt() else 0xFF2E9E8F.toInt()
            LiveContent.Kind.WAITING -> if (night) 0xFFF0B44C.toInt() else 0xFFB7791F.toInt()
            LiveContent.Kind.FAILED -> if (night) 0xFFE69089.toInt() else 0xFFA54743.toInt()
            else -> ThemeAccent.notificationColor(ctx)
        }
    }

    /** The bright end of the state's gradient; the dark glass base keeps it readable on light shades. */
    private fun beadColor(kind: LiveContent.Kind): Int = when (kind) {
        LiveContent.Kind.LISTENING,
        LiveContent.Kind.PHONE -> 0xFF7EE0D0.toInt()
        LiveContent.Kind.WAITING -> 0xFFF0B44C.toInt()
        LiveContent.Kind.FAILED -> 0xFFE69089.toInt()
        else -> 0xFF97B1F0.toInt()
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (alpha shl 24) or (color and 0x00FFFFFF)

    /**
     * 悠悠玻璃珠：深色玻璃底、状态色径向渐变、左上高光、细边，宠物或目标 App 图标在中间。
     * The system capsule only lets us paint the large icon; this is where the gradient/通透 lives.
     */
    private fun glassBead(kind: LiveContent.Kind, inner: Bitmap?, px: Int, pixelArt: Boolean): Bitmap {
        val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cx = px / 2f
        val cy = px / 2f
        val radius = px * 0.48f
        val bright = beadColor(kind)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val clip = Path().apply { addCircle(cx, cy, radius, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clip)

        paint.color = 0x420B0D12.toInt()
        canvas.drawCircle(cx, cy, radius, paint)

        paint.shader = RadialGradient(
            cx, cy - radius * 0.08f, radius,
            intArrayOf(withAlpha(bright, 190), withAlpha(bright, 110), withAlpha(bright, 34), 0),
            floatArrayOf(0f, 0.45f, 0.78f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, radius, paint)

        paint.shader = RadialGradient(
            cx - radius * 0.36f, cy - radius * 0.42f, radius * 0.62f,
            intArrayOf(0x66FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null

        if (inner != null) {
            val innerRadius = radius * 0.74f
            val dst = RectF(cx - innerRadius, cy - innerRadius, cx + innerRadius, cy + innerRadius)
            val image = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = !pixelArt }
            canvas.drawBitmap(inner, null, dst, image)
            if (kind == LiveContent.Kind.PHONE) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = px * 0.008f
                paint.color = 0x55FFFFFF
                canvas.drawCircle(cx, cy, innerRadius * 1.04f, paint)
            }
        }
        canvas.restore()

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = px * 0.013f
        paint.color = 0x70FFFFFF
        canvas.drawCircle(cx, cy, radius - paint.strokeWidth / 2f, paint)
        val rect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
        paint.color = 0xB4FFFFFF.toInt()
        canvas.drawArc(rect, 180f, 180f, false, paint)
        paint.color = 0x26FFFFFF
        canvas.drawArc(rect, 0f, 180f, false, paint)
        return out
    }

    private fun ensureChannel(ctx: Context, nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL) != null) return
        // Default importance keeps its status bar icon where nothing promotes it (HyperOS's focus
        // path); it never makes a sound: an update is not news.
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, AppStrings.get(ctx, R.string.live_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = AppStrings.get(ctx, R.string.live_channel_description)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }
}
