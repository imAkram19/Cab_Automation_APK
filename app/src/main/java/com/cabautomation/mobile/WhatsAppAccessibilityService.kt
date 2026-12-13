package com.cabautomation.mobile

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WhatsAppAccessibilityService : AccessibilityService() {

    private var activeChatSeeded = false
    private var lastChatTitle = ""
    private val seededTextKeys = LinkedHashSet<String>()
    private val seededImageKeys = LinkedHashSet<String>()
    private val outgoingGate = OutgoingBubbleGate(timeoutMs = 1500L)

    private var lastPreloadMs = 0L
    private var lastSendCompletedMs = 0L
    private var awaitingClearAfterSend = false
    private var isPreloaded = false
    private var cachedSendNode: AccessibilityNodeInfo? = null
    private var sendInFlight = false

    // Cached settings to avoid SharedPreferences reads on every event
    private var cachedEnabled = true
    private var cachedGroup = Prefs.DEFAULT_GROUP
    private var cachedReply = Prefs.DEFAULT_REPLY
    private var cachedKeywords: List<String> = emptyList()
    private var cachedWindowSec = 60
    private var cachedMaxTexts = Prefs.DEFAULT_MAX_TEXTS
    private var cachedMaxImages = Prefs.DEFAULT_MAX_IMAGES
    private var lastPrefsRefreshMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val reloadRunnables = mutableListOf<Runnable>()
    private val sendRetryRunnables = mutableListOf<Runnable>()

    private fun refreshPrefsIfNeeded(now: Long, force: Boolean = false) {
        if (!force && now - lastPrefsRefreshMs < 1500L && cachedKeywords.isNotEmpty()) return
        lastPrefsRefreshMs = now
        cachedEnabled = Prefs.isEnabled(this)
        cachedGroup = Prefs.getGroupName(this)
        cachedReply = Prefs.getReplyText(this)
        cachedKeywords = Prefs.getKeywords(this)
        cachedWindowSec = Prefs.getWindowSec(this)
        cachedMaxTexts = Prefs.getMaxTexts(this)
        cachedMaxImages = Prefs.getMaxImages(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        AutomationState.ensureInitialized(this)
        refreshPrefsIfNeeded(System.currentTimeMillis(), force = true)
        Prefs.appendLog(this, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        val reseedRequested = AutomationState.consumeReseedFlag()
        refreshPrefsIfNeeded(now, force = reseedRequested)
        if (!cachedEnabled) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != "com.whatsapp") return

        val chatTitle = findChatTitle(root)
        if (chatTitle.isEmpty() || !chatTitle.contains(cachedGroup, ignoreCase = true)) {
            if (activeChatSeeded) {
                resetChatSession()
            }
            return
        }

        if (!activeChatSeeded || lastChatTitle != chatTitle || reseedRequested) {
            seedVisibleHistory(root, chatTitle)
            return
        }

        if (!isPreloaded && !sendInFlight) {
            preloadReply(root, cachedReply)
        }

        val listNode = findChatListNode(root) ?: return
        val childCount = listNode.childCount
        if (childCount == 0) return

        val startIdx = maxOf(0, childCount - 4)

        // Find the bottom-most outgoing message so we never re-trigger on rows above our reply
        var lastOutgoingIdx = -1
        for (i in childCount - 1 downTo startIdx) {
            val r = listNode.getChild(i) ?: continue
            val out = isOutgoingRow(r)
            r.recycle()
            if (out) {
                lastOutgoingIdx = i
                break
            }
        }

        outgoingGate.onChatScanned(now, lastOutgoingIdx, childCount)
        if (sendInFlight || outgoingGate.isWaiting(now)) {
            return
        }

        for (i in startIdx until childCount) {
            if (i <= lastOutgoingIdx) continue
            val row = listNode.getChild(i) ?: continue
            if (isOutgoingRow(row)) {
                row.recycle()
                continue
            }

            // FAST PATH: Blind instant send when an incoming image arrives (even while downloading)
            if (AutomationState.isArmed(this, now) && hasIncomingImage(row)) {
                val ts = extractTimeStamp(row)
                val seedKey = "img_${ts}_row${i}"
                // Skip only if this exact row was already present at initial seed and no outgoing reply exists below it
                if (lastOutgoingIdx == -1 && seededImageKeys.contains(seedKey)) {
                    row.recycle()
                    continue
                }
                if (AutomationState.tryConsumeImageReply(this, now)) {
                    seededImageKeys.remove(seedKey)
                    val t0 = System.currentTimeMillis()
                    dispatchReply(root, cachedReply, lastOutgoingIdx) { sent, sendMs ->
                        if (sent) {
                            val snap = AutomationState.snapshot()
                            Prefs.appendLog(
                                this,
                                "Image -> SENT in ${sendMs}ms! (left: ${snap.remainingImages}I, ${snap.remainingTexts}T)"
                            )
                        } else {
                            AutomationState.rollbackImageReply(this, System.currentTimeMillis(), cachedWindowSec)
                            Prefs.appendLog(this, "Image -> Send button not found (${sendMs}ms)")
                        }
                    }
                    row.recycle()
                    break
                }
            }

            // TEXT MATCH PATH: Immediately reply on matching text, reload box, and arm image window
            val msgText = extractMessageText(row)
            if (msgText.isNotBlank()) {
                val firstLine = msgText.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""
                val ts = extractTimeStamp(row)
                val seedKey = "${firstLine}_$ts"
                if (lastOutgoingIdx == -1 && seededTextKeys.contains(seedKey)) {
                    row.recycle()
                    continue
                }
                val matchedKw = Prefs.findMatchedKeyword(msgText, cachedKeywords)
                if (matchedKw != null) {
                    seededTextKeys.remove(seedKey)
                    val shouldSendTextReply = AutomationState.onTextMatch(this, now, cachedWindowSec)
                    if (shouldSendTextReply) {
                        dispatchReply(root, cachedReply, lastOutgoingIdx) { sent, sendMs ->
                            if (sent) {
                                val snap = AutomationState.snapshot()
                                Prefs.appendLog(
                                    this,
                                    "Text ($matchedKw) -> SENT in ${sendMs}ms! (left: ${snap.remainingTexts}T, ${snap.remainingImages}I)"
                                )
                            } else {
                                AutomationState.rollbackTextReply(this)
                                preloadReply(root, cachedReply)
                                Prefs.appendLog(this, "Text ($matchedKw) -> Send button not found (${sendMs}ms)")
                            }
                        }
                        row.recycle()
                        break
                    } else {
                        // Text quota reached: still mark gate briefly so same row doesn't spam logs
                        outgoingGate.markReplyDispatched(now, lastOutgoingIdx)
                        preloadReply(root, cachedReply)
                        Prefs.appendLog(
                            this,
                            "Text ($matchedKw) -> Text limit reached, image window refreshed (${cachedWindowSec}s)"
                        )
                    }
                }
            }

            row.recycle()
        }
    }

    private fun dispatchReply(
        root: AccessibilityNodeInfo,
        replyText: String,
        currentLastOutgoingIdx: Int,
        onComplete: (sent: Boolean, elapsedMs: Long) -> Unit
    ) {
        val t0 = System.currentTimeMillis()
        val input = findInputBox(root)
        val current = input?.text?.toString()?.trim() ?: ""

        // Fast path: reply is already in the box, try clicking Send immediately
        if (current == replyText.trim()) {
            if (tryClickSend(root)) {
                outgoingGate.markReplyDispatched(System.currentTimeMillis(), currentLastOutgoingIdx)
                onReplySentSuccess(replyText)
                onComplete(true, System.currentTimeMillis() - t0)
                return
            }
        }

        // Slow-recovery path: set text if missing, then retry clicking Send over a few frames
        if (input != null && current != replyText.trim()) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyText)
            }
            input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        // Try immediate click first in case Send was already visible
        if (current == replyText.trim() && tryClickSend(root)) {
            outgoingGate.markReplyDispatched(System.currentTimeMillis(), currentLastOutgoingIdx)
            onReplySentSuccess(replyText)
            onComplete(true, System.currentTimeMillis() - t0)
            return
        }

        // Non-blocking retry while WhatsApp morphs Mic -> Send button
        sendInFlight = true
        cancelSendRetries()
        val retryDelays = longArrayOf(45L, 100L, 180L, 280L)
        retryDelays.forEachIndexed { idx, delay ->
            val r = Runnable {
                val liveRoot = rootInActiveWindow
                if (liveRoot != null && liveRoot.packageName?.toString() == "com.whatsapp") {
                    if (tryClickSend(liveRoot)) {
                        sendInFlight = false
                        cancelSendRetries()
                        outgoingGate.markReplyDispatched(System.currentTimeMillis(), currentLastOutgoingIdx)
                        onReplySentSuccess(replyText)
                        onComplete(true, System.currentTimeMillis() - t0)
                        return@Runnable
                    }
                }
                if (idx == retryDelays.lastIndex) {
                    sendInFlight = false
                    cancelSendRetries()
                    onComplete(false, System.currentTimeMillis() - t0)
                }
            }
            sendRetryRunnables.add(r)
            mainHandler.postDelayed(r, delay)
        }
    }

    private fun tryClickSend(root: AccessibilityNodeInfo): Boolean {
        val input = findInputBox(root)
        val current = input?.text?.toString()?.trim() ?: ""
        if (current.isEmpty()) return false

        val cached = cachedSendNode
        if (cached != null && cached.refresh() && cached.isClickable && cached.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        val sendNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
        val sendBtn = if (!sendNodes.isNullOrEmpty()) sendNodes[0] else findByContentDesc(root, "Send")
        if (sendBtn != null && sendBtn.isClickable) {
            return sendBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return false
    }

    private fun onReplySentSuccess(replyText: String) {
        val now = System.currentTimeMillis()
        lastSendCompletedMs = now
        awaitingClearAfterSend = true
        isPreloaded = false
        cachedSendNode = null
        BuzzerController.triggerOrEscalate(this)
        schedulePreloadReload(replyText)
    }

    private fun schedulePreloadReload(replyText: String) {
        cancelPendingReloads()
        val delays = longArrayOf(60L, 180L, 400L, 800L)
        for (delay in delays) {
            val r = Runnable {
                if (!cachedEnabled || isPreloaded || sendInFlight) return@Runnable
                val root = rootInActiveWindow ?: return@Runnable
                if (root.packageName?.toString() != "com.whatsapp") return@Runnable
                val title = findChatTitle(root)
                if (title.isEmpty() || !title.contains(cachedGroup, ignoreCase = true)) return@Runnable
                preloadReply(root, replyText)
                if (isPreloaded) {
                    cancelPendingReloads()
                }
            }
            reloadRunnables.add(r)
            mainHandler.postDelayed(r, delay)
        }
    }

    private fun cancelPendingReloads() {
        for (r in reloadRunnables) {
            mainHandler.removeCallbacks(r)
        }
        reloadRunnables.clear()
    }

    private fun cancelSendRetries() {
        for (r in sendRetryRunnables) {
            mainHandler.removeCallbacks(r)
        }
        sendRetryRunnables.clear()
    }

    private fun resetChatSession() {
        activeChatSeeded = false
        lastChatTitle = ""
        seededTextKeys.clear()
        seededImageKeys.clear()
        outgoingGate.reset()
        isPreloaded = false
        awaitingClearAfterSend = false
        sendInFlight = false
        cachedSendNode = null
        cancelPendingReloads()
        cancelSendRetries()
    }

    private fun seedVisibleHistory(root: AccessibilityNodeInfo, chatTitle: String) {
        seededTextKeys.clear()
        seededImageKeys.clear()
        outgoingGate.reset()
        awaitingClearAfterSend = false
        sendInFlight = false
        isPreloaded = false
        cachedSendNode = null
        cancelPendingReloads()
        cancelSendRetries()

        val listNode = findChatListNode(root)
        if (listNode != null) {
            for (i in 0 until listNode.childCount) {
                val row = listNode.getChild(i) ?: continue
                val txt = extractMessageText(row).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                if (!txt.isNullOrBlank()) {
                    seededTextKeys.add("${txt}_${extractTimeStamp(row)}")
                }
                if (hasIncomingImage(row)) {
                    seededImageKeys.add("img_${extractTimeStamp(row)}_row${i}")
                }
                row.recycle()
            }
        }
        lastChatTitle = chatTitle
        activeChatSeeded = true
        preloadReply(root, cachedReply)
        Prefs.appendLog(this, "Watching group: $chatTitle (reply preloaded)")
    }

    private fun findChatTitle(root: AccessibilityNodeInfo): String {
        val byId = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/conversation_contact_name")
        if (!byId.isNullOrEmpty()) {
            return byId[0].text?.toString()?.trim() ?: ""
        }
        return ""
    }

    private fun findChatListNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val listNodes = root.findAccessibilityNodeInfosByViewId("android:id/list")
        if (!listNodes.isNullOrEmpty()) return listNodes[0]
        return findFirstByClass(root, "androidx.recyclerview.widget.RecyclerView")
            ?: findFirstByClass(root, "android.widget.ListView")
    }

    private fun findFirstByClass(node: AccessibilityNodeInfo, className: String): AccessibilityNodeInfo? {
        if (node.className?.toString() == className) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstByClass(child, className)
            if (found != null) return found
        }
        return null
    }

    private fun isOutgoingRow(row: AccessibilityNodeInfo): Boolean {
        val statusNodes = row.findAccessibilityNodeInfosByViewId("com.whatsapp:id/status")
        return !statusNodes.isNullOrEmpty()
    }

    private fun extractMessageText(row: AccessibilityNodeInfo): String {
        val textNodes = row.findAccessibilityNodeInfosByViewId("com.whatsapp:id/message_text")
        if (!textNodes.isNullOrEmpty()) {
            return textNodes[0].text?.toString() ?: ""
        }
        return ""
    }

    private fun extractTimeStamp(row: AccessibilityNodeInfo): String {
        val dateNodes = row.findAccessibilityNodeInfosByViewId("com.whatsapp:id/date")
        if (!dateNodes.isNullOrEmpty()) {
            return dateNodes[0].text?.toString() ?: ""
        }
        return ""
    }

    private fun hasViewId(row: AccessibilityNodeInfo, viewId: String): Boolean {
        val nodes = row.findAccessibilityNodeInfosByViewId(viewId)
        return !nodes.isNullOrEmpty()
    }

    private fun hasIncomingImage(row: AccessibilityNodeInfo): Boolean {
        if (hasViewId(row, "com.whatsapp:id/voice_note_player") ||
            hasViewId(row, "com.whatsapp:id/audio_play_btn") ||
            hasViewId(row, "com.whatsapp:id/document_title")
        ) {
            return false
        }

        if (hasViewId(row, "com.whatsapp:id/image") ||
            hasViewId(row, "com.whatsapp:id/image_holder")
        ) {
            return true
        }

        if (hasViewId(row, "com.whatsapp:id/media_container") &&
            (hasViewId(row, "com.whatsapp:id/control_btn") || hasViewId(row, "com.whatsapp:id/progress_bar"))
        ) {
            return true
        }

        return false
    }

    private fun findInputBox(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val entryNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/entry")
        if (!entryNodes.isNullOrEmpty()) return entryNodes[0]
        return findFirstByClass(root, "android.widget.EditText")
    }

    private fun preloadReply(root: AccessibilityNodeInfo, replyText: String) {
        val now = System.currentTimeMillis()
        if (now - lastSendCompletedMs < 40L) return
        if (now - lastPreloadMs < 120L && isPreloaded) return

        val input = findInputBox(root) ?: return
        val current = input.text?.toString()?.trim() ?: ""

        if (awaitingClearAfterSend) {
            if (current == replyText.trim() && now - lastSendCompletedMs < 500L) {
                return
            }
            awaitingClearAfterSend = false
        }

        if (current == replyText.trim()) {
            val sendNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
            if (!sendNodes.isNullOrEmpty()) {
                cachedSendNode = sendNodes[0]
                isPreloaded = true
            }
            return
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyText)
        }
        val setOk = input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (setOk) {
            val sendNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
            if (!sendNodes.isNullOrEmpty()) {
                cachedSendNode = sendNodes[0]
                isPreloaded = true
            } else {
                isPreloaded = false
            }
        } else {
            isPreloaded = false
        }
        lastPreloadMs = now
    }

    private fun findByContentDesc(node: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {
        if (node.contentDescription?.toString()?.equals(desc, ignoreCase = true) == true) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findByContentDesc(child, desc)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {
        cancelPendingReloads()
        cancelSendRetries()
        Prefs.appendLog(this, "Accessibility service interrupted")
    }

    override fun onDestroy() {
        cancelPendingReloads()
        cancelSendRetries()
        super.onDestroy()
    }
}
