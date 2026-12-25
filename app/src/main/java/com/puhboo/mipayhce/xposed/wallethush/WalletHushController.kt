package com.puhboo.mipayhce.xposed.wallethush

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
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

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
    private val gmsDamperLock = Any()
    private var gmsDamperHandler: Handler? = null
    private val decodeLogExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WalletHushDecodeLog").apply { isDaemon = true }
    }

    private fun reportUndecodedApdu(block: String) {
        val reason = block.lineSequence().firstOrNull().orEmpty()
        module.log(Log.WARN, PARSER_TAG, "Undecoded APDU trace captured: $reason")
        val ctx = nfcContext ?: return
        val filesDir = try {
            (ctx.applicationContext ?: ctx).filesDir
        } catch (_: Throwable) {
            return
        }
        try {
            decodeLogExecutor.execute {
                try {
                    val file = File(filesDir, DECODE_LOG_FILE_NAME)
                    if (file.exists() && file.length() > DECODE_LOG_MAX_BYTES) {
                        val backup = File(filesDir, DECODE_LOG_BACKUP_NAME)
                        if (backup.exists()) backup.delete()
                        file.renameTo(backup)
                    }
                    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val entry = buildString {
                        append("===== ").append(stamp).append(" pid=").append(android.os.Process.myPid()).append(" =====\n")
                        append(block.trimEnd()).append("\n\n")
                    }
                    FileOutputStream(file, true).use { out ->
                        out.write(entry.toByteArray(Charsets.UTF_8))
                    }
                } catch (t: Throwable) {
                    module.log(Log.WARN, PARSER_TAG, "Failed to write decode log", t)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, PARSER_TAG, "Failed to queue decode log", t)
        }
    }

    private val stageCueDrainRunnable = object : Runnable {
        override fun run() {
            stageCueScheduled = false
            drainStageCues()
        }
    }

    private val landedFlashRunnable = object : Runnable {
        override fun run() {
            landedScheduled = false
            playLandedNow()
        }
    }

    private fun gmsDamperHandler(): Handler {
        synchronized(gmsDamperLock) {
            var handler = gmsDamperHandler
            if (handler == null) {
                val thread = HandlerThread("WalletHushGmsDamper")
                thread.isDaemon = true
                thread.start()
                handler = Handler(thread.looper)
                gmsDamperHandler = handler
            }
            return handler
        }
    }

    // Fires while GMS's own tap haptic is still running; equal-importance
    // HARDWARE_FEEDBACK supersedes it. Uses amplitude 0 so the damper request cancels
    // GMS's vibration without energising the motor. Runs on its own thread so NFC
    // main-thread work cannot delay the poll cadence. Backs off while one of our own
    // haptics is playing so it never cuts our feedback short.
    private val gmsHapticDamperRunnable = object : Runnable {
        override fun run() {
            val generation = gmsHapticDamperGeneration
            val now = SystemClock.elapsedRealtime()
            val endsAt = gmsHapticDamperEndsAtMs
            if (generation != gmsHapticDamperGeneration) return
            if (endsAt == 0L || now >= endsAt) {
                stopGmsHapticDamper("window elapsed")
                return
            }
            if (!config.enabled || !config.tapSounds || flowCancelledForTap) {
                stopGmsHapticDamper("disabled or cancelled")
                return
            }
            val ownUntil = ownHapticBusyUntilMs
            if (now < ownUntil) {
                val delay = (ownUntil - now + GMS_HAPTIC_DAMPER_RESUME_MS).coerceAtLeast(10L)
                if (generation == gmsHapticDamperGeneration) {
                    gmsDamperHandler().postDelayed(this, delay.coerceAtMost(endsAt - now))
                }
                return
            }
            fireGmsHapticDamper()
            val nextDelay = when {
                gmsDamperVibrationActive -> GMS_HAPTIC_DAMPER_REASSERT_MS
                now < gmsHapticDamperFastUntilMs -> GMS_HAPTIC_DAMPER_FAST_INTERVAL_MS
                else -> GMS_HAPTIC_DAMPER_SLOW_INTERVAL_MS
            }
            val remaining = endsAt - SystemClock.elapsedRealtime()
            if (remaining > 0L && generation == gmsHapticDamperGeneration) {
                gmsDamperHandler().postDelayed(this, nextDelay.coerceAtMost(remaining))
            }
        }
    }

    private fun vibratorFor(ctx: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            (ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
        }
    }

    private fun fireGmsHapticDamper() {
        if (!config.enabled || !config.tapSounds) return
        val ctx = nfcContext ?: return
        try {
            synchronized(gmsDamperLock) {
                if (gmsHapticDamperEndsAtMs == 0L) return
                if (SystemClock.elapsedRealtime() < ownHapticBusyUntilMs) return
                val vibrator = vibratorFor(ctx) ?: return
                if (!vibrator.hasVibrator()) return
                // Repeating + equal importance means any new non-repeating vibration from GMS
                // is ignored_for_ongoing by VibratorManagerService until this one is cancelled.
                // Amplitude 0 keeps it completely silent.
                val effect = VibrationEffect.createWaveform(
                    longArrayOf(0L, GMS_HAPTIC_DAMPER_CYCLE_MS),
                    intArrayOf(0, 0),
                    0
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val attrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                        .build()
                    vibrator.vibrate(effect, attrs)
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect)
                }
                gmsDamperVibrationActive = true
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, PARSER_TAG, "GMS haptic damper failed", t)
        }
    }

    private fun startGmsHapticDamper(
        reason: String,
        windowMs: Long,
        initialDelayMs: Long = 0L,
        fastWindowMs: Long = GMS_HAPTIC_DAMPER_FAST_WINDOW_MS
    ) {
        if (!config.enabled || !config.tapSounds) return
        val now = SystemClock.elapsedRealtime()
        val startAt = now + initialDelayMs.coerceAtLeast(0L)
        synchronized(gmsDamperLock) {
            val handler = gmsDamperHandler()
            handler.removeCallbacks(gmsHapticDamperRunnable)
            gmsHapticDamperGeneration++
            gmsHapticDamperEndsAtMs = startAt + windowMs.coerceAtLeast(0L)
            gmsHapticDamperFastUntilMs = startAt + fastWindowMs.coerceAtLeast(0L)
            module.log(
                Log.INFO,
                PARSER_TAG,
                "GMS haptic damper start ($reason, delay=${initialDelayMs.coerceAtLeast(0L)}ms, window=${windowMs}ms)"
            )
            handler.postDelayed(gmsHapticDamperRunnable, initialDelayMs.coerceAtLeast(0L))
        }
    }

    private fun stopGmsHapticDamper(reason: String) {
        val wasActive: Boolean
        synchronized(gmsDamperLock) {
            wasActive = gmsHapticDamperEndsAtMs != 0L
            gmsHapticDamperGeneration++
            gmsHapticDamperEndsAtMs = 0L
            gmsHapticDamperFastUntilMs = 0L
            gmsDamperHandler?.removeCallbacks(gmsHapticDamperRunnable)
            if (gmsDamperVibrationActive) {
                gmsDamperVibrationActive = false
                try {
                    nfcContext?.let { vibratorFor(it)?.cancel() }
                } catch (_: Throwable) {
                }
            }
        }
        if (wasActive) {
            module.log(Log.INFO, PARSER_TAG, "GMS haptic damper stop ($reason)")
        }
    }

    @Volatile
    private var nfcContext: Context? = null
    @Volatile
    private var tsmContext: Context? = null
    @Volatile
    private var biometricRequested = false
    private var presentationActivity: WeakReference<Activity>? = null
    private var doubleClickActivity: WeakReference<Activity>? = null
    private var pulseView: TapPulseView? = null
    private val pulseHiddenViews = ArrayList<Pair<View, Int>>()
    private var pickerNoticeTextView: WeakReference<TextView>? = null
    private var pickerNoticeOriginalText: String? = null
    @Volatile
    private var successAnimating = false
    @Volatile
    private var successRestoreNotice = false
    @Volatile
    private var lastStageHapticAtMs = 0L
    @Volatile
    private var flowCancelledForTap = false
    @Volatile
    private var lastPayingSoundAtMs = 0L
    @Volatile
    private var ownHapticBusyUntilMs = 0L
    @Volatile
    private var gmsHapticDamperEndsAtMs = 0L
    @Volatile
    private var gmsHapticDamperFastUntilMs = 0L
    @Volatile
    private var gmsHapticDamperGeneration = 0
    @Volatile
    private var gmsDamperVibrationActive = false

    // Fast-path build-up choreography. Stage cues are quantized to a minimum cadence so a
    // terminal that answers in ~100ms still gets a rising run-up instead of a stacked chord.
    private val stageCueQueue = ArrayDeque<String>()
    private val stageCuesSeen = HashSet<String>()
    private var stageCueScheduled = false
    private var nextStageCueAtMs = 0L
    private var lastStageCueAtMs = 0L
    private var landedScheduled = false
    @Volatile
    private var successShownAtMs = 0L
    @Volatile
    private var failureShownAtMs = 0L
    @Volatile
    private var failureRestoreNotice = false
    @Volatile
    private var lastFailureSignalAtMs = 0L
    @Volatile
    private var lastFailureReason: String? = null
    @Volatile
    private var lastFailureAtMs = 0L
    @Volatile
    private var lastFailureCooldownMs = FAILURE_COOLDOWN_MS
    @Volatile
    private var walletSuppressUntilMs = 0L
    @Volatile
    private var walletSuccessAtMs = 0L
    @Volatile
    private var walletIslandPostedAtMs = 0L
    @Volatile
    private var islandPostedSignalForSuccessAt = 0L
    @Volatile
    private var walletSuppressReceiverRegistered = false
    private val walletSuppressLock = Any()
    @Volatile
    private var tapActive = false
    @Volatile
    private var tapSucceeded = false
    @Volatile
    private var tapFailed = false
    @Volatile
    private var sessionOpen = false
    @Volatile
    private var sessionHadApdu = false
    @Volatile
    private var lastDeactivationAtMs = 0L
    @Volatile
    private var deactivateToken = 0
    @Volatile
    private var pendingPayStage: String? = null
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
    private var pickerProgrammaticBack: Boolean = false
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
        failureShownAtMs = 0L
        mainHandler.removeCallbacks(successEndRunnable)
        mainHandler.removeCallbacks(failureEndRunnable)
        stopPulseAnimation("picker closing", restoreNotice = false)
        val activity = doubleClickActivity?.get()
        if (activity == null || activity.isFinishing) {
            pickerClosePending = false
            return@Runnable
        }
        if (!activity.isFinishing) {
            module.log(Log.INFO, TAG, "Closing Mi Wallet picker after tap success (native back animation)")
            pickerProgrammaticBack = true
            try {
                activity.onBackPressed()
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "onBackPressed failed; finishing directly", t)
                try {
                    activity.finish()
                } catch (_: Throwable) {
                }
            } finally {
                pickerProgrammaticBack = false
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

    private val failureEndRunnable = Runnable {
        failureShownAtMs = 0L
        lastFailureReason = null
        stopPulseAnimation(
            "failure animation finished",
            restoreNotice = failureRestoreNotice,
            showIdleAfter = true
        )
    }

    private fun failureHoldStartMs(now: Long): Long {
        val shown = failureShownAtMs
        if (shown != 0L && now - shown in 0..FAILURE_HOLD_MS) return shown
        val signal = lastFailureSignalAtMs
        if (signal != 0L && now - signal in 0..(FAILURE_HOLD_MS + FAILURE_SIGNAL_GRACE_MS)) return signal
        return 0L
    }

    private fun isFailureHoldActive(now: Long = SystemClock.elapsedRealtime()): Boolean =
        failureHoldStartMs(now) != 0L

    private fun isFailureHoldInterruptible(now: Long): Boolean {
        val reason = lastFailureReason?.lowercase() ?: return false
        if (reason != "incomplete" && reason != "timeout" && reason != "not_completed") return false
        val start = failureHoldStartMs(now)
        return start != 0L && now - start >= PULL_AWAY_INTERRUPT_AFTER_MS
    }

    private fun cooldownForFailure(reason: String): Long = when (reason.lowercase()) {
        "incomplete", "timeout", "not_completed" -> PULL_AWAY_RETRY_COOLDOWN_MS
        else -> FAILURE_COOLDOWN_MS
    }

    private fun isInFailureCooldown(now: Long = SystemClock.elapsedRealtime()): Boolean {
        val at = lastFailureAtMs
        return at != 0L && now - at in 0..lastFailureCooldownMs
    }

    private fun isWalletFailureSuppressed(now: Long = SystemClock.elapsedRealtime()): Boolean {
        val until = walletSuppressUntilMs
        return until != 0L && now < until
    }

    private fun suppressWalletUiUntil(untilMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (untilMs <= now) return
        walletSuppressUntilMs = maxOf(walletSuppressUntilMs, untilMs)
        walletMainHandler.removeCallbacks(concealLoopRunnable)
        walletMainHandler.removeCallbacks(hidePresentationRunnable)
        walletMainHandler.removeCallbacks(keyguardUnlockWatchRunnable)
        walletMainHandler.removeCallbacks(authFallbackFinishRunnable)
        keyguardUnlockPending = false
        biometricRequested = false
        val activity = presentationActivity?.get()
        module.log(
            Log.INFO,
            TAG,
            "Wallet failure suppression active for ${walletSuppressUntilMs - now}ms " +
                "(activity=${activity != null}, finishing=${activity?.isFinishing})"
        )
        if (activity != null && !activity.isFinishing) {
            concealPresentationContent()
            finishPresentationActivity(activity)
        }
    }

    private fun registerWalletSuppressReceiver(context: Context) {
        synchronized(walletSuppressLock) {
            if (walletSuppressReceiverRegistered) return
            try {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        val action = intent?.action ?: return
                        if (action == ACTION_WALLET_PAYMENT_SUCCESS) {
                            if (!config.enabled || !config.hideWalletUi) return
                            val at = intent.getLongExtra(EXTRA_SUCCESS_AT_MS, SystemClock.elapsedRealtime())
                            val duplicate = walletSuccessAtMs != 0L && at == walletSuccessAtMs
                            if (duplicate && walletIslandPostedAtMs != 0L) {
                                module.log(Log.INFO, TAG, "Ignoring duplicate payment-success signal after island post")
                                return
                            }
                            walletSuccessAtMs = at
                            if (!duplicate) walletIslandPostedAtMs = 0L
                            val activity = presentationActivity?.get()
                            module.log(
                                Log.INFO,
                                TAG,
                                "Wallet payment-success signal (successAt=$at, activity=${activity != null})"
                            )
                            if (activity != null && !activity.isFinishing) {
                                concealPresentationContent()
                                walletMainHandler.removeCallbacks(hidePresentationRunnable)
                                val delay = walletHideDelayFromNow(SystemClock.elapsedRealtime())
                                walletMainHandler.postDelayed(hidePresentationRunnable, delay)
                                module.log(Log.INFO, TAG, "Wallet hide scheduled in ${delay}ms after success")
                            }
                            return
                        }
                        if (action == ACTION_WALLET_ISLAND_POSTED) {
                            if (!config.enabled || !config.hideWalletUi) return
                            val postedNow = SystemClock.elapsedRealtime()
                            val successAt = walletSuccessAtMs
                            if (successAt != 0L && postedNow - successAt !in 0..WALLET_SUCCESS_WINDOW_MS) {
                                return
                            }
                            walletIslandPostedAtMs = postedNow
                            val activity = presentationActivity?.get()
                            module.log(
                                Log.INFO,
                                TAG,
                                "Wallet island-posted signal (activity=${activity != null})"
                            )
                            if (activity != null && !activity.isFinishing) {
                                concealPresentationContent()
                                walletMainHandler.removeCallbacks(hidePresentationRunnable)
                                walletMainHandler.postDelayed(
                                    hidePresentationRunnable,
                                    WALLET_HIDE_AFTER_ISLAND_POSTED_MS
                                )
                                module.log(
                                    Log.INFO,
                                    TAG,
                                    "Wallet hide scheduled in ${WALLET_HIDE_AFTER_ISLAND_POSTED_MS}ms after island post"
                                )
                            }
                            return
                        }
                        if (action != ACTION_SUPPRESS_WALLET_UI) return
                        if (!config.enabled || !config.hideWalletUi) return
                        val until = intent.getLongExtra(EXTRA_SUPPRESS_UNTIL_MS, 0L)
                        module.log(Log.INFO, TAG, "SUPPRESS_WALLET_UI received (until=$until)")
                        suppressWalletUiUntil(until)
                    }
                }
                val appContext = context.applicationContext ?: context
                val filter = IntentFilter().apply {
                    addAction(ACTION_SUPPRESS_WALLET_UI)
                    addAction(ACTION_WALLET_PAYMENT_SUCCESS)
                    addAction(ACTION_WALLET_ISLAND_POSTED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appContext.registerReceiver(receiver, filter)
                }
                walletSuppressReceiverRegistered = true
                module.log(Log.INFO, TAG, "Registered Wallet failure suppression receiver")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Failed to register Wallet failure suppression receiver", t)
            }
        }
    }

    private val tapEndActionRunnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        if (successAnimating) {
            module.log(Log.INFO, TAG, "Ignoring TAP_ENDED while success animation is showing")
            return@Runnable
        }
        if (failureShownAtMs != 0L && now - failureShownAtMs in 0..FAILURE_HOLD_MS) {
            module.log(Log.INFO, TAG, "Ignoring TAP_ENDED while failure animation is showing")
            return@Runnable
        }
        if (lastSuccessAtMs != 0L && now - lastSuccessAtMs in 0..SUCCESS_END_GUARD_MS) {
            module.log(Log.INFO, TAG, "Ignoring TAP_ENDED shortly after payment (${now - lastSuccessAtMs}ms)")
            return@Runnable
        }
        if (!config.enabled || !config.tapAnimation) {
            module.log(Log.INFO, TAG, "Tap ended without payment; stopping tap pulse")
            stopPulseAnimation("tap ended")
            return@Runnable
        }
        module.log(Log.INFO, TAG, "Tap ended without payment; showing not-completed state")
        showFailureAnimation("not_completed", null, restoreNoticeAfter = true)
    }

    private val noticeGuardRunnable = object : Runnable {
        override fun run() {
            val view = pulseView
            val activity = doubleClickActivity?.get()
            if (view != null && activity != null && !activity.isFinishing) {
                hidePickerNotice(activity, hideTextAndIcon = !view.isIdle())
                if (view.isIdle()) {
                    applyPickerIdleText(activity)
                }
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

    private fun walletHideDelayFromNow(now: Long): Long {
        val posted = walletIslandPostedAtMs
        if (posted != 0L && now - posted in 0..WALLET_SUCCESS_WINDOW_MS) {
            return WALLET_HIDE_AFTER_ISLAND_POSTED_MS
        }
        val successAt = walletSuccessAtMs
        if (successAt != 0L && now - successAt in 0..WALLET_SUCCESS_WINDOW_MS) {
            val remaining = successAt + WALLET_FINISH_AFTER_SUCCESS_MS - now
            return remaining.coerceIn(WALLET_MIN_POST_SUCCESS_HIDE_MS, HIDE_DELAY_MS)
        }
        return HIDE_DELAY_MS
    }

    private fun scheduleWalletConcealAndHide() {
        concealPresentationContent()
        walletMainHandler.removeCallbacks(concealLoopRunnable)
        walletMainHandler.post(concealLoopRunnable)
        walletMainHandler.removeCallbacks(hidePresentationRunnable)
        if (biometricRequested) {
            walletMainHandler.post { concealPresentationContent() }
        } else {
            val delay = walletHideDelayFromNow(SystemClock.elapsedRealtime())
            walletMainHandler.postDelayed(hidePresentationRunnable, delay)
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
        onStage = { stage ->
            if (config.enabled && !tapSucceeded && !tapFailed && !isInFailureCooldown()) {
                notifyTapStage(stage.name.lowercase())
            }
        },
        decodeLogger = { block -> reportUndecodedApdu(block) },
        onOutcome = { outcome, amountText ->
            if (isInFailureCooldown()) {
                module.log(
                    Log.INFO,
                    PARSER_TAG,
                    "Ignoring tap outcome=$outcome during failure cooldown (${SystemClock.elapsedRealtime() - lastFailureAtMs}ms after failure)"
                )
            } else {
            module.log(Log.INFO, PARSER_TAG, "tap outcome=$outcome amount=$amountText")
            when (outcome) {
                EmvApduParser.Outcome.APPROVED,
                EmvApduParser.Outcome.ONLINE_REQUEST -> {
                    tapSucceeded = true
                    tapFailed = false
                    sessionOpen = false
                    lastSuccessAtMs = SystemClock.elapsedRealtime()
                    mainHandler.post {
                        if (!config.enabled) return@post
                        playTapFeedback()
                        notifyTapSuccess(amountText)
                    }
                }
                EmvApduParser.Outcome.DECLINED -> {
                    lastFailureAtMs = SystemClock.elapsedRealtime()
                    lastFailureCooldownMs = cooldownForFailure("declined")
                    tapFailed = true
                    sessionOpen = false
                    mainHandler.post {
                        if (!config.enabled) return@post
                        playFailureFeedback("declined")
                        notifyTapFailed("declined", amountText)
                    }
                }
                EmvApduParser.Outcome.INCOMPLETE,
                EmvApduParser.Outcome.UNKNOWN -> {
                    lastFailureAtMs = SystemClock.elapsedRealtime()
                    lastFailureCooldownMs = cooldownForFailure("incomplete")
                    tapFailed = true
                    sessionOpen = false
                    mainHandler.post {
                        if (!config.enabled) return@post
                        playFailureFeedback("incomplete")
                        notifyTapFailed("incomplete", amountText)
                    }
                }
            }
            }
        }
    )

    fun installTsmHooks(classLoader: ClassLoader) {
        tsmClassLoader = classLoader
        captureTsmContext(classLoader)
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

    private fun captureTsmContext(classLoader: ClassLoader) {
        try {
            val at = classLoader.loadClass("android.app.ActivityThread")
            val current = at.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null)
            (current as? Context)?.let { tsmContext = it.applicationContext ?: it }
        } catch (_: Throwable) {
        }
        if (tsmContext != null) return
        try {
            val appClass = classLoader.loadClass("android.app.Application")
            val onCreate = appClass.getDeclaredMethod("onCreate")
            module.hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val ctx = chain.thisObject as? Context
                if (ctx != null && tsmContext == null) tsmContext = ctx.applicationContext ?: ctx
                result
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to capture TSM context", t)
        }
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
                        val result = chain.proceed()
                        module.log(Log.INFO, TAG, "Posted Simple Swipe notification")
                        notifyWalletIslandPosted()
                        return@intercept result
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

    private fun notifyWalletIslandPosted() {
        val successAt = lastSuccessAtMs
        if (successAt == 0L) return
        if (islandPostedSignalForSuccessAt == successAt) return
        val ctx = tsmContext
        if (ctx == null) {
            module.log(Log.WARN, TAG, "No TSM context; cannot signal WALLET_ISLAND_POSTED")
            return
        }
        islandPostedSignalForSuccessAt = successAt
        try {
            ctx.sendBroadcast(
                Intent(ACTION_WALLET_ISLAND_POSTED).setPackage(WALLET_PACKAGE)
            )
            module.log(Log.INFO, TAG, "Sent WALLET_ISLAND_POSTED to Wallet")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send WALLET_ISLAND_POSTED", t)
        }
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
            notifyWalletIslandPosted()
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
        if (tsmContext == null) tsmContext = ctx.applicationContext ?: ctx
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
            notifyWalletIslandPosted()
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
                if (method.name != "onCreate" && method.name != "onResume" && method.name != "onNewIntent" && method.name != "onPause" && method.name != "onDestroy" && method.name != "onBackPressed") continue
                method.isAccessible = true
                module.hook(method).intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (method.name == "onBackPressed") {
                        if (activity != null && !pickerProgrammaticBack) {
                            cancelPickerFlowOnBack(activity)
                        }
                    } else if (activity != null) {
                        when (method.name) {
                            "onCreate" -> {
                                pickerInForeground = false
                                pickerLeftAtMs = 0L
                                pickerUnlockRequested = false
                                pickerClosePending = false
                                mainHandler.removeCallbacks(pickerCloseRunnable)
                                mainHandler.removeCallbacks(successEndRunnable)
                                mainHandler.removeCallbacks(failureEndRunnable)
                                successAnimating = false
                                successShownAtMs = 0L
                                failureShownAtMs = 0L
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
                                    refreshPickerOverlay(activity)
                                }
                            }
                            "onNewIntent" -> {
                                doubleClickActivity = WeakReference(activity)
                                module.log(Log.INFO, TAG, "Picker onNewIntent; refreshing overlay and idle state")
                                mainHandler.post {
                                    requestKeyguardUnlock(activity)
                                    if (!config.enabled || !config.tapAnimation) return@post
                                    refreshPickerOverlay(activity)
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
                                mainHandler.removeCallbacks(failureEndRunnable)
                                successAnimating = false
                                successShownAtMs = 0L
                                failureShownAtMs = 0L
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

    private fun cancelPickerFlowOnBack(activity: Activity) {
        val hadState = pulseView != null || successAnimating || failureShownAtMs != 0L ||
            pendingPayStage != null
        module.log(
            Log.INFO,
            TAG,
            "User backed out of Mi Wallet picker (hadState=$hadState); cancelling flow"
        )
        successAnimating = false
        successShownAtMs = 0L
        failureShownAtMs = 0L
        pendingPayStage = null
        pickerClosePending = false
        mainHandler.removeCallbacks(successEndRunnable)
        mainHandler.removeCallbacks(failureEndRunnable)
        mainHandler.removeCallbacks(pickerCloseRunnable)
        mainHandler.removeCallbacks(tapEndActionRunnable)
        stopPulseAnimation("cancelled by back", restoreNotice = false)
        try {
            activity.applicationContext.sendBroadcast(
                Intent(ACTION_TAP_CANCELLED).setPackage(NFC_PACKAGE)
            )
            module.log(Log.INFO, TAG, "Sent TAP_CANCELLED to $NFC_PACKAGE")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_CANCELLED", t)
        }
    }

    private fun refreshPickerOverlay(activity: Activity) {
        val existing = pulseView
        if (existing != null && existing.parent != null) {
            val idle = existing.isIdle()
            hidePickerNotice(activity, hideTextAndIcon = !idle)
            if (idle) applyPickerIdleText(activity)
            attachCardView(activity, existing, 0)
            return
        }
        ensurePickerIdleOverlay(activity, "picker visible")
    }

    private fun applyPickerIdleText(activity: Activity) {
        try {
            val res = activity.resources
            val id = res.getIdentifier("notice_text", "id", TSM_PACKAGE)
            if (id == 0) return
            val tv = activity.findViewById<View>(id) as? TextView ?: return
            val current = tv.text?.toString()?.trim().orEmpty()
            if (current.isEmpty()) return
            if (pickerNoticeTextView?.get() !== tv) {
                pickerNoticeTextView = WeakReference(tv)
                pickerNoticeOriginalText = current
            }
            val original = pickerNoticeOriginalText
            if (original != null && current == original && current != PICKER_IDLE_NOTICE_TEXT) {
                tv.text = PICKER_IDLE_NOTICE_TEXT
                module.log(Log.INFO, TAG, "Replaced picker idle notice with \"$PICKER_IDLE_NOTICE_TEXT\"")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to replace picker idle notice", t)
        }
    }

    private fun ensurePickerIdleOverlay(activity: Activity, reason: String, attempt: Int = 0) {
        mainHandler.post {
            if (!config.enabled || !config.tapAnimation) return@post
            if (activity.isFinishing) return@post
            if (successAnimating || failureShownAtMs != 0L || pickerClosePending) return@post
            val existing = pulseView
            if (existing != null && existing.parent != null) {
                if (existing.isIdle()) {
                    hidePickerNotice(activity, hideTextAndIcon = false)
                    attachCardView(activity, existing, 0)
                }
                return@post
            }
            try {
                val decor = activity.window?.decorView as? ViewGroup
                if (decor == null || !activity.window.decorView.isAttachedToWindow) {
                    if (attempt < 25) {
                        mainHandler.postDelayed(
                            { ensurePickerIdleOverlay(activity, reason, attempt + 1) },
                            80L
                        )
                    }
                    return@post
                }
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
                view.showIdle()
                hidePickerNotice(activity, hideTextAndIcon = false)
                applyPickerIdleText(activity)
                mainHandler.removeCallbacks(noticeGuardRunnable)
                mainHandler.postDelayed(noticeGuardRunnable, NOTICE_GUARD_INTERVAL_MS)
                module.log(Log.INFO, TAG, "Started idle ambilight overlay ($reason)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Failed to start idle ambilight overlay", t)
            }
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

    private fun showFailureAnimation(reason: String, amount: String?, restoreNoticeAfter: Boolean, attempt: Int = 0) {
        failureRestoreNotice = restoreNoticeAfter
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
                        "Failure overlay missing (view=${view != null}, attached=${view?.isAttachedToWindow == true}); creating it for failure animation"
                    )
                    startPulseAnimation("failure fallback")
                    mainHandler.postDelayed(
                        { showFailureAnimation(reason, amount, restoreNoticeAfter, 1) },
                        80L
                    )
                    return@post
                }
                failureShownAtMs = 0L
                module.log(Log.INFO, TAG, "Failure animation skipped: no overlay active (reason=$reason)")
                return@post
            }
            val liveView = view!!
            try {
                mainHandler.removeCallbacks(failureEndRunnable)
                val (title, detail) = failureText(reason, amount)
                lastFailureReason = reason.lowercase()
                failureShownAtMs = SystemClock.elapsedRealtime()
                liveView.showFailure(title, detail)
                module.log(Log.INFO, TAG, "Showing failure animation (reason=$reason, title=$title, detail=$detail)")
                mainHandler.postDelayed(failureEndRunnable, FAILURE_HOLD_MS)
            } catch (t: Throwable) {
                failureShownAtMs = 0L
                module.log(Log.WARN, TAG, "Failed to show failure animation", t)
            }
        }
    }

    private fun failureText(reason: String, amount: String?): Pair<String, String?> {
        val cleanAmount = amount?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("(unknown") }
        return when (reason.lowercase()) {
            "declined" -> "Declined" to (cleanAmount ?: "Try another card")
            "incomplete", "timeout" ->
                "Incomplete" to "Hold phone to reader again"
            "not_completed" ->
                "Not completed" to "Hold phone to reader again"
            else -> "Payment failed" to "Try again"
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
                    pendingPayStage?.takeIf { it.isNotEmpty() }?.let { existing.showStage(it) }
                    hidePickerNotice(activity, hideTextAndIcon = true)
                    mainHandler.removeCallbacks(noticeGuardRunnable)
                    mainHandler.postDelayed(noticeGuardRunnable, NOTICE_GUARD_INTERVAL_MS)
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
                pendingPayStage?.takeIf { it.isNotEmpty() }?.let { view.showStage(it) }
                hidePickerNotice(activity)
                mainHandler.removeCallbacks(noticeGuardRunnable)
                mainHandler.postDelayed(noticeGuardRunnable, NOTICE_GUARD_INTERVAL_MS)
                module.log(Log.INFO, TAG, "Started tap pulse animation ($reason)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Failed to start tap pulse animation", t)
            }
        }
    }

    private fun hidePickerNotice(activity: Activity, hideTextAndIcon: Boolean = true) {
        try {
            val res = activity.resources
            var changed = false
            val names = if (hideTextAndIcon) {
                listOf("notice_text", "notice_icon", "wave_cirle")
            } else {
                listOf("wave_cirle")
            }
            for (name in names) {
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

    private fun stopPulseAnimation(
        reason: String,
        restoreNotice: Boolean = true,
        showIdleAfter: Boolean = false
    ) {
        mainHandler.post {
            mainHandler.removeCallbacks(noticeGuardRunnable)
            pendingPayStage = null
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
            if (showIdleAfter) {
                val activity = doubleClickActivity?.get()
                if (activity != null && !activity.isFinishing && pickerInForeground) {
                    ensurePickerIdleOverlay(activity, "$reason (return to idle)")
                }
            }
        }
    }

    private fun registerTsmReceiver(context: Context) {
        if (tsmContext == null) tsmContext = context.applicationContext ?: context
        synchronized(tsmLock) {
            if (tsmReceiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(ACTION_TAP_SUCCESS)
                addAction(ACTION_TAP_STARTED)
                addAction(ACTION_TAP_STAGE)
                addAction(ACTION_TAP_ENDED)
                addAction(ACTION_TAP_FAILED)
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
                            if (isFailureHoldActive(tapNow) && !isFailureHoldInterruptible(tapNow)) {
                                module.log(Log.INFO, TAG, "Ignoring TAP_STARTED while failure animation is showing")
                                return
                            }
                            if (isFailureHoldActive(tapNow)) {
                                module.log(Log.INFO, TAG, "TAP_STARTED interrupting pull-away failure state")
                            }
                            lastFailureSignalAtMs = 0L
                            lastFailureReason = null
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
                            mainHandler.removeCallbacks(failureEndRunnable)
                            failureShownAtMs = 0L
                            if (!config.enabled || !config.tapAnimation) return
                            if (successAnimating) {
                                module.log(Log.INFO, TAG, "Ignoring TAP_STARTED while success animation is showing")
                                return
                            }
                            mainHandler.removeCallbacks(successEndRunnable)
                            val existingView = pulseView
                            if (existingView != null && existingView.parent != null && existingView.isPaying()) {
                                module.log(Log.INFO, TAG, "Ignoring duplicate TAP_STARTED; paying animation already active")
                                return
                            }
                            pendingPayStage = "connecting"
                            module.log(Log.INFO, TAG, "TAP_STARTED received; showing tap pulse animation")
                            startPulseAnimation("tap started")
                            return
                        }
                        ACTION_TAP_STAGE -> {
                            if (!config.enabled || !config.tapAnimation) return
                            val stage = i.getStringExtra(EXTRA_STAGE)?.trim().orEmpty()
                            if (stage.isEmpty()) return
                            if (successAnimating) {
                                mainHandler.post {
                                    if (!config.enabled || !config.tapAnimation) return@post
                                    val view = pulseView
                                    if (view != null && view.parent != null) {
                                        view.showSuccessStageBeat(stage)
                                        module.log(Log.INFO, TAG, "Success build-up beat -> $stage")
                                    }
                                }
                                return
                            }
                            if (isFailureHoldActive()) {
                                module.log(Log.INFO, TAG, "Ignoring tap stage $stage during failure animation")
                                return
                            }
                            pendingPayStage = stage
                            mainHandler.post {
                                if (successAnimating || isFailureHoldActive()) return@post
                                val view = pulseView
                                if (view != null && view.parent != null) {
                                    view.showStage(stage)
                                    module.log(Log.INFO, TAG, "Tap stage -> $stage")
                                } else {
                                    startPulseAnimation("stage $stage")
                                }
                            }
                            return
                        }
                        ACTION_TAP_ENDED -> {
                            mainHandler.removeCallbacks(tapEndActionRunnable)
                            mainHandler.post(tapEndActionRunnable)
                            return
                        }
                        ACTION_TAP_FAILED -> {
                            if (!config.enabled) return
                            val reason = i.getStringExtra(EXTRA_REASON) ?: "failed"
                            val amount = i.getStringExtra(EXTRA_AMOUNT)
                            module.log(Log.INFO, TAG, "TAP_FAILED received (reason=$reason, amount=$amount)")
                            lastFailureSignalAtMs = SystemClock.elapsedRealtime()
                            lastFailureReason = reason.lowercase()
                            mainHandler.removeCallbacks(tapEndActionRunnable)
                            mainHandler.removeCallbacks(successEndRunnable)
                            mainHandler.removeCallbacks(pickerCloseRunnable)
                            pickerClosePending = false
                            successAnimating = false
                            successShownAtMs = 0L
                            pendingPayStage = null
                            lastSuccessAtMs = 0L
                            islandTargetAtMs = 0L
                            simpleSwipeNotificationSeen = false
                            lastPaidAmount = null
                            lastPaidAmountAtMs = 0L
                            if (config.tapAnimation) {
                                showFailureAnimation(reason, amount, restoreNoticeAfter = true)
                            } else {
                                stopPulseAnimation("tap failed (animation disabled)")
                            }
                            return
                        }
                        ACTION_PREVIEW_ANIM -> {
                            val state = i.getStringExtra("state")
                            when (state) {
                                "stop" -> {
                                    successAnimating = false
                                    successShownAtMs = 0L
                                    failureShownAtMs = 0L
                                    mainHandler.removeCallbacks(successEndRunnable)
                                    mainHandler.removeCallbacks(failureEndRunnable)
                                    stopPulseAnimation("preview stop", showIdleAfter = true)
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
                                "declined", "incomplete" -> {
                                    startPulseAnimation("preview $state")
                                    val amount = i.getStringExtra(EXTRA_AMOUNT) ?: "12.34 EUR (€)"
                                    val previewCtx = ctx?.applicationContext
                                    mainHandler.postDelayed({
                                        try {
                                            previewCtx?.sendBroadcast(
                                                Intent(ACTION_PREVIEW_SOUND)
                                                    .setPackage(NFC_PACKAGE)
                                                    .putExtra(
                                                        "sound",
                                                        if (state == "declined") "synth:declined" else "synth:not_completed"
                                                    )
                                            )
                                        } catch (_: Throwable) {
                                        }
                                        showFailureAnimation(state, amount, restoreNoticeAfter = true)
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
                    mainHandler.removeCallbacks(failureEndRunnable)
                    failureShownAtMs = 0L
                    lastFailureSignalAtMs = 0L
                    lastFailureReason = null
                    pendingPayStage = null
                    simpleSwipeNotificationSeen = false
                    islandPostedSignalForSuccessAt = 0L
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

    private fun notifyTapStage(stage: String) {
        if (flowCancelledForTap) {
            module.log(Log.INFO, TAG, "Ignoring tap stage $stage after picker back")
            return
        }
        if (config.tapSounds) {
            mainHandler.post { enqueueStageCue(stage) }
        } else {
            mainHandler.post { sendTapStageBroadcast(stage) }
        }
    }

    private fun sendTapStageBroadcast(stage: String) {
        if (flowCancelledForTap) return
        val ctx = nfcContext ?: return
        try {
            ctx.sendBroadcast(
                Intent(ACTION_TAP_STAGE)
                    .setPackage(TSM_PACKAGE)
                    .putExtra(EXTRA_STAGE, stage)
            )
            module.log(Log.INFO, PARSER_TAG, "Tap stage: $stage")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_STAGE", t)
        }
    }

    private fun resetStageCueChoreography() {
        cancelStageCueChoreography()
        stageCuesSeen.clear()
        val now = SystemClock.elapsedRealtime()
        lastStageCueAtMs = now
        nextStageCueAtMs = now + STAGE_CUE_LEAD_MS
    }

    private fun cancelStageCueChoreography() {
        stageCueQueue.clear()
        stageCueScheduled = false
        landedScheduled = false
        mainHandler.removeCallbacks(stageCueDrainRunnable)
        mainHandler.removeCallbacks(landedFlashRunnable)
        stopGmsHapticDamper("stage cues cleared")
    }

    private fun enqueueStageCue(rawStage: String) {
        if (flowCancelledForTap) return
        val stage = rawStage.trim().lowercase()
        if (stage.isEmpty() || !config.enabled) return
        if (!config.tapSounds || stage !in BUILDUP_STAGE_ORDER) {
            sendTapStageBroadcast(stage)
            return
        }
        if (!stageCuesSeen.add(stage)) return
        stageCueQueue.addLast(stage)
        drainStageCues()
    }

    private fun drainStageCues() {
        if (stageCueQueue.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextStageCueAtMs) {
            if (!stageCueScheduled) {
                stageCueScheduled = true
                mainHandler.postDelayed(
                    stageCueDrainRunnable,
                    (nextStageCueAtMs - now).coerceAtLeast(10L)
                )
            }
            return
        }
        val stage = stageCueQueue.removeFirst()
        lastStageCueAtMs = now
        nextStageCueAtMs = now + STAGE_CUE_GAP_MS
        sendTapStageBroadcast(stage)
        playStageSound(stage)
        if (stageCueQueue.isNotEmpty()) {
            stageCueScheduled = true
            mainHandler.postDelayed(stageCueDrainRunnable, STAGE_CUE_GAP_MS)
        }
    }

    private fun notifyTapEnded() {
        if (flowCancelledForTap) {
            module.log(Log.INFO, TAG, "Skipping TAP_ENDED after picker back cancellation")
            return
        }
        val ctx = nfcContext ?: return
        val now = SystemClock.elapsedRealtime()
        lastFailureAtMs = now
        lastFailureCooldownMs = cooldownForFailure("not_completed")
        playFailureFeedback("not_completed")
        try {
            ctx.sendBroadcast(Intent(ACTION_TAP_ENDED).setPackage(TSM_PACKAGE))
            module.log(Log.INFO, TAG, "Sent TAP_ENDED to $TSM_PACKAGE")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_ENDED", t)
        }
        startWalletFailureSuppression(ctx, now, lastFailureCooldownMs)
    }

    private fun startWalletFailureSuppression(ctx: Context, failureAt: Long, cooldownMs: Long) {
        val suppressUntil = failureAt + cooldownMs
        for (delay in WALLET_SUPPRESS_REBROADCAST_MS) {
            if (delay > cooldownMs) continue
            if (delay == 0L) {
                sendWalletFailureSuppression(ctx, suppressUntil)
            } else {
                mainHandler.postDelayed({
                    if (config.enabled) sendWalletFailureSuppression(ctx, suppressUntil)
                }, delay)
            }
        }
    }

    private fun notifyTapFailed(reason: String, amountText: String?) {
        if (flowCancelledForTap) {
            module.log(Log.INFO, TAG, "Skipping TAP_FAILED ($reason) after picker back cancellation")
            return
        }
        val ctx = nfcContext ?: return
        val now = SystemClock.elapsedRealtime()
        lastFailureAtMs = now
        lastFailureCooldownMs = cooldownForFailure(reason)
        try {
            val intent = Intent(ACTION_TAP_FAILED).setPackage(TSM_PACKAGE)
                .putExtra(EXTRA_REASON, reason)
            if (!amountText.isNullOrBlank()) {
                intent.putExtra(EXTRA_AMOUNT, amountText)
            }
            ctx.sendBroadcast(intent)
            module.log(Log.INFO, TAG, "Sent TAP_FAILED to $TSM_PACKAGE (reason=$reason, amount=$amountText)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send TAP_FAILED", t)
        }
        startWalletFailureSuppression(ctx, now, lastFailureCooldownMs)
    }

    private fun sendWalletFailureSuppression(ctx: Context, untilMs: Long) {
        try {
            val intent = Intent(ACTION_SUPPRESS_WALLET_UI)
                .setPackage(WALLET_PACKAGE)
                .putExtra(EXTRA_SUPPRESS_UNTIL_MS, untilMs)
            ctx.sendBroadcast(intent)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send SUPPRESS_WALLET_UI", t)
        }
    }

    private fun notifyTapSuccess(amountText: String?) {
        val ctx = nfcContext ?: return
        val successAt = SystemClock.elapsedRealtime()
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
        for (delay in WALLET_SUCCESS_REBROADCAST_MS) {
            if (delay == 0L) {
                sendWalletPaymentSuccess(ctx, successAt)
            } else {
                mainHandler.postDelayed({
                    if (config.enabled) sendWalletPaymentSuccess(ctx, successAt)
                }, delay)
            }
        }
    }

    private fun sendWalletPaymentSuccess(ctx: Context, successAt: Long) {
        try {
            ctx.sendBroadcast(
                Intent(ACTION_WALLET_PAYMENT_SUCCESS)
                    .setPackage(WALLET_PACKAGE)
                    .putExtra(EXTRA_SUCCESS_AT_MS, successAt)
            )
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to send WALLET_PAYMENT_SUCCESS", t)
        }
    }


    fun installWalletHooks(classLoader: ClassLoader) {
        try {
            val appClass = classLoader.loadClass("android.app.Application")
            val onCreate = appClass.getDeclaredMethod("onCreate")
            module.hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val ctx = chain.thisObject as? Context
                if (ctx != null) {
                    registerWalletSuppressReceiver(ctx)
                }
                result
            }
            module.log(Log.INFO, TAG, "Hooked Wallet Application.onCreate for failure suppression receiver")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Failed to hook Wallet Application.onCreate", t)
        }
        try {
            val at = classLoader.loadClass("android.app.ActivityThread")
            val current = at.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null)
            (current as? Context)?.let { registerWalletSuppressReceiver(it) }
        } catch (_: Throwable) {
        }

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
                    if (method.name == "onCreate") {
                        registerWalletSuppressReceiver(activity.applicationContext ?: activity)
                    }
                    presentationActivity = WeakReference(activity)
                    if (method.name == "onCreate") {
                        biometricRequested = false
                        walletMainHandler.removeCallbacks(authFallbackFinishRunnable)
                    }
                    if (isWalletFailureSuppressed()) {
                        keyguardUnlockPending = false
                        walletStartedLocked = false
                        walletMainHandler.removeCallbacks(concealLoopRunnable)
                        walletMainHandler.removeCallbacks(hidePresentationRunnable)
                        walletMainHandler.removeCallbacks(keyguardUnlockWatchRunnable)
                        walletMainHandler.removeCallbacks(authFallbackFinishRunnable)
                        concealPresentationContent()
                        module.log(Log.INFO, TAG, "Wallet activity started during failure hold; hiding and finishing immediately")
                        finishPresentationActivity(activity)
                        return@intercept result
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

    private fun wrapBiometricCallback(
        original: BiometricPrompt.AuthenticationCallback
    ): BiometricPrompt.AuthenticationCallback {
        return object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                handleWalletBiometricFinished(true)
                try {
                    original.onAuthenticationSucceeded(result)
                } catch (_: Throwable) {
                }
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                handleWalletBiometricFinished(false)
                try {
                    original.onAuthenticationError(errorCode, errString)
                } catch (_: Throwable) {
                }
            }

            override fun onAuthenticationFailed() {
                try {
                    original.onAuthenticationFailed()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handleWalletBiometricFinished(success: Boolean) {
        if (!config.enabled || !config.hideWalletUi) return
        biometricRequested = false
        walletMainHandler.removeCallbacks(authFallbackFinishRunnable)
        val activity = presentationActivity?.get()
        module.log(Log.INFO, TAG, "Wallet biometric finished (success=$success); scheduling Wallet hide")
        if (activity != null && !activity.isFinishing) {
            concealPresentationContent()
            walletMainHandler.removeCallbacks(hidePresentationRunnable)
            walletMainHandler.postDelayed(hidePresentationRunnable, HIDE_DELAY_MS)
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
                    if (className == "android.hardware.biometrics.BiometricPrompt") {
                        val cbIndex = method.parameterTypes.indexOfFirst {
                            BiometricPrompt.AuthenticationCallback::class.java.isAssignableFrom(it)
                        }
                        if (cbIndex >= 0) {
                            val original = chain.getArg(cbIndex) as? BiometricPrompt.AuthenticationCallback
                            if (original != null) {
                                val args = Array<Any?>(method.parameterTypes.size) { chain.getArg(it) }
                                args[cbIndex] = wrapBiometricCallback(original)
                                return@intercept chain.proceed(args)
                            }
                        }
                    }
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
                if (isInFailureCooldown()) {
                    module.log(Log.INFO, TAG, "Blocking HCE APDU during failure hold (len=${apdu?.size ?: 0})")
                    return@intercept null
                }
                if (apdu != null) {
                    sessionHadApdu = true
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
                    if (!config.enabled) {
                        synchronized(sessionLock) {
                            parser.reset()
                            pendingRequests.clear()
                            tapEndToken++
                            deactivateToken++
                        }
                        tapActive = false
                        tapSucceeded = false
                        tapFailed = false
                        sessionOpen = false
                        sessionHadApdu = false
                        lastDeactivationAtMs = 0L
                        blockHceAfterSuccess = false
                        return@intercept chain.proceed()
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (isInFailureCooldown(now)) {
                        synchronized(sessionLock) {
                            parser.reset()
                            pendingRequests.clear()
                            deactivateToken++
                        }
                        tapActive = false
                        tapSucceeded = false
                        tapFailed = true
                        sessionOpen = false
                        sessionHadApdu = false
                        lastDeactivationAtMs = 0L
                        blockHceAfterSuccess = false
                        module.log(
                            Log.INFO,
                            TAG,
                            "Ignoring HCE reactivation ${now - lastFailureAtMs}ms after failure (failure hold)"
                        )
                        return@intercept chain.proceed()
                    }
                    val successAge = if (lastSuccessAtMs != 0L) now - lastSuccessAtMs else Long.MAX_VALUE
                    if (successAge in 0..HCE_BLOCK_AFTER_SUCCESS_MS) {
                        synchronized(sessionLock) {
                            parser.reset()
                            pendingRequests.clear()
                            deactivateToken++
                        }
                        tapSucceeded = true
                        sessionOpen = false
                        blockHceAfterSuccess = true
                        module.log(Log.INFO, TAG, "Blocking new HCE session ${successAge}ms after success")
                        return@intercept chain.proceed()
                    }
                    if (sessionOpen && !tapSucceeded && !tapFailed) {
                        val gap = if (lastDeactivationAtMs != 0L) now - lastDeactivationAtMs else 0L
                        synchronized(sessionLock) {
                            pendingRequests.clear()
                            tapEndToken++
                            deactivateToken++
                        }
                        tapActive = true
                        lastDeactivationAtMs = 0L
                        blockHceAfterSuccess = false
                        startGmsHapticDamper(
                            "tap resumed",
                            GMS_DAMPER_FLOW_WINDOW_MS
                        )
                        module.log(
                            Log.INFO,
                            TAG,
                            "Resuming HCE tap session after ${gap}ms flap (active=$tapActive, hadApdu=$sessionHadApdu)"
                        )
                        return@intercept chain.proceed()
                    }
                    val activationToken: Int
                    synchronized(sessionLock) {
                        parser.reset()
                        pendingRequests.clear()
                        tapEndToken++
                        activationToken = tapEndToken
                        deactivateToken++
                    }
                    blockHceAfterSuccess = false
                    tapActive = true
                    tapSucceeded = false
                    tapFailed = false
                    sessionOpen = true
                    sessionHadApdu = false
                    lastDeactivationAtMs = 0L
                    if (config.autoOpenPicker) {
                        openMiWalletPicker("tap started")
                    }
                    flowCancelledForTap = false
                    mainHandler.post {
                        resetStageCueChoreography()
                        startGmsHapticDamper(
                            "tap started",
                            GMS_DAMPER_FLOW_WINDOW_MS,
                            fastWindowMs = GMS_HAPTIC_DAMPER_FAST_WINDOW_MS
                        )
                    }
                    notifyTapStarted()
                    if (config.tapSounds) playPayingSound()
                    mainHandler.postDelayed({
                        val sameActivation = synchronized(sessionLock) { tapEndToken == activationToken }
                        if (sameActivation && tapActive && sessionOpen && config.enabled &&
                            !tapSucceeded && !tapFailed && !isInFailureCooldown()
                        ) {
                            notifyTapStarted()
                        }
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
                            deactivateToken++
                        }
                        tapActive = false
                        tapSucceeded = false
                        tapFailed = false
                        sessionOpen = false
                        sessionHadApdu = false
                        lastDeactivationAtMs = 0L
                        blockHceAfterSuccess = false
                        return@intercept chain.proceed()
                    }
                    val succeeded = tapSucceeded
                    val failed = tapFailed
                    tapActive = false
                    blockHceAfterSuccess = false
                    if (succeeded || failed) {
                        val summary = synchronized(sessionLock) {
                            pendingRequests.clear()
                            deactivateToken++
                            parser.finishAndReset("HCE target")
                        }
                        if (summary != null) {
                            module.log(Log.INFO, PARSER_TAG, summary.summary)
                        }
                        sessionOpen = false
                        sessionHadApdu = false
                        lastDeactivationAtMs = 0L
                        if (succeeded) {
                            module.log(Log.INFO, TAG, "Tap deactivated after successful payment; not sending TAP_ENDED")
                        } else {
                            module.log(Log.INFO, TAG, "Tap deactivated after failure; not sending TAP_ENDED")
                        }
                        return@intercept chain.proceed()
                    }
                    synchronized(sessionLock) {
                        pendingRequests.clear()
                    }
                    val now = SystemClock.elapsedRealtime()
                    lastDeactivationAtMs = now
                    val token = synchronized(sessionLock) {
                        deactivateToken++
                        deactivateToken
                    }
                    module.log(
                        Log.INFO,
                        TAG,
                        "HCE deactivated without outcome; waiting ${DEACTIVATE_FINALIZE_GRACE_MS}ms for reactivation " +
                            "(hadApdu=$sessionHadApdu)"
                    )
                    startGmsHapticDamper(
                        "tap pulled away",
                        GMS_DAMPER_PULL_AWAY_WINDOW_MS,
                        initialDelayMs = GMS_HAPTIC_DAMPER_DELAY_MS,
                        fastWindowMs = GMS_HAPTIC_DAMPER_FAST_WINDOW_MS
                    )
                    mainHandler.postDelayed({
                        val shouldFinalize = synchronized(sessionLock) {
                            deactivateToken == token && !tapActive && sessionOpen && config.enabled &&
                                !tapSucceeded && !tapFailed
                        }
                        if (!shouldFinalize) {
                            module.log(Log.INFO, TAG, "Skipping tap finalize; session continued")
                            return@postDelayed
                        }
                        val summary = synchronized(sessionLock) {
                            pendingRequests.clear()
                            parser.finishAndReset("HCE target")
                        }
                        if (summary != null) {
                            module.log(Log.INFO, PARSER_TAG, summary.summary)
                        }
                        tapActive = false
                        sessionOpen = false
                        sessionHadApdu = false
                        lastDeactivationAtMs = 0L
                        val succeededNow = tapSucceeded
                        val failedNow = tapFailed
                        if (succeededNow) {
                            module.log(Log.INFO, TAG, "Tap finalized after successful payment; not sending TAP_ENDED")
                        } else if (failedNow) {
                            module.log(Log.INFO, TAG, "Tap finalized after failure; not sending TAP_ENDED")
                        } else {
                            module.log(Log.INFO, TAG, "Tap finalized without payment; sending TAP_ENDED")
                            notifyTapEnded()
                        }
                    }, DEACTIVATE_FINALIZE_GRACE_MS)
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
                            if (!alive) {
                                stopGmsHapticDamper("picker closed")
                            }
                            return
                        }
                        if (intent?.action == ACTION_TAP_CANCELLED) {
                            cancelTapFlowFromPicker()
                            return
                        }
                        if (intent?.action == ACTION_PREVIEW_OPEN) {
                            module.log(Log.INFO, PARSER_TAG, "Preview open requested")
                            openMiWalletPicker("preview open")
                            return
                        }
                        if (intent?.action != ACTION_PREVIEW_SOUND) return
                        flowCancelledForTap = false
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
                    addAction(ACTION_TAP_CANCELLED)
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

    private fun cancelTapFlowFromPicker() {
        flowCancelledForTap = true
        cancelStageCueChoreography()
        SynthSounds.stopAllImmediately()
        module.log(Log.INFO, TAG, "Tap flow cancelled from picker; stopped audio and queued cues")
    }

    private fun playStageSound(stage: String) {
        if (flowCancelledForTap) return
        if (!config.enabled || !config.tapSounds) return
        SynthSounds.setPulseBedStage(stage)
        val name = when (stage.lowercase()) {
            "reading" -> "stage_reading"
            "processing" -> "stage_processing"
            "authorizing" -> "stage_authorizing"
            else -> return
        }
        val ok = SynthSounds.play(name, volume = STAGE_SOUND_VOLUME)
        module.log(Log.INFO, PARSER_TAG, if (ok) "Synth sound: $name" else "Synth sound failed: $name")
        if (ok) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastStageHapticAtMs >= STAGE_HAPTIC_DEBOUNCE_MS) {
                lastStageHapticAtMs = now
                playSoundHaptic(nfcContext, name)
            } else {
                module.log(Log.INFO, PARSER_TAG, "Skipping stage haptic (debounced)")
            }
        }
    }

    private fun playPayingSound() {
        if (flowCancelledForTap) return
        if (!config.enabled || !config.tapSounds) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSuccessAtMs < PAYING_SOUND_AFTER_SUCCESS_SUPPRESS_MS) {
            module.log(Log.INFO, PARSER_TAG, "Skipping paying sound right after success")
            return
        }
        if (now - lastPayingSoundAtMs < PAYING_SOUND_DEBOUNCE_MS) return
        lastPayingSoundAtMs = now
        val ok = SynthSounds.play("paid", volume = CONNECTING_SOUND_VOLUME) {
            playSoundHaptic(nfcContext, "paid")
        }
        module.log(Log.INFO, PARSER_TAG, if (ok) "Synth sound: paid" else "Synth sound failed: paid")
        if (ok) {
            SynthSounds.startPulseBed("connecting")
            module.log(Log.INFO, PARSER_TAG, "Started soft pulse bed")
        }
    }

    private fun playFailureFeedback(reason: String) {
        if (flowCancelledForTap) {
            SynthSounds.stopAllImmediately()
            return
        }
        cancelStageCueChoreography()
        SynthSounds.stopPulseBed()
        if (!config.enabled || !config.tapSounds) return
        val name = if (reason.equals("declined", ignoreCase = true)) "declined" else "not_completed"
        val windowMs = if (reason.equals("declined", ignoreCase = true)) {
            GMS_DAMPER_DECLINED_WINDOW_MS
        } else {
            GMS_DAMPER_INCOMPLETE_WINDOW_MS
        }
        startGmsHapticDamper("failure:$reason", windowMs)
        val ok = SynthSounds.play(name) { playSoundHaptic(nfcContext, name) }
        module.log(Log.INFO, PARSER_TAG, if (ok) "Synth sound: $name" else "Synth sound failed: $name")
    }

    private fun playSoundHaptic(context: Context?, name: String) {
        if (context == null || !config.enabled || !config.tapSounds) return
        val waveform = SynthSounds.hapticWaveform(name) ?: return
        try {
            val vibrator = vibratorFor(context)
            if (vibrator == null || !vibrator.hasVibrator()) return
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(waveform.first, waveform.second, -1)
            } else {
                VibrationEffect.createWaveform(waveform.first, -1)
            }
            val durationMs = waveform.first.sum()
            synchronized(gmsDamperLock) {
                ownHapticBusyUntilMs = maxOf(
                    ownHapticBusyUntilMs,
                    SystemClock.elapsedRealtime() + durationMs + OWN_HAPTIC_TAIL_MARGIN_MS
                )
                // The repeating damper would cause our own non-repeating haptic to be
                // ignored_for_ongoing, so stop it before firing ours; the damper poller
                // restarts it as soon as our haptic is done.
                if (gmsDamperVibrationActive) {
                    gmsDamperVibrationActive = false
                    try {
                        vibrator.cancel()
                    } catch (_: Throwable) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val attrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                        .build()
                    vibrator.vibrate(effect, attrs)
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(effect)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, PARSER_TAG, "Haptic failed for $name", t)
        }
    }

    private fun playTapFeedback() {
        if (flowCancelledForTap) {
            SynthSounds.stopAllImmediately()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (!config.enabled || !config.tapSounds) {
            SynthSounds.stopPulseBed()
            return
        }
        startGmsHapticDamper("paid", GMS_DAMPER_SUCCESS_WINDOW_MS)
        val fastBuildup = config.tapAnimation && isFastBuildup(now)
        if (fastBuildup) {
            ensureBuildUpStagesQueued()
            drainStageCues()
            mainHandler.removeCallbacks(landedFlashRunnable)
            landedScheduled = true
            mainHandler.postDelayed(landedFlashRunnable, SUCCESS_FLASH_SYNC_MS)
            module.log(
                Log.INFO,
                PARSER_TAG,
                "Fast build-up active; landed chord synced to flash (+${SUCCESS_FLASH_SYNC_MS}ms)"
            )
        } else {
            playLandedNow()
        }
    }

    private fun isFastBuildup(now: Long): Boolean {
        if (stageCueScheduled || stageCueQueue.isNotEmpty()) return true
        val last = lastStageCueAtMs
        return last != 0L && now - last in 0..FAST_BUILDUP_WINDOW_MS
    }

    private fun ensureBuildUpStagesQueued() {
        if (!config.tapSounds) return
        for (stage in BUILDUP_STAGE_ORDER) {
            if (stageCuesSeen.add(stage)) {
                stageCueQueue.addLast(stage)
            }
        }
    }

    private fun playLandedNow() {
        if (flowCancelledForTap) return
        mainHandler.removeCallbacks(landedFlashRunnable)
        landedScheduled = false
        SynthSounds.stopPulseBed()
        if (!config.enabled || !config.tapSounds) return
        val ctx = nfcContext ?: return
        val played = SynthSounds.play("landed", volume = SUCCESS_SOUND_VOLUME) {
            playSoundHaptic(ctx, "landed")
        }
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
        private const val PICKER_IDLE_NOTICE_TEXT = "Hold phone near the reader"
        private const val ACTION_TAP_SUCCESS = "com.puhboo.mipayhce.ACTION_TAP_SUCCESS"
        private const val ACTION_TAP_STARTED = "com.puhboo.mipayhce.ACTION_TAP_STARTED"
        private const val ACTION_TAP_STAGE = "com.puhboo.mipayhce.ACTION_TAP_STAGE"
        private const val ACTION_TAP_ENDED = "com.puhboo.mipayhce.ACTION_TAP_ENDED"
        private const val ACTION_TAP_FAILED = "com.puhboo.mipayhce.ACTION_TAP_FAILED"
        private const val ACTION_TAP_CANCELLED = "com.puhboo.mipayhce.ACTION_TAP_CANCELLED"
        private const val ACTION_PREVIEW_ANIM = "com.puhboo.mipayhce.PREVIEW_ANIM"
        private const val RF_ON_ACTION = "com.miui.nfc.action.RF_ON"
        private const val ACTION_PREVIEW_SOUND = "com.puhboo.mipayhce.PREVIEW_SOUND"
        private const val EXTRA_AMOUNT = "amount"
        private const val EXTRA_REASON = "reason"
        private const val EXTRA_STAGE = "stage"
        private const val PICKER_CLOSE_DELAY_MS = 1520L
        private const val FAILURE_HOLD_MS = 4500L
        private const val FAILURE_COOLDOWN_MS = 5000L
        private const val FAILURE_SIGNAL_GRACE_MS = 250L
        private const val WALLET_PACKAGE = "com.google.android.apps.walletnfcrel"
        private val WALLET_SUPPRESS_REBROADCAST_MS = longArrayOf(0L, 300L, 800L, 1600L, 2800L, 4000L)
        private val WALLET_SUCCESS_REBROADCAST_MS = longArrayOf(0L, 300L, 800L, 1600L, 2800L)
        private const val WALLET_FINISH_AFTER_SUCCESS_MS = 3_200L
        private const val WALLET_HIDE_AFTER_ISLAND_POSTED_MS = 400L
        private const val WALLET_MIN_POST_SUCCESS_HIDE_MS = 350L
        private const val WALLET_SUCCESS_WINDOW_MS = 15_000L
        private const val SUCCESS_ANIMATION_MS = 1340L
        private const val NATIVE_SWIPE_SUPPRESS_WINDOW_MS = 12_000L
        private const val PICKER_SETTLE_MS = 250L
        private const val ISLAND_MAX_PICKER_WAIT_MS = 6_000L
        private const val PAYING_SOUND_DEBOUNCE_MS = 500L
        private const val STAGE_CUE_LEAD_MS = 160L
        private const val STAGE_CUE_GAP_MS = 130L
        private const val FAST_BUILDUP_WINDOW_MS = 700L
        private const val SUCCESS_FLASH_SYNC_MS = 630L
        private val BUILDUP_STAGE_ORDER = arrayOf("reading", "processing", "authorizing")
        private const val STAGE_SOUND_VOLUME = 0.42f
        private const val CONNECTING_SOUND_VOLUME = 0.5f
        private const val SUCCESS_SOUND_VOLUME = 0.68f
        private const val STAGE_HAPTIC_DEBOUNCE_MS = 80L
        private const val SUCCESS_END_GUARD_MS = 3_000L
        private const val SUCCESS_TAIL_MS = 1_500L
        private const val HCE_BLOCK_AFTER_SUCCESS_MS = 3_000L
        private const val NOTICE_GUARD_INTERVAL_MS = 100L
        private const val DEACTIVATE_FINALIZE_GRACE_MS = 1_500L
        private const val GMS_HAPTIC_DAMPER_DELAY_MS = 80L
        private const val GMS_HAPTIC_DAMPER_CYCLE_MS = 1_000L
        private const val GMS_HAPTIC_DAMPER_FAST_INTERVAL_MS = 50L
        private const val GMS_HAPTIC_DAMPER_SLOW_INTERVAL_MS = 80L
        private const val GMS_HAPTIC_DAMPER_REASSERT_MS = 500L
        private const val GMS_HAPTIC_DAMPER_RESUME_MS = 8L
        private const val GMS_HAPTIC_DAMPER_FAST_WINDOW_MS = 1_500L
        private const val OWN_HAPTIC_TAIL_MARGIN_MS = 12L
        private const val GMS_DAMPER_FLOW_WINDOW_MS = 20_000L
        private const val GMS_DAMPER_SUCCESS_WINDOW_MS = 2_800L
        private const val GMS_DAMPER_DECLINED_WINDOW_MS = 3_200L
        private const val GMS_DAMPER_INCOMPLETE_WINDOW_MS = 5_200L
        private const val GMS_DAMPER_PULL_AWAY_WINDOW_MS = 6_500L
        private const val PULL_AWAY_RETRY_COOLDOWN_MS = 1_500L
        private const val PULL_AWAY_INTERRUPT_AFTER_MS = 1_200L
        private const val NATIVE_RF_ON_DELAY_MS = 100L
        private const val NATIVE_NOTIFICATION_WINDOW_MS = 10_000L
        private const val GATE_ALLOW_AFTER_SUCCESS_MS = 3_000L
        private const val ISLAND_DELAY_AFTER_SUCCESS_MS = 1650L
        private const val SIMPLE_SWIPE_NOTIFICATION_ID = 10
        private const val PAYING_SOUND_AFTER_SUCCESS_SUPPRESS_MS = 2_500L
        private const val DECODE_LOG_FILE_NAME = "wallethush-decode.log"
        private const val DECODE_LOG_BACKUP_NAME = "wallethush-decode.prev.log"
        private const val DECODE_LOG_MAX_BYTES = 512L * 1024L

        private const val ACTION_PREVIEW_OPEN = "com.puhboo.mipayhce.PREVIEW_OPEN"
        private const val ACTION_PICKER_STATE = "com.puhboo.mipayhce.PICKER_STATE"
        private const val ACTION_SUPPRESS_WALLET_UI = "com.puhboo.mipayhce.SUPPRESS_WALLET_UI"
        private const val ACTION_WALLET_PAYMENT_SUCCESS = "com.puhboo.mipayhce.WALLET_PAYMENT_SUCCESS"
        private const val ACTION_WALLET_ISLAND_POSTED = "com.puhboo.mipayhce.WALLET_ISLAND_POSTED"
        private const val EXTRA_SUPPRESS_UNTIL_MS = "suppressUntilMs"
        private const val EXTRA_SUCCESS_AT_MS = "successAtMs"
        private const val NATIVE_CLOSE_FALLBACK_MS = 1800L

        private const val CONCEAL_LOOP_INTERVAL_MS = 50L
        private const val AMOUNT_INJECTION_WINDOW_MS = 15_000L
        private const val PRESENTATION_MODE_CLASS =
            "com.google.android.apps.wallet.pmode.PresentationModeActivity"
    }
}
