package com.akinachan.mipayhce.xposed.wallethush

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.RemoteViews
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.concurrent.Executor

internal class WalletHushController(
    private val module: XposedModule,
    private val settings: WalletHushSettings
) {

    private val config get() = settings.config

    private val sessionLock = Any()
    private val pendingRequests = ArrayDeque<ByteArray>()
    private val previewLock = Any()
    @Volatile
    private var previewReceiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var nfcContext: Context? = null
    @Volatile
    private var biometricRequested = false
    private var presentationActivity: WeakReference<Activity>? = null
    private var doubleClickActivity: WeakReference<Activity>? = null
    private var pulseView: TapPulseView? = null
    private val pulseHiddenViews = ArrayList<Pair<View, Int>>()
    @Volatile
    private var successAnimating = false
    @Volatile
    private var successRestoreNotice = false
    @Volatile
    private var lastPayingSoundAtMs = 0L
    @Volatile
    private var successShownAtMs = 0L
    @Volatile
    private var tapActive = false
    @Volatile
    private var tapSucceeded = false
    @Volatile
    private var blockHceAfterSuccess = false
    @Volatile
    private var pickerClosePending = false
    @Volatile
    private var pickerAlive = false
    @Volatile
    private var lastSuccessAtMs = 0L
    @Volatile
    private var islandTargetAtMs = 0L
    @Volatile
    private var simpleSwipeNotificationSeen = false
    @Volatile
    private var lastCardIconBitmap: Bitmap? = null
    private var tsmClassLoader: ClassLoader? = null
    private val tsmLock = Any()
    @Volatile
    private var tsmReceiverRegistered = false
    @Volatile
    private var tapEndToken = 0
    @Volatile
    private var lastPaidAmount: String? = null
    @Volatile
    private var lastPaidAmountAtMs: Long = 0L
    @Volatile
    private var lastRfOnTriggeredSuccessAt: Long = 0L
    @Volatile
    private var lastTapStartedAtMs: Long = 0L
    @Volatile
    private var pickerInForeground: Boolean = false
    @Volatile
    private var pickerLeftAtMs: Long = 0L
    @Volatile
    private var keyguardUnlockPending: Boolean = false
    @Volatile
    private var pickerUnlockRequested: Boolean = false
    @Volatile
    private var walletStartedLocked: Boolean = false
    @Volatile
    private var walletStartedLockedAtMs: Long = 0L

    private val concealLoopRunnable = object : Runnable {
        override fun run() {
            if (!config.enabled || !config.hideWalletUi) return
            val activity = presentationActivity?.get()
            if (activity == null || activity.isFinishing) return
            concealPresentationContent()
            walletMainHandler.postDelayed(this, CONCEAL_LOOP_INTERVAL_MS)
        }
    }

    private val pickerCloseRunnable = Runnable {
        successAnimating = false
        successShownAtMs = 0L
        mainHandler.removeCallbacks(successEndRunnable)
        stopPulseAnimation("picker closing", restoreNotice = false)
        val activity = doubleClickActivity?.get()
        if (activity == null || activity.isFinishing) {
            pickerClosePending = false
            return@Runnable
        }
        if (!activity.isFinishing) {
            module.log(Log.INFO, TAG, "Closing Mi Wallet picker after tap success (native back animation)")
            try {
                activity.onBackPressed()
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "onBackPressed failed; finishing directly", t)
                try {
                    activity.finish()
                } catch (_: Throwable) {
                }
            }
            mainHandler.postDelayed({
                try {
                    if (!activity.isFinishing) {
                        module.log(Log.INFO, TAG, "Native close did not finish picker; finishing directly")
                        activity.finish()
                    }
                } catch (_: Throwable) {
                }
            }, NATIVE_CLOSE_FALLBACK_MS)
        }
    }

    private val successEndRunnable = Runnable {
        successAnimating = false
        successShownAtMs = 0L
        stopPulseAnimation("success animation finished", restoreNotice = successRestoreNotice)
    }

    private val tapEndActionRunnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        if (successAnimating) {
            module.log(Log.INFO, TAG, "Ignoring TAP_ENDED while success animation is showing")
            return@Runnable
        }
        if (lastSuccessAtMs != 0L && now - lastSuccessAtMs in 0..SUCCESS_END_GUARD_MS) {
            module.log(Log.INFO, TAG, "Ignoring TAP_ENDED shortly after payment (${now - lastSuccessAtMs}ms)")
            return@Runnable
        }
        module.log(Log.INFO, TAG, "Tap ended without payment; stopping tap pulse")
        stopPulseAnimation("tap ended")
    }

    private val noticeGuardRunnable = object : Runnable {
        override fun run() {
            val view = pulseView
            val activity = doubleClickActivity?.get()
            if (view != null && activity != null && !activity.isFinishing) {
                hidePickerNotice(activity)
            }
            if (pulseView != null) {
                mainHandler.postDelayed(this, NOTICE_GUARD_INTERVAL_MS)
            }
        }
    }

    private val walletMainHandler = Handler(Looper.getMainLooper())

    private val hidePresentationRunnable = Runnable {
        if (!config.enabled || !config.hideWalletUi) return@Runnable
        val activity = presentationActivity?.get() ?: return@Runnable
        if (activity.isFinishing || biometricRequested) {
            if (biometricRequested) {
                module.log(Log.INFO, TAG, "Leaving PresentationModeActivity for biometric prompt")
            }
            return@Runnable
        }
        if (keyguardUnlockPending || isDeviceLocked(activity)) {
            keyguardUnlockPending = true
            walletMainHandler.removeCallbacks(keyguardUnlockWatchRunnable)
            walletMainHandler.postDelayed(keyguardUnlockWatchRunnable, KEYGUARD_POLL_MS)
            module.log(Log.INFO, TAG, "Device is locked; waiting for keyguard unlock before finishing Wallet UI")
            return@Runnable
        }
        finishPresentationActivity(activity)
    }

    private val keyguardUnlockWatchRunnable = object : Runnable {
        override fun run() {
            val activity = presentationActivity?.get()
            if (activity == null || activity.isFinishing) {
                keyguardUnlockPending = false
                return
            }
            if (isDeviceLocked(activity)) {
                walletMainHandler.postDelayed(this, KEYGUARD_POLL_MS)
                return
            }
            keyguardUnlockPending = false
            module.log(Log.INFO, TAG, "Device unlocked; concealing Wallet UI and continuing")
            scheduleWalletConcealAndHide()
        }
    }

    private fun isDeviceLocked(context: Context?): Boolean {
        if (context == null) return false
        return try {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceLocked == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isKeyguardShowing(context: Context?): Boolean {
        if (context == null) return false
        return try {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun scheduleWalletConcealAndHide() {
        concealPresentationContent()
        walletMainHandler.removeCallbacks(concealLoopRunnable)
        walletMainHandler.post(concealLoopRunnable)
        walletMainHandler.removeCallbacks(hidePresentationRunnable)
        if (biometricRequested) {
            walletMainHandler.post { concealPresentationContent() }
        } else {
            walletMainHandler.postDelayed(hidePresentationRunnable, HIDE_DELAY_MS)
        }
    }

    private fun requestKeyguardUnlock(activity: Activity) {
        if (!config.enabled || pickerUnlockRequested) return
        if (!isKeyguardShowing(activity)) return
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return
        pickerUnlockRequested = true
        module.log(Log.INFO, TAG, "Picker opened while locked; requesting keyguard unlock for payment")
        try {
            km.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    pickerUnlockRequested = false
                    module.log(Log.INFO, TAG, "Keyguard dismissed; device unlocked for payment")
                }

                override fun onDismissCancelled() {
                    pickerUnlockRequested = false
                    module.log(Log.INFO, TAG, "Keyguard unlock cancelled by user")
                }

                override fun onDismissError() {
                    pickerUnlockRequested = false
                    module.log(Log.WARN, TAG, "Keyguard unlock request failed")
                }
            })
        } catch (t: Throwable) {
            pickerUnlockRequested = false
            module.log(Log.WARN, TAG, "requestDismissKeyguard failed", t)
        }
    }

    private val authFallbackFinishRunnable = Runnable {
        if (!config.enabled || !config.hideWalletUi) return@Runnable
        val activity = presentationActivity?.get() ?: return@Runnable
        if (!activity.isFinishing) {
            module.log(Log.INFO, TAG, "Biometric prompt still open after timeout; finishing PresentationModeActivity")
            finishPresentationActivity(activity)
        }
    }

    private fun finishPresentationActivity(activity: Activity) {
        try {
            activity.overridePendingTransition(0, 0)
            activity.finish()
        } catch (_: Throwable) {
        }
    }

    private fun concealPresentationContent() {
        if (!config.enabled || !config.hideWalletUi) return
        val activity = presentationActivity?.get() ?: return
        if (activity.isFinishing) return
        try {
            val window = activity.window
            val attrs = window.attributes
            if (attrs.alpha == 0f && window.decorView.visibility == View.INVISIBLE) return
            attrs.flags = attrs.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND.inv()
            attrs.dimAmount = 0f
            attrs.alpha = 0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                attrs.blurBehindRadius = 0
            }
            window.attributes = attrs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                window.setBackgroundBlurRadius(0)
            }
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
            window.decorView.visibility = View.INVISIBLE
            module.log(Log.INFO, TAG, "Concealed PresentationModeActivity (window alpha=0)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to conceal PresentationModeActivity", t)
        }
    }

    private val parser = EmvApduParser(
        logger = { message -> module.log(Log.INFO, PARSER_TAG, message) },
        onOutcome = { outcome, amountText ->
            module.log(Log.INFO, PARSER_TAG, "tap outcome=$outcome amount=$amountText")
            tapSucceeded = true
            lastSuccessAtMs = SystemClock.elapsedRealtime()
            mainHandler.post {
                if (!config.enabled) return@post
                playTapFeedback()
                notifyTapSuccess(amountText)
            }
        }
    )

    fun installTsmHooks(classLoader: ClassLoader) {
        tsmClassLoader = classLoader
        hookSwitchCardAutoFinish(classLoader, "l7.l0")
        hookSwitchCardAutoFinish(classLoader, "com.miui.tsmclient.quick.nonenfc.c")
        hookDoubleClickActivity(classLoader)
        hookSwipeNotificationGate(classLoader)
        hookSwipeNotificationDelay(classLoader)
        hookSwipeNotificationText(classLoader)
        hookSwipeNotificationTitle(classLoader)
        hookSwipeNotificationIslandParams(classLoader)
        hookSwipeNotificationVisuals(classLoader)
        module.log(Log.INFO, TAG, "Installed Mi Wallet hooks in $TSM_PACKAGE")
    }

    private fun hookSwipeNotificationGate(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.util.w3")
            val method = cls.declaredMethods.firstOrNull {
                it.name == "v" && it.parameterTypes.size == 2 && it.returnType == Boolean::class.javaPrimitiveType
            }
            if (method == null) {
                module.log(Log.WARN, TAG, "Could not find w3.v for Simple Swipe gate")
                return
            }
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                if (!config.enabled || !config.islandNotification) return@intercept chain.proceed()
                val intent = chain.getArg(1) as? Intent
                val now = SystemClock.elapsedRealtime()
                if (intent?.action == "com.miui.intent.action.DOUBLE_CLICK" &&
                    lastSuccessAtMs != 0L && now - lastSuccessAtMs in 0..GATE_ALLOW_AFTER_SUCCESS_MS
                ) {
                    module.log(Log.INFO, TAG, "Allowing native Simple Swipe RF_ON after payment (w3.v=false)")
                    false
                } else {
                    chain.proceed()
                }
            }
            module.log(Log.INFO, TAG, "Hooked w3.v to allow native swipe notification after payment")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook w3.v", t)
        }
    }

    private fun hookSwipeNotificationDelay(classLoader: ClassLoader) {
        try {
            val nmClass = classLoader.loadClass("android.app.NotificationManager")
            var hooked = 0
            for (method in nmClass.declaredMethods) {
                if (method.name != "notify") continue
                val params = method.parameterTypes
                val tagIndex: Int
                val idIndex: Int
                when {
                    params.size == 2 && params[0] == Int::class.javaPrimitiveType &&
                        params[1].name == "android.app.Notification" -> {
                        tagIndex = -1
                        idIndex = 0
                    }
                    params.size == 3 && params[0] == String::class.java &&
                        params[1] == Int::class.javaPrimitiveType &&
                        params[2].name == "android.app.Notification" -> {
                        tagIndex = 0
                        idIndex = 1
                    }
                    else -> continue
                }
                method.isAccessible = true
                module.hook(method).intercept { chain ->
                    if (!config.enabled) return@intercept chain.proceed()
                    val id = chain.getArg(idIndex) as? Int ?: -1
                    val notification = chain.getArg(idIndex + 1) as? Notification
                    val isSimpleSwipe = id == SIMPLE_SWIPE_NOTIFICATION_ID &&
                        notification != null && isSimpleSwipeNotification(notification)
                    if (isSimpleSwipe && notification != null) {
                        val now = SystemClock.elapsedRealtime()
                        val tapAge = if (lastTapStartedAtMs != 0L) {
                            now - lastTapStartedAtMs
                        } else {
                            Long.MAX_VALUE
                        }
                        val inWalletHushTap = tapAge in 0..NATIVE_SWIPE_SUPPRESS_WINDOW_MS
                        val recentSuccess = isRecentSuccess()
                        if (!recentSuccess && inWalletHushTap) {
                            module.log(Log.INFO, TAG, "Suppressing Mi Wallet Simple Swipe notification (no payment during tap)")
                            return@intercept null
                        }
                        if (!recentSuccess) {
                            // Real Mi Wallet swipe outside a Wallet Hush tap: keep native behavior.
                            return@intercept chain.proceed()
                        }
                        simpleSwipeNotificationSeen = true
                        if (!isIslandReady(now)) {
                            val nm = chain.thisObject
                            val tag = if (tagIndex >= 0) chain.getArg(tagIndex) as? String else null
                            val remaining = islandWaitDelay(now)
                            module.log(Log.INFO, TAG, "Holding Simple Swipe notification ${remaining}ms (waiting for picker to leave)")
                            holdNotificationUntilAnimationDone(nmClass, nm, tag, id, notification)
                            return@intercept null
                        }
                    }
                    chain.proceed()
                }
                hooked++
            }
            module.log(Log.INFO, TAG, "Hooked $hooked NotificationManager.notify method(s) for island timing")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook NotificationManager.notify", t)
        }
    }

    private fun isIslandReady(now: Long): Boolean {
        val target = islandTargetAtMs
        if (target == 0L || now < target) return false
        val successAt = lastSuccessAtMs
        if (successAt != 0L && now - successAt > ISLAND_MAX_PICKER_WAIT_MS) return true
        if (pickerInForeground) return false
        val left = pickerLeftAtMs
        if (left != 0L && now < left + PICKER_SETTLE_MS) return false
        return true
    }

    private fun islandWaitDelay(now: Long): Long {
        val target = islandTargetAtMs
        if (target != 0L && now < target) return (target - now).coerceAtLeast(20L)
        if (pickerInForeground) return 50L
        val left = pickerLeftAtMs
        if (left != 0L) {
            val remaining = left + PICKER_SETTLE_MS - now
            if (remaining > 0L) return remaining.coerceAtLeast(20L)
        }
        return 20L
    }

    private fun holdNotificationUntilAnimationDone(
        nmClass: Class<*>,
        nm: Any?,
        tag: String?,
        id: Int,
        notification: Notification
    ) {
        if (islandTargetAtMs == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (!isIslandReady(now)) {
            mainHandler.postDelayed({
                holdNotificationUntilAnimationDone(nmClass, nm, tag, id, notification)
            }, islandWaitDelay(now))
            return
        }
        try {
            if (tag == null) {
                nmClass.getMethod(
                    "notify",
                    Int::class.javaPrimitiveType,
                    Notification::class.java
                ).invoke(nm, id, notification)
            } else {
                nmClass.getMethod(
                    "notify",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Notification::class.java
                ).invoke(nm, tag, id, notification)
            }
            module.log(Log.INFO, TAG, "Posted Simple Swipe notification after 1650ms mark")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to post held Simple Swipe notification", t)
        }
    }

    private fun buildSimpleSwipeIcon(ctx: Context): Icon {
        val captured = lastCardIconBitmap
        if (captured != null && !captured.isRecycled) {
            return Icon.createWithBitmap(captured)
        }
        var iconRes = ctx.resources.getIdentifier("simple_card_swiping_successed", "drawable", TSM_PACKAGE)
        if (iconRes == 0) iconRes = ctx.resources.getIdentifier("ic_notification", "drawable", TSM_PACKAGE)
        if (iconRes == 0) iconRes = ctx.applicationInfo.icon
        return Icon.createWithResource(ctx, iconRes)
    }

    private fun postSimpleSwipeNotificationDirect(ctx: Context): Boolean {
        if (!config.enabled || !config.islandNotification) return false
        return try {
            val cl = tsmClassLoader ?: return false
            val daemonCls = cl.loadClass("com.miui.tsmclient.service.InternalDaemonService\$a")
            val fFactory = daemonCls.declaredMethods.firstOrNull {
                it.name == "f" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Context::class.java
            }
            val dAid = daemonCls.declaredMethods.firstOrNull {
                it.name == "d" && it.parameterTypes.isEmpty()
            }
            fFactory?.isAccessible = true
            dAid?.isAccessible = true
            val daemon = fFactory?.invoke(null, ctx)
            val aid = dAid?.invoke(daemon) as? String
            val mgrCls = cl.loadClass("com.miui.tsmclient.entity.CardInfoManager")
            val getInstance = mgrCls.declaredMethods.firstOrNull {
                it.name == "getInstance" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Context::class.java
            }
            val getCardInfo = mgrCls.declaredMethods.firstOrNull {
                it.name == "getCardInfo" && it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
            }
            getInstance?.isAccessible = true
            getCardInfo?.isAccessible = true
            val manager = getInstance?.invoke(null, ctx)
            val card = if (aid != null && getCardInfo != null) getCardInfo.invoke(manager, aid) else null
            if (card == null) {
                module.log(Log.WARN, TAG, "Simple Swipe fallback: no card info (aid=$aid)")
                return false
            }
            val l3 = cl.loadClass("com.miui.tsmclient.util.l3")
            val fMethod = l3.declaredMethods.firstOrNull {
                it.name == "f" && it.parameterTypes.size == 4
            }
            if (fMethod == null) return false
            fMethod.isAccessible = true
            val icon = buildSimpleSwipeIcon(ctx)
            module.log(Log.INFO, TAG, "Native notification missing at 1650ms; posting via l3.f fallback (aid=$aid)")
            fMethod.invoke(null, ctx, card, null, icon)
            true
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Simple Swipe fallback failed", t)
            false
        }
    }

    private fun isSimpleSwipeNotification(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        return extras.containsKey("miui.focus.param.custom") ||
            extras.containsKey("miui.focus.actions") ||
            extras.containsKey("miui.focus.pics")
    }

    private fun isRecentSuccess(): Boolean {
        if (!config.enabled || !config.islandNotification) return false
        val successAt = lastSuccessAtMs
        return successAt != 0L && SystemClock.elapsedRealtime() - successAt in 0..NATIVE_NOTIFICATION_WINDOW_MS
    }

    private fun scheduleIslandAfterSuccess(context: Context, successAt: Long) {
        if (!config.enabled || !config.islandNotification) {
            islandTargetAtMs = 0L
            return
        }
        val target = successAt + ISLAND_DELAY_AFTER_SUCCESS_MS
        islandTargetAtMs = target
        val remaining = (target - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        mainHandler.postDelayed({
            postSimpleSwipeWhenReady(context)
        }, remaining + 20L)
    }

    private fun postSimpleSwipeWhenReady(context: Context) {
        if (!config.enabled || !config.islandNotification || islandTargetAtMs == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (!isIslandReady(now)) {
            mainHandler.postDelayed({ postSimpleSwipeWhenReady(context) }, islandWaitDelay(now))
            return
        }
        if (!simpleSwipeNotificationSeen) {
            postSimpleSwipeNotificationDirect(context)
        } else {
            module.log(Log.INFO, TAG, "Native Simple Swipe notification already present; fallback skipped")
        }
    }

    private fun triggerNativeRfOnForSuccess(context: Context, successAt: Long) {
        if (!config.enabled || !config.islandNotification) return
        if (successAt == 0L || lastRfOnTriggeredSuccessAt == successAt) return
        lastRfOnTriggeredSuccessAt = successAt
        try {
            val intent = Intent(RF_ON_ACTION).setPackage(TSM_PACKAGE).putExtra("event_source", "key_rf_on")
            context.startService(intent)
            module.log(Log.INFO, TAG, "Triggered native RF_ON after picker closed for Simple Swipe notification")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to trigger native RF_ON", t)
        }
    }

    private fun hookSwipeNotificationVisuals(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.util.l3")
            val method = cls.declaredMethods.firstOrNull {
                it.name == "d" && it.parameterTypes.size == 4 && it.returnType == RemoteViews::class.java
            }
            if (method == null) {
                module.log(Log.WARN, TAG, "Could not find l3.d for Simple Swipe icon fix")
                return
            }
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val rv = chain.proceed() as? RemoteViews ?: return@intercept null
                if (isRecentSuccess()) {
                    try {
                        val ctx = chain.getArg(0) as? Context
                        if (ctx != null) {
                            val leftId = ctx.resources.getIdentifier("iv_left_icon", "id", TSM_PACKAGE)
                            val bitmap = lastCardIconBitmap
                            if (leftId != 0 && bitmap != null && !bitmap.isRecycled) {
                                rv.setImageViewIcon(leftId, Icon.createWithBitmap(bitmap))
                            }
                            val rightId = ctx.resources.getIdentifier("iv_right_icon", "id", TSM_PACKAGE)
                            val btnRightId = ctx.resources.getIdentifier("btn_right", "id", TSM_PACKAGE)
                            val successRes = ctx.resources.getIdentifier(
                                "simple_card_swiping_successed",
                                "drawable",
                                TSM_PACKAGE
                            )
                            if (rightId != 0 && successRes != 0) {
                                rv.setViewVisibility(btnRightId, View.GONE)
                                rv.setViewVisibility(rightId, View.VISIBLE)
                                rv.setImageViewIcon(rightId, Icon.createWithResource(ctx, successRes))
                            }
                        }
                    } catch (t: Throwable) {
                        module.log(Log.WARN, TAG, "Failed to fix Simple Swipe success icon", t)
                    }
                }
                rv
            }
            module.log(Log.INFO, TAG, "Hooked l3.d to force the success icon during payment")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook l3.d", t)
        }
    }

    private fun hookSwipeNotificationIslandParams(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.util.l3")
            val method = cls.declaredMethods.firstOrNull {
                it.name == "h" && it.parameterTypes.size == 3 && it.returnType == String::class.java
            }
            if (method == null) {
                module.log(Log.WARN, TAG, "Could not find l3.h for island params")
                return
            }
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val original = chain.proceed() as? String
                if (!original.isNullOrBlank() && isRecentSuccess()) {
                    try {
                        val json = JSONObject(original)
                        val island = json.optJSONObject("param_island") ?: JSONObject()
                        island.put("islandProperty", 2)
                        island.put("expandedTime", 2)
                        island.put("islandTimeout", 2)
                        json.put("param_island", island)
                        json.put("islandFirstFloat", true)
                        val modified = json.toString()
                        module.log(Log.INFO, TAG, "Island params: always-expanded, 2s timeout ($modified)")
                        return@intercept modified
                    } catch (t: Throwable) {
                        module.log(Log.WARN, TAG, "Failed to adjust island params", t)
                    }
                }
                original
            }
            module.log(Log.INFO, TAG, "Hooked l3.h to force expanded 2s island")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook l3.h", t)
        }
    }

    private fun hookSwipeNotificationTitle(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.util.l3")
            val method = cls.declaredMethods.firstOrNull {
                it.name == "m" && it.parameterTypes.size == 3 && it.returnType == String::class.java
            }
            if (method == null) {
                module.log(Log.WARN, TAG, "Could not find l3.m for Simple Swipe title fix")
                return
            }
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val original = chain.proceed() as? String
                if (isRecentSuccess()) {
                    val ctx = chain.getArg(0) as? Context
                    val resId = ctx?.resources?.getIdentifier(
                        "simple_card_swiping_status_success",
                        "string",
                        TSM_PACKAGE
                    ) ?: 0
                    if (ctx != null && resId != 0) {
                        val successTitle = ctx.getString(resId)
                        module.log(Log.INFO, TAG, "Overriding Simple Swipe title '$original' -> '$successTitle'")
                        return@intercept successTitle
                    }
                }
                original
            }
            module.log(Log.INFO, TAG, "Hooked l3.m to show the success title during payment")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook l3.m", t)
        }
    }

    private fun hookSwipeNotificationText(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.util.l3")
            val method = cls.declaredMethods.firstOrNull {
                it.name == "l" && it.parameterTypes.size == 3 && it.returnType == String::class.java
            }
            if (method == null) {
                module.log(Log.WARN, TAG, "Could not find l3.l for amount injection")
                return
            }
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val original = chain.proceed() as? String
                val amount = lastPaidAmount
                val ageMs = SystemClock.elapsedRealtime() - lastPaidAmountAtMs
                if (!amount.isNullOrBlank() && ageMs in 0..AMOUNT_INJECTION_WINDOW_MS && isRecentSuccess()) {
                    val paid = "Paid $amount"
                    module.log(Log.INFO, TAG, "Subtitle for Mi Wallet swipe notification: $paid (was '$original')")
                    paid
                } else {
                    original
                }
            }
            module.log(Log.INFO, TAG, "Hooked l3.l to inject paid amount into swipe notification")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook l3.l", t)
        }
    }

    private fun hookSwitchCardAutoFinish(classLoader: ClassLoader, className: String) {
        try {
            val cls = classLoader.loadClass(className)
            val method = cls.declaredMethods.firstOrNull {
                it.name == "j3" && it.parameterTypes.size == 2 && it.parameterTypes[0] == Message::class.java
            } ?: return
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                if (!config.enabled) return@intercept chain.proceed()
                val msg = chain.getArg(0) as? Message
                if (msg != null && msg.what == 2) {
                    module.log(Log.INFO, TAG, "$className.j3(no-resume-event) suppressed; keeping Mi Wallet picker open")
                    return@intercept null
                }
                chain.proceed()
            }
            module.log(Log.INFO, TAG, "Hooked $className.j3 to suppress auto-finish")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook $className.j3", t)
        }
    }

    private fun hookDoubleClickActivity(classLoader: ClassLoader) {
        try {
            val cls = classLoader.loadClass("com.miui.tsmclient.ui.quick.DoubleClickActivity")
            var hooked = 0
            for (method in cls.declaredMethods) {
                if (method.name != "onCreate" && method.name != "onResume" && method.name != "onNewIntent" && method.name != "onPause" && method.name != "onDestroy") continue
                method.isAccessible = true
                module.hook(method).intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        when (method.name) {
                            "onCreate" -> {
                                pickerInForeground = false
                                pickerLeftAtMs = 0L
                                pickerUnlockRequested = false
                                pickerClosePending = false
                                mainHandler.removeCallbacks(pickerCloseRunnable)
                                mainHandler.removeCallbacks(successEndRunnable)
                                successAnimating = false
                                successShownAtMs = 0L
                                stopPulseAnimation("picker created")
                                doubleClickActivity = WeakReference(activity)
                                registerTsmReceiver(activity.applicationContext)
                                notifyPickerState(true, activity)
                            }
                            "onResume" -> {
                                pickerInForeground = true
                                pickerLeftAtMs = 0L
                                if (pickerClosePending) {
                                    module.log(Log.INFO, TAG, "Picker resumed while close is pending; keeping scheduled close")
                                } else {
                                    mainHandler.removeCallbacks(pickerCloseRunnable)
                                }
                                doubleClickActivity = WeakReference(activity)
                                registerTsmReceiver(activity.applicationContext)
                                notifyPickerState(true, activity)
                                mainHandler.post {
                                    requestKeyguardUnlock(activity)
                                    if (!config.enabled || !config.tapAnimation) return@post
                                    pulseView?.let { view ->
                                        hidePickerNotice(activity)
                                        attachCardView(activity, view, 0)
                                    }
                                }
                            }
                            "onNewIntent" -> {
                                doubleClickActivity = WeakReference(activity)
                                module.log(Log.INFO, TAG, "Picker onNewIntent; re-hiding notice and reattaching card")
                                mainHandler.post {
                                    requestKeyguardUnlock(activity)
                                    if (!config.enabled || !config.tapAnimation) return@post
                                    pulseView?.let { view ->
                                        hidePickerNotice(activity)
                                        attachCardView(activity, view, 0)
                                    }
                                }
                            }
                            "onPause" -> {
                                pickerInForeground = false
                                pickerLeftAtMs = SystemClock.elapsedRealtime()
                                module.log(Log.INFO, TAG, "Picker paused; island will wait for foreground settle")
                            }
                            "onDestroy" -> {
                                pickerInForeground = false
                                pickerLeftAtMs = SystemClock.elapsedRealtime()
                                pickerUnlockRequested = false
                                if (doubleClickActivity?.get() === activity) {
                                    doubleClickActivity = null
                                }
                                pickerClosePending = false
                                mainHandler.removeCallbacks(pickerCloseRunnable)
                                mainHandler.removeCallbacks(successEndRunnable)
                                successAnimating = false
                                successShownAtMs = 0L
                                stopPulseAnimation("picker destroyed", restoreNotice = false)
                                notifyPickerState(false, activity)
                            }
                        }
                    }
                    chain.proceed()
                }
                hooked++
            }
            module.log(Log.INFO, TAG, "Hooked $hooked DoubleClickActivity lifecycle method(s)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook DoubleClickActivity", t)
        }
    }

    private fun notifyPickerState(alive: Boolean, activity: Activity) {
        try {
            val intent = Intent(ACTION_PICKER_STATE)
                .setPackage(NFC_PACKAGE)
                .putExtra("alive", alive)
            activity.applicationContext.sendBroadcast(intent)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send picker state", t)
        }
    }

    private fun attachCardView(activity: Activity, view: TapPulseView, attempt: Int) {
        try {
            if (pulseView !== view) return
            val cardId = activity.resources.getIdentifier("card_view_container", "id", TSM_PACKAGE)
            val cardView = if (cardId != 0) activity.findViewById<View>(cardId) else null
            if (cardView != null) {
                view.setCardView(cardView)
                module.log(Log.INFO, TAG, "Attached overlay to Mi Wallet card view")
            } else if (attempt < 30 && !activity.isFinishing) {
                mainHandler.postDelayed({ attachCardView(activity, view, attempt + 1) }, 80L)
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to attach overlay to card view", t)
        }
    }

    private fun showSuccessAnimation(amount: String?, restoreNoticeAfter: Boolean, attempt: Int = 0) {
        successAnimating = true
        successRestoreNotice = restoreNoticeAfter
        mainHandler.post {
            val view = pulseView
            val viewUsable = view != null && view.parent != null && view.isAttachedToWindow
            if (!viewUsable) {
                if (view != null && pulseView === view) {
                    pulseView = null
                }
                val activity = doubleClickActivity?.get()
                if (attempt == 0 && activity != null && !activity.isFinishing) {
                    module.log(
                        Log.INFO,
                        TAG,
                        "Success overlay missing (view=${view != null}, attached=${view?.isAttachedToWindow == true}); creating it for success animation"
                    )
                    startPulseAnimation("success fallback")
                    mainHandler.postDelayed(
                        { showSuccessAnimation(amount, restoreNoticeAfter, 1) },
                        80L
                    )
                    return@post
                }
                successAnimating = false
                module.log(
                    Log.INFO,
                    TAG,
                    "Success animation skipped: no overlay active (activity=${activity != null}, finishing=${activity?.isFinishing ?: true}, pickerAlive=$pickerAlive)"
                )
                return@post
            }
            val liveView = view!!
            try {
                mainHandler.removeCallbacks(successEndRunnable)
                liveView.showSuccess(amount)
                lastCardIconBitmap = liveView.captureCardIcon()
                successShownAtMs = SystemClock.elapsedRealtime()
                module.log(Log.INFO, TAG, "Showing success animation (amount=$amount)")
                mainHandler.postDelayed(successEndRunnable, SUCCESS_ANIMATION_MS)
            } catch (t: Throwable) {
                successAnimating = false
                module.log(Log.WARN, TAG, "Failed to show success animation", t)
            }
        }
    }

    private fun startPulseAnimation(reason: String) {
        mainHandler.post {
            try {
                val activity = doubleClickActivity?.get()
                if (activity == null || activity.isFinishing) {
                    module.log(Log.INFO, TAG, "Tap pulse skipped ($reason): no Mi Wallet picker active")
                    return@post
                }
                val existing = pulseView
                if (existing != null && existing.parent != null) {
                    existing.start()
                    return@post
                }
                val decor = activity.window?.decorView as? ViewGroup ?: return@post
                val view = TapPulseView(activity)
                decor.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                pulseView = view
                attachCardView(activity, view, 0)
                val radiusId = activity.resources.getIdentifier("common_radius", "dimen", TSM_PACKAGE)
                if (radiusId != 0) {
                    view.setCardCornerRadius(activity.resources.getDimension(radiusId))
                }
                view.start()
                hidePickerNotice(activity)
                mainHandler.removeCallbacks(noticeGuardRunnable)
                mainHandler.postDelayed(noticeGuardRunnable, NOTICE_GUARD_INTERVAL_MS)
                module.log(Log.INFO, TAG, "Started tap pulse animation ($reason)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Failed to start tap pulse animation", t)
            }
        }
    }

    private fun hidePickerNotice(activity: Activity) {
        try {
            val res = activity.resources
            var changed = false
            for (name in listOf("notice_text", "notice_icon", "wave_cirle")) {
                val id = res.getIdentifier(name, "id", TSM_PACKAGE)
                if (id == 0) continue
                val v = activity.findViewById<View>(id) ?: continue
                if (pulseHiddenViews.none { it.first === v }) {
                    pulseHiddenViews.add(v to v.visibility)
                    changed = true
                }
                if (v.visibility != View.INVISIBLE) {
                    v.visibility = View.INVISIBLE
                    changed = true
                }
            }
            if (changed) {
                module.log(Log.INFO, TAG, "Hid Mi Wallet picker notice views (${pulseHiddenViews.size})")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hide Mi Wallet picker notice views", t)
        }
    }

    private fun restorePickerNotice() {
        if (pulseHiddenViews.isEmpty()) return
        try {
            for ((v, originalVisibility) in pulseHiddenViews) {
                if (v.visibility == View.INVISIBLE) {
                    v.visibility = originalVisibility
                }
            }
            module.log(Log.INFO, TAG, "Restored Mi Wallet picker notice views")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to restore Mi Wallet picker notice views", t)
        }
        pulseHiddenViews.clear()
    }

    private fun stopPulseAnimation(reason: String, restoreNotice: Boolean = true) {
        mainHandler.post {
            mainHandler.removeCallbacks(noticeGuardRunnable)
            val view = pulseView
            pulseView = null
            if (view != null) {
                try {
                    view.stop()
                    (view.parent as? ViewGroup)?.removeView(view)
                    module.log(Log.INFO, TAG, "Stopped tap pulse animation ($reason)")
                } catch (t: Throwable) {
                    module.log(Log.WARN, TAG, "Failed to stop tap pulse animation", t)
                }
            }
            if (restoreNotice) {
                restorePickerNotice()
            } else {
                pulseHiddenViews.clear()
                module.log(Log.INFO, TAG, "Leaving Mi Wallet picker notice hidden ($reason)")
            }
        }
    }

    private fun registerTsmReceiver(context: Context) {
        synchronized(tsmLock) {
            if (tsmReceiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(ACTION_TAP_SUCCESS)
                addAction(ACTION_TAP_STARTED)
                addAction(ACTION_TAP_ENDED)
                addAction(ACTION_PREVIEW_ANIM)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val i = intent ?: return
                    val action = i.action ?: return
                    when (action) {
                        ACTION_TAP_STARTED -> {
                            val tapNow = SystemClock.elapsedRealtime()
                            lastTapStartedAtMs = tapNow
                            // A new tap invalidates the previous payment's success window so Mi Wallet
                            // cannot surface a stale “Swiped successfully” notification on pull-away.
                            val prevSuccess = lastSuccessAtMs
                            if (prevSuccess == 0L || tapNow - prevSuccess > SUCCESS_TAIL_MS) {
                                lastSuccessAtMs = 0L
                                islandTargetAtMs = 0L
                                simpleSwipeNotificationSeen = false
                                lastPaidAmount = null
                                lastPaidAmountAtMs = 0L
                            }
                            mainHandler.removeCallbacks(tapEndActionRunnable)
                            if (!config.enabled || !config.tapAnimation) return
                            if (successAnimating) {
                                module.log(Log.INFO, TAG, "Ignoring TAP_STARTED while success animation is showing")
                                return
                            }
                            mainHandler.removeCallbacks(successEndRunnable)
                            module.log(Log.INFO, TAG, "TAP_STARTED received; showing tap pulse animation")
                            startPulseAnimation("tap started")
                            return
                        }
                        ACTION_TAP_ENDED -> {
                            mainHandler.removeCallbacks(tapEndActionRunnable)
                            mainHandler.postDelayed(tapEndActionRunnable, TAP_END_DEBOUNCE_MS)
                            return
                        }
                        ACTION_PREVIEW_ANIM -> {
                            val state = i.getStringExtra("state")
                            when (state) {
                                "stop" -> {
                                    successAnimating = false
                                    successShownAtMs = 0L
                                    mainHandler.removeCallbacks(successEndRunnable)
                                    stopPulseAnimation("preview stop")
                                }
                                "success" -> {
                                    startPulseAnimation("preview success")
                                    val amount = i.getStringExtra(EXTRA_AMOUNT) ?: "0.01 EUR (€)"
                                    val previewCtx = ctx?.applicationContext
                                    mainHandler.postDelayed({
                                        try {
                                            previewCtx?.sendBroadcast(
                                                Intent(ACTION_PREVIEW_SOUND)
                                                    .setPackage(NFC_PACKAGE)
                                                    .putExtra("sound", "synth:landed")
                                            )
                                        } catch (_: Throwable) {
                                        }
                                        showSuccessAnimation(amount, restoreNoticeAfter = true)
                                    }, 60L)
                                }
                                else -> startPulseAnimation("preview")
                            }
                            return
                        }
                        ACTION_TAP_SUCCESS -> Unit
                        else -> return
                    }
                    if (!config.enabled) return
                    val amount = i.getStringExtra(EXTRA_AMOUNT)
                    val successNow = SystemClock.elapsedRealtime()
                    mainHandler.removeCallbacks(tapEndActionRunnable)
                    simpleSwipeNotificationSeen = false
                    lastSuccessAtMs = successNow
                    if (!amount.isNullOrBlank()) {
                        lastPaidAmount = amount
                        lastPaidAmountAtMs = successNow
                        module.log(Log.INFO, TAG, "Stored paid amount for Mi Wallet notification: $amount")
                    }
                    val appContext = (ctx ?: return).applicationContext
                    scheduleIslandAfterSuccess(appContext, successNow)
                    mainHandler.postDelayed({
                        triggerNativeRfOnForSuccess(appContext, successNow)
                    }, NATIVE_RF_ON_DELAY_MS)
                    if (config.tapAnimation) {
                        showSuccessAnimation(amount, restoreNoticeAfter = false)
                    } else {
                        successAnimating = false
                        successShownAtMs = 0L
                        stopPulseAnimation("tap success (animation disabled)", restoreNotice = false)
                    }
                    val activity = doubleClickActivity?.get()
                    if (activity != null && !activity.isFinishing) {
                        module.log(Log.INFO, TAG, "TAP_SUCCESS received; closing Mi Wallet picker in ${PICKER_CLOSE_DELAY_MS}ms")
                        mainHandler.removeCallbacks(pickerCloseRunnable)
                        pickerClosePending = true
                        mainHandler.postDelayed(pickerCloseRunnable, PICKER_CLOSE_DELAY_MS)
                    } else {
                        pickerClosePending = false
                        module.log(Log.INFO, TAG, "TAP_SUCCESS received but no Mi Wallet picker active")
                    }
                }
            }
            try {
                val appContext = context.applicationContext
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appContext.registerReceiver(receiver, filter)
                }
                tsmReceiverRegistered = true
                module.log(Log.INFO, TAG, "Registered TSM event receivers in $TSM_PACKAGE")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Failed to register TAP_SUCCESS receiver", t)
            }
        }
    }

    private fun openMiWalletPicker(reason: String) {
        val ctx = nfcContext ?: return
        if (pickerAlive) {
            module.log(Log.INFO, TAG, "Mi Wallet picker already open; skipping launch ($reason)")
            return
        }
        try {
            val intent = Intent("com.miui.intent.action.DOUBLE_CLICK").apply {
                setClassName(TSM_PACKAGE, "com.miui.tsmclient.ui.quick.DoubleClickActivity")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(intent)
            module.log(Log.INFO, TAG, "Opening Mi Wallet picker ($reason)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to open Mi Wallet picker", t)
        }
    }

    private fun notifyTapStarted() {
        val ctx = nfcContext ?: return
        try {
            ctx.sendBroadcast(Intent(ACTION_TAP_STARTED).setPackage(TSM_PACKAGE))
            module.log(Log.INFO, TAG, "Sent TAP_STARTED to $TSM_PACKAGE")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_STARTED", t)
        }
    }

    private fun notifyTapEnded() {
        val ctx = nfcContext ?: return
        try {
            ctx.sendBroadcast(Intent(ACTION_TAP_ENDED).setPackage(TSM_PACKAGE))
            module.log(Log.INFO, TAG, "Sent TAP_ENDED to $TSM_PACKAGE")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_ENDED", t)
        }
    }

    private fun notifyTapSuccess(amountText: String?) {
        val ctx = nfcContext ?: return
        try {
            val intent = Intent(ACTION_TAP_SUCCESS).setPackage(TSM_PACKAGE)
            if (!amountText.isNullOrBlank()) {
                intent.putExtra(EXTRA_AMOUNT, amountText)
            }
            ctx.sendBroadcast(intent)
            module.log(Log.INFO, TAG, "Sent TAP_SUCCESS to $TSM_PACKAGE (amount=$amountText)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_SUCCESS", t)
        }
    }


    fun installWalletHooks(classLoader: ClassLoader) {
        val activityClass = try {
            classLoader.loadClass(PRESENTATION_MODE_CLASS)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Could not load $PRESENTATION_MODE_CLASS", t)
            return
        }

        var hooked = 0
        for (method in activityClass.declaredMethods) {
            val shouldHook = (method.name == "onCreate" && method.parameterTypes.size == 1) ||
                (method.name == "onStart" && method.parameterTypes.isEmpty()) ||
                (method.name == "onResume" && method.parameterTypes.isEmpty()) ||
                (method.name == "onPostResume" && method.parameterTypes.isEmpty()) ||
                (method.name == "onNewIntent" && method.parameterTypes.size == 1)
            if (!shouldHook) continue
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val activity = chain.thisObject as? Activity
                val result = chain.proceed()
                if (!config.enabled || !config.hideWalletUi) return@intercept result
                if (activity != null && !activity.isFinishing) {
                    presentationActivity = WeakReference(activity)
                    if (method.name == "onCreate") {
                        biometricRequested = false
                        walletMainHandler.removeCallbacks(authFallbackFinishRunnable)
                    }
                    if (isDeviceLocked(activity)) {
                        keyguardUnlockPending = true
                        if (method.name == "onCreate") {
                            walletStartedLocked = true
                            walletStartedLockedAtMs = SystemClock.elapsedRealtime()
                        }
                        walletMainHandler.removeCallbacks(concealLoopRunnable)
                        walletMainHandler.removeCallbacks(hidePresentationRunnable)
                        walletMainHandler.removeCallbacks(keyguardUnlockWatchRunnable)
                        walletMainHandler.postDelayed(keyguardUnlockWatchRunnable, KEYGUARD_POLL_MS)
                        module.log(Log.INFO, TAG, "Wallet activity started while locked; waiting for keyguard unlock")
                    } else {
                        keyguardUnlockPending = false
                        if (method.name == "onCreate") {
                            walletStartedLocked = false
                        }
                        walletMainHandler.removeCallbacks(keyguardUnlockWatchRunnable)
                        scheduleWalletConcealAndHide()
                    }
                }
                result
            }
            hooked++
            module.log(Log.INFO, TAG, "Hooked ${method.name}(${method.parameterTypes.joinToString { it.simpleName }})")
        }

        var authHooks = 0
        authHooks += hookAuthenticate(
            classLoader,
            "android.hardware.biometrics.BiometricPrompt"
        )
        authHooks += hookAuthenticate(
            classLoader,
            "android.hardware.fingerprint.FingerprintManager"
        )

        installWalletAudioMute(classLoader)

        if (hooked == 0) {
            module.log(Log.WARN, TAG, "No lifecycle methods found on $PRESENTATION_MODE_CLASS")
        } else {
            module.log(Log.INFO, TAG, "Wallet Hush active: $hooked hook(s), $authHooks auth hook(s) installed")
        }
    }

    private fun installWalletAudioMute(classLoader: ClassLoader) {
        try {
            val audioTrackClass = classLoader.loadClass("android.media.AudioTrack")
            var hookedAudio = 0
            for (name in listOf("play", "start")) {
                val method = audioTrackClass.declaredMethods.firstOrNull {
                    it.name == name && it.parameterTypes.isEmpty()
                } ?: continue
                method.isAccessible = true
                module.hook(method).intercept { chain ->
                    if (!config.enabled || !config.muteWalletAudio) return@intercept chain.proceed()
                    module.log(Log.INFO, TAG, "Muted Wallet AudioTrack.$name")
                    null
                }
                hookedAudio++
            }
            if (hookedAudio > 0) {
                module.log(Log.INFO, TAG, "Hooked $hookedAudio AudioTrack method(s) to mute Wallet audio")
            } else {
                module.log(Log.WARN, TAG, "No AudioTrack play/start method found to mute")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook AudioTrack", t)
        }
        try {
            val mediaPlayerClass = classLoader.loadClass("android.media.MediaPlayer")
            val method = mediaPlayerClass.getDeclaredMethod("start")
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                if (!config.enabled || !config.muteWalletAudio) return@intercept chain.proceed()
                module.log(Log.INFO, TAG, "Muted Wallet MediaPlayer.start")
                null
            }
            module.log(Log.INFO, TAG, "Hooked MediaPlayer.start to mute Wallet audio")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook MediaPlayer.start", t)
        }
        try {
            val soundPoolClass = classLoader.loadClass("android.media.SoundPool")
            var hookedSoundPool = 0
            for (method in soundPoolClass.declaredMethods) {
                if (method.name != "play") continue
                method.isAccessible = true
                module.hook(method).intercept { chain ->
                    if (!config.enabled || !config.muteWalletAudio) return@intercept chain.proceed()
                    module.log(Log.INFO, TAG, "Muted Wallet SoundPool.play")
                    if (method.returnType == Int::class.javaPrimitiveType) 0 else null
                }
                hookedSoundPool++
            }
            if (hookedSoundPool > 0) {
                module.log(Log.INFO, TAG, "Hooked $hookedSoundPool SoundPool.play method(s) to mute Wallet audio")
            } else {
                module.log(Log.WARN, TAG, "No SoundPool.play method found to mute")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook SoundPool.play", t)
        }
    }

    private fun buildBiometricAuthenticationResult(): BiometricPrompt.AuthenticationResult? {
        return try {
            val resultClass = Class.forName("android.hardware.biometrics.BiometricPrompt\$AuthenticationResult")
            val ctor = resultClass.getDeclaredConstructor(
                BiometricPrompt.CryptoObject::class.java,
                Int::class.javaPrimitiveType
            )
            ctor.isAccessible = true
            ctor.newInstance(null, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
                as? BiometricPrompt.AuthenticationResult
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to synthesize biometric result", t)
            null
        }
    }

    private fun hookAuthenticate(classLoader: ClassLoader, className: String): Int {
        return try {
            val cls = classLoader.loadClass(className)
            var count = 0
            for (method in cls.declaredMethods) {
                if (method.name != "authenticate") continue
                method.isAccessible = true
                module.hook(method).intercept { chain ->
                    if (!config.enabled || !config.hideWalletUi) return@intercept chain.proceed()
                    if (className == "android.hardware.biometrics.BiometricPrompt") {
                        val activity = presentationActivity?.get()
                        val unlockedAfterKeyguard = walletStartedLocked && activity != null &&
                            !activity.isFinishing && !isDeviceLocked(activity) &&
                            SystemClock.elapsedRealtime() - walletStartedLockedAtMs in 0..AUTO_APPROVE_WINDOW_MS
                        if (unlockedAfterKeyguard) {
                            val args = method.parameterTypes.indices.map { chain.getArg(it) }
                            val callback = args.firstOrNull {
                                it is BiometricPrompt.AuthenticationCallback
                            } as? BiometricPrompt.AuthenticationCallback
                            val executor = args.firstOrNull { it is Executor } as? Executor
                            val crypto = args.firstOrNull { it is BiometricPrompt.CryptoObject }
                            if (callback != null && executor != null && crypto == null) {
                                val result = buildBiometricAuthenticationResult()
                                if (result != null) {
                                    walletStartedLocked = false
                                    biometricRequested = false
                                    module.log(Log.INFO, TAG, "Keyguard fingerprint accepted; skipping Wallet biometric prompt")
                                    executor.execute { callback.onAuthenticationSucceeded(result) }
                                    return@intercept null
                                }
                            }
                        }
                    }
                    biometricRequested = true
                    walletMainHandler.removeCallbacks(hidePresentationRunnable)
                    walletMainHandler.removeCallbacks(authFallbackFinishRunnable)
                    walletMainHandler.post { concealPresentationContent() }
                    walletMainHandler.postDelayed(authFallbackFinishRunnable, AUTH_FALLBACK_MS)
                    module.log(
                        Log.INFO,
                        TAG,
                        "$className.authenticate(${method.parameterTypes.joinToString { it.simpleName }}) called -> hiding Wallet UI, keeping prompt for fingerprint"
                    )
                    chain.proceed()
                }
                count++
            }
            if (count > 0) {
                module.log(Log.INFO, TAG, "Hooked $count authenticate method(s) on $className")
            }
            count
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook $className.authenticate", t)
            0
        }
    }

    fun installNfcParserHooks(classLoader: ClassLoader) {
        SynthSounds.warmUp()
        try {
            val appClass = classLoader.loadClass("android.app.Application")
            val onCreate = appClass.getDeclaredMethod("onCreate")
            module.hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val ctx = chain.thisObject as? Context
                if (ctx != null) {
                    if (nfcContext == null) nfcContext = ctx
                    registerPreviewReceiver(ctx)
                }
                result
            }
            module.log(Log.INFO, TAG, "Hooked Application.onCreate to register preview receiver early")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook Application.onCreate for preview receiver", t)
        }
        try {
            val hemClass = classLoader.loadClass("com.android.nfc.cardemulation.HostEmulationManager")
            val nfcServiceClass = classLoader.loadClass("com.android.nfc.NfcService")

            val onData = hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            } ?: throw NoSuchMethodException("HostEmulationManager.onHostEmulationData")

            module.hook(onData).setPriority(XposedInterface.PRIORITY_HIGHEST).intercept { chain ->
                if (!config.enabled) return@intercept chain.proceed()
                val apdu = chain.getArg(0) as? ByteArray
                if (blockHceAfterSuccess) {
                    module.log(Log.INFO, TAG, "Blocking HCE APDU during post-payment cooldown (len=${apdu?.size ?: 0})")
                    return@intercept null
                }
                if (apdu != null) {
                    synchronized(sessionLock) {
                        pendingRequests.addLast(apdu.copyOf())
                    }
                }
                chain.proceed()
            }

            val sendData = nfcServiceClass.declaredMethods.firstOrNull {
                it.name == "sendData" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == ByteArray::class.java
            } ?: throw NoSuchMethodException("NfcService.sendData")

            module.hook(sendData).setPriority(XposedInterface.PRIORITY_HIGHEST).intercept { chain ->
                if (!config.enabled) return@intercept chain.proceed()
                if (nfcContext == null) {
                    nfcContext = findField(chain.thisObject, "mContext") as? Context
                    nfcContext?.let { registerPreviewReceiver(it) }
                }
                val response = chain.getArg(0) as? ByteArray
                if (response != null) {
                    synchronized(sessionLock) {
                        val request = if (pendingRequests.isEmpty()) null else pendingRequests.removeFirst()
                        if (request != null) {
                            parser.onExchange(request, response)
                        }
                    }
                }
                chain.proceed()
            }

            val onActivated = hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationActivated" && it.parameterTypes.isEmpty()
            }
            if (onActivated != null) {
                module.hook(onActivated).setPriority(XposedInterface.PRIORITY_HIGHEST).intercept { chain ->
                    synchronized(sessionLock) {
                        parser.reset()
                        pendingRequests.clear()
                        tapEndToken++
                    }
                    if (!config.enabled) {
                        tapActive = false
                        blockHceAfterSuccess = false
                        return@intercept chain.proceed()
                    }
                    val now = SystemClock.elapsedRealtime()
                    val successAge = if (lastSuccessAtMs != 0L) now - lastSuccessAtMs else Long.MAX_VALUE
                    if (successAge in 0..HCE_BLOCK_AFTER_SUCCESS_MS) {
                        tapSucceeded = true
                        blockHceAfterSuccess = true
                        module.log(Log.INFO, TAG, "Blocking new HCE session ${successAge}ms after success")
                        return@intercept chain.proceed()
                    }
                    blockHceAfterSuccess = false
                    val wasActive = tapActive
                    tapActive = true
                    tapSucceeded = false
                    if (config.autoOpenPicker) {
                        openMiWalletPicker("tap started")
                    }
                    notifyTapStarted()
                    if (!wasActive && config.tapSounds) playPayingSound()
                    mainHandler.postDelayed({
                        if (tapActive && config.enabled) notifyTapStarted()
                    }, 300L)
                    chain.proceed()
                }
            }

            val onDeactivated = hemClass.declaredMethods.firstOrNull {
                it.name == "onHostEmulationDeactivated" && it.parameterTypes.isEmpty()
            }
            if (onDeactivated != null) {
                module.hook(onDeactivated).setPriority(XposedInterface.PRIORITY_HIGHEST).intercept { chain ->
                    if (!config.enabled) {
                        synchronized(sessionLock) {
                            pendingRequests.clear()
                            parser.reset()
                        }
                        tapActive = false
                        blockHceAfterSuccess = false
                        return@intercept chain.proceed()
                    }
                    val summary = synchronized(sessionLock) {
                        pendingRequests.clear()
                        parser.finishAndReset("HCE target")
                    }
                    if (summary != null) {
                        module.log(Log.INFO, PARSER_TAG, summary.summary)
                    }
                    tapActive = false
                    blockHceAfterSuccess = false
                    val succeeded = tapSucceeded
                    if (succeeded) {
                        module.log(Log.INFO, TAG, "Tap deactivated after successful payment; not sending TAP_ENDED")
                    } else {
                        val token = synchronized(sessionLock) { tapEndToken }
                        mainHandler.postDelayed({
                            val current = synchronized(sessionLock) { tapEndToken }
                            if (current == token && !tapActive && config.enabled) {
                                notifyTapEnded()
                            } else {
                                module.log(Log.INFO, TAG, "Skipping TAP_ENDED; tap reactivated")
                            }
                        }, TAP_END_DEBOUNCE_MS)
                    }
                    chain.proceed()
                }
            }

            module.log(Log.INFO, TAG, "Installed HCE APDU parser hooks in com.android.nfc")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to install HCE APDU parser hooks", t)
        }
    }

    private fun findField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            try {
                val field = cls.getDeclaredField(name)
                field.isAccessible = true
                return field.get(obj)
            } catch (_: Throwable) {
            }
            cls = cls.superclass
        }
        return null
    }

    private fun registerPreviewReceiver(context: Context) {
        synchronized(previewLock) {
            if (previewReceiverRegistered) return
            try {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (intent?.action == ACTION_PICKER_STATE) {
                            val alive = intent.getBooleanExtra("alive", false)
                            if (pickerAlive != alive) {
                                pickerAlive = alive
                                module.log(Log.INFO, PARSER_TAG, "Mi Wallet picker state: alive=$alive")
                            }
                            return
                        }
                        if (intent?.action == ACTION_PREVIEW_OPEN) {
                            module.log(Log.INFO, PARSER_TAG, "Preview open requested")
                            openMiWalletPicker("preview open")
                            return
                        }
                        if (intent?.action != ACTION_PREVIEW_SOUND) return
                        val requested = intent.getStringExtra("sound")?.trim().orEmpty()
                        val name = when {
                            requested.isEmpty() || requested.equals("config", true) -> "landed"
                            requested.startsWith("synth:", true) ->
                                requested.substringAfter(':').trim().ifEmpty { "landed" }
                            else -> requested
                        }
                        val ok = SynthSounds.play(name) { playSoundHaptic(context.applicationContext, name) }
                        module.log(
                            Log.INFO,
                            PARSER_TAG,
                            if (ok) "Synth sound: $name" else "Unknown synth sound: $name"
                        )
                    }
                }
                val appContext = context.applicationContext
                val filter = IntentFilter().apply {
                    addAction(ACTION_PREVIEW_SOUND)
                    addAction(ACTION_PREVIEW_OPEN)
                    addAction(ACTION_PICKER_STATE)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appContext.registerReceiver(receiver, filter)
                }
                previewReceiverRegistered = true
                module.log(Log.INFO, TAG, "Registered tap sound preview receiver")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Failed to register preview receiver", t)
            }
        }
    }

    private fun playPayingSound() {
        if (!config.enabled || !config.tapSounds) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSuccessAtMs < PAYING_SOUND_AFTER_SUCCESS_SUPPRESS_MS) {
            module.log(Log.INFO, PARSER_TAG, "Skipping paying sound right after success")
            return
        }
        if (now - lastPayingSoundAtMs < PAYING_SOUND_DEBOUNCE_MS) return
        lastPayingSoundAtMs = now
        val ok = SynthSounds.play("paid") { playSoundHaptic(nfcContext, "paid") }
        module.log(Log.INFO, PARSER_TAG, if (ok) "Synth sound: paid" else "Synth sound failed: paid")
    }

    private fun playSoundHaptic(context: Context?, name: String) {
        if (context == null || !config.enabled || !config.tapSounds) return
        val waveform = SynthSounds.hapticWaveform(name) ?: return
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(waveform.first, waveform.second, -1)
            } else {
                VibrationEffect.createWaveform(waveform.first, -1)
            }
            vibrator.vibrate(effect)
        } catch (t: Throwable) {
            module.log(Log.WARN, PARSER_TAG, "Haptic failed for $name", t)
        }
    }

    private fun playTapFeedback() {
        if (!config.enabled || !config.tapSounds) return
        val ctx = nfcContext ?: return
        val played = SynthSounds.play("landed") { playSoundHaptic(ctx, "landed") }
        module.log(Log.INFO, PARSER_TAG, if (played) "Synth sound: landed" else "Synth sound failed: landed")
    }

    companion object {
        private const val TAG = "WalletHush"
        // Keep the invisible Wallet activity on top until the Mi Wallet picker has closed
        // and the Dynamic Island notification animation has finished. Finishing it too early
        // leaves Mi Wallet as the foreground app, and SystemUI renders the island in the
        // smaller AppExpanded/BigIsland state instead of the full Expanded notification.
        private const val HIDE_DELAY_MS = 3_500L
        private const val AUTH_FALLBACK_MS = 45_000L
        private const val KEYGUARD_POLL_MS = 150L
        private const val AUTO_APPROVE_WINDOW_MS = 15_000L
        private const val PARSER_TAG = "HceParser"
        private const val NFC_PACKAGE = "com.android.nfc"
        private const val TSM_PACKAGE = "com.miui.tsmclient"
        private const val ACTION_TAP_SUCCESS = "com.akinachan.wallethush.ACTION_TAP_SUCCESS"
        private const val ACTION_TAP_STARTED = "com.akinachan.wallethush.ACTION_TAP_STARTED"
        private const val ACTION_TAP_ENDED = "com.akinachan.wallethush.ACTION_TAP_ENDED"
        private const val ACTION_PREVIEW_ANIM = "com.akinachan.wallethush.PREVIEW_ANIM"
        private const val RF_ON_ACTION = "com.miui.nfc.action.RF_ON"
        private const val ACTION_PREVIEW_SOUND = "com.akinachan.wallethush.PREVIEW_SOUND"
        private const val EXTRA_AMOUNT = "amount"
        private const val PICKER_CLOSE_DELAY_MS = 1520L
        private const val SUCCESS_ANIMATION_MS = 1340L
        private const val NATIVE_SWIPE_SUPPRESS_WINDOW_MS = 12_000L
        private const val PICKER_SETTLE_MS = 250L
        private const val ISLAND_MAX_PICKER_WAIT_MS = 6_000L
        private const val PAYING_SOUND_DEBOUNCE_MS = 500L
        private const val SUCCESS_END_GUARD_MS = 3_000L
        private const val SUCCESS_TAIL_MS = 1_500L
        private const val HCE_BLOCK_AFTER_SUCCESS_MS = 3_000L
        private const val NOTICE_GUARD_INTERVAL_MS = 100L
        private const val TAP_END_DEBOUNCE_MS = 350L
        private const val NATIVE_RF_ON_DELAY_MS = 100L
        private const val NATIVE_NOTIFICATION_WINDOW_MS = 10_000L
        private const val GATE_ALLOW_AFTER_SUCCESS_MS = 3_000L
        private const val ISLAND_DELAY_AFTER_SUCCESS_MS = 1650L
        private const val SIMPLE_SWIPE_NOTIFICATION_ID = 10
        private const val PAYING_SOUND_AFTER_SUCCESS_SUPPRESS_MS = 2_500L

        private const val ACTION_PREVIEW_OPEN = "com.akinachan.wallethush.PREVIEW_OPEN"
        private const val ACTION_PICKER_STATE = "com.akinachan.wallethush.PICKER_STATE"
        private const val NATIVE_CLOSE_FALLBACK_MS = 1800L

        private const val CONCEAL_LOOP_INTERVAL_MS = 50L
        private const val AMOUNT_INJECTION_WINDOW_MS = 15_000L
        private const val PRESENTATION_MODE_CLASS =
            "com.google.android.apps.wallet.pmode.PresentationModeActivity"
    }
}
