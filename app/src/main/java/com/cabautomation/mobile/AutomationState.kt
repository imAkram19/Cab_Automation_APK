package com.cabautomation.mobile

import android.content.Context
import android.content.Intent

/**
 * Pure JVM state machine for dual 3-text / 3-image limits, image arming window,
 * and progressive buzzer level tracking.
 */
class ReplySessionTracker(
    maxTexts: Int = Prefs.DEFAULT_MAX_TEXTS,
    maxImages: Int = Prefs.DEFAULT_MAX_IMAGES
) {
    var remainingTexts: Int = maxTexts
        private set
    var remainingImages: Int = maxImages
        private set
    var armedUntilMs: Long = 0L
        private set
    var buzzerActive: Boolean = false
        private set
    var buzzerLevel: Int = 0
        private set

    fun reset(maxTexts: Int, maxImages: Int) {
        remainingTexts = maxTexts
        remainingImages = maxImages
        armedUntilMs = 0L
    }

    fun isArmed(nowMs: Long): Boolean = nowMs <= armedUntilMs && remainingImages > 0

    /**
     * Records a matching incoming text message.
     * Always refreshes the follow-up image window; consumes one text quota if available.
     * Returns true if a text reply should be sent.
     */
    fun onTextMatch(nowMs: Long, windowSec: Int): Boolean {
        armedUntilMs = nowMs + windowSec * 1000L
        if (remainingTexts > 0) {
            remainingTexts--
            return true
        }
        return false
    }

    /**
     * Rolls back one text quota if the accessibility send action failed.
     */
    fun rollbackTextReply() {
        remainingTexts++
    }

    /**
     * Checks if an incoming image can be replied to right now, and consumes one image quota.
     */
    fun tryConsumeImageReply(nowMs: Long): Boolean {
        if (!isArmed(nowMs)) return false
        remainingImages--
        if (remainingImages <= 0) {
            armedUntilMs = 0L
        }
        return true
    }

    /**
     * Rolls back one image quota if the accessibility send action failed.
     */
    fun rollbackImageReply(nowMs: Long, windowSec: Int) {
        remainingImages++
        if (armedUntilMs <= nowMs) {
            armedUntilMs = nowMs + windowSec * 1000L
        }
    }

    fun triggerOrEscalateBuzzer(): Int {
        buzzerActive = true
        buzzerLevel++
        return buzzerLevel
    }

    fun stopBuzzer() {
        buzzerActive = false
        buzzerLevel = 0
    }
}

/**
 * Prevents the same incoming row from re-triggering while waiting for WhatsApp
 * to insert our outgoing reply bubble below it, while allowing instant 0ms
 * follow-up replies as soon as the outgoing bubble renders.
 */
class OutgoingBubbleGate(private val timeoutMs: Long = 1500L) {
    private var waitingSinceMs: Long = 0L
    private var baselineOutgoingIdx: Int = -1

    fun markReplyDispatched(nowMs: Long, currentLastOutgoingIdx: Int) {
        waitingSinceMs = nowMs
        baselineOutgoingIdx = currentLastOutgoingIdx
    }

    fun onChatScanned(nowMs: Long, lastOutgoingIdx: Int, childCount: Int) {
        if (waitingSinceMs == 0L) return
        val outgoingRenderedAtBottom = lastOutgoingIdx >= 0 &&
            (lastOutgoingIdx == childCount - 1 || lastOutgoingIdx > baselineOutgoingIdx)
        if (outgoingRenderedAtBottom || (nowMs - waitingSinceMs) >= timeoutMs) {
            waitingSinceMs = 0L
        }
    }

    fun isWaiting(nowMs: Long): Boolean {
        if (waitingSinceMs == 0L) return false
        if ((nowMs - waitingSinceMs) >= timeoutMs) {
            waitingSinceMs = 0L
            return false
        }
        return true
    }

    fun reset() {
        waitingSinceMs = 0L
        baselineOutgoingIdx = -1
    }
}

/**
 * Process-wide runtime state shared between WhatsAppAccessibilityService,
 * OverlayService, BuzzerController, and MainActivity.
 */
object AutomationState {
    private val tracker = ReplySessionTracker()

    @Volatile
    private var initialized = false

    @Volatile
    var overlayRunning: Boolean = false
        private set

    @Volatile
    var needsReseed: Boolean = false
        private set

    @Synchronized
    fun ensureInitialized(ctx: Context) {
        if (!initialized) {
            tracker.reset(Prefs.getMaxTexts(ctx), Prefs.getMaxImages(ctx))
            initialized = true
        }
    }

    @Synchronized
    fun resetCounters(ctx: Context) {
        tracker.reset(Prefs.getMaxTexts(ctx), Prefs.getMaxImages(ctx))
        initialized = true
        needsReseed = true
        Prefs.appendLog(ctx, "Counters reset (${tracker.remainingTexts}T / ${tracker.remainingImages}I)")
        notifyStateChanged(ctx)
    }

    @Synchronized
    fun onTextMatch(ctx: Context, nowMs: Long, windowSec: Int): Boolean {
        ensureInitialized(ctx)
        val shouldSend = tracker.onTextMatch(nowMs, windowSec)
        notifyStateChanged(ctx)
        return shouldSend
    }

    @Synchronized
    fun rollbackTextReply(ctx: Context) {
        tracker.rollbackTextReply()
        notifyStateChanged(ctx)
    }

    @Synchronized
    fun isArmed(ctx: Context, nowMs: Long): Boolean {
        ensureInitialized(ctx)
        return tracker.isArmed(nowMs)
    }

    @Synchronized
    fun tryConsumeImageReply(ctx: Context, nowMs: Long): Boolean {
        ensureInitialized(ctx)
        val consumed = tracker.tryConsumeImageReply(nowMs)
        if (consumed) {
            notifyStateChanged(ctx)
        }
        return consumed
    }

    @Synchronized
    fun rollbackImageReply(ctx: Context, nowMs: Long, windowSec: Int) {
        tracker.rollbackImageReply(nowMs, windowSec)
        notifyStateChanged(ctx)
    }

    @Synchronized
    fun triggerOrEscalateBuzzer(ctx: Context): Int {
        val level = tracker.triggerOrEscalateBuzzer()
        notifyStateChanged(ctx)
        return level
    }

    @Synchronized
    fun stopBuzzer(ctx: Context) {
        tracker.stopBuzzer()
        notifyStateChanged(ctx)
    }

    @Synchronized
    fun consumeReseedFlag(): Boolean {
        val flag = needsReseed
        needsReseed = false
        return flag
    }

    @Synchronized
    fun setOverlayRunning(ctx: Context, running: Boolean) {
        overlayRunning = running
        notifyStateChanged(ctx)
    }

    @Synchronized
    fun snapshot(): Snapshot {
        return Snapshot(
            remainingTexts = tracker.remainingTexts,
            remainingImages = tracker.remainingImages,
            armedUntilMs = tracker.armedUntilMs,
            buzzerActive = tracker.buzzerActive,
            buzzerLevel = tracker.buzzerLevel,
            overlayRunning = overlayRunning
        )
    }

    fun notifyStateChanged(ctx: Context) {
        ctx.sendBroadcast(Intent(Prefs.ACTION_STATE_UPDATED).setPackage(ctx.packageName))
    }

    data class Snapshot(
        val remainingTexts: Int,
        val remainingImages: Int,
        val armedUntilMs: Long,
        val buzzerActive: Boolean,
        val buzzerLevel: Int,
        val overlayRunning: Boolean
    ) {
        fun isArmed(nowMs: Long = System.currentTimeMillis()): Boolean =
            nowMs <= armedUntilMs && remainingImages > 0
    }
}
