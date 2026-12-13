package com.cabautomation.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationLogicTest {

    @Test
    fun threeTextsAndThreeImagesAlternatingFlow() {
        val tracker = ReplySessionTracker(maxTexts = 3, maxImages = 3)
        val t0 = 1_000_000L

        assertFalse(tracker.isArmed(t0))

        // 1st text match -> sends text reply (2T left, 3I armed)
        assertTrue(tracker.onTextMatch(t0, windowSec = 60))
        assertEquals(2, tracker.remainingTexts)
        assertEquals(3, tracker.remainingImages)
        assertTrue(tracker.isArmed(t0 + 500L))

        // 2nd text match -> sends text reply (1T left, 3I armed)
        assertTrue(tracker.onTextMatch(t0 + 2000L, windowSec = 60))
        assertEquals(1, tracker.remainingTexts)

        // 1st image arrives -> sends image reply (2I left)
        assertTrue(tracker.tryConsumeImageReply(t0 + 3000L))
        assertEquals(2, tracker.remainingImages)

        // 3rd text match -> sends text reply (0T left)
        assertTrue(tracker.onTextMatch(t0 + 5000L, windowSec = 60))
        assertEquals(0, tracker.remainingTexts)

        // 4th text match -> does not send text reply, refreshes image window
        assertFalse(tracker.onTextMatch(t0 + 55_000L, windowSec = 60))
        assertEquals(0, tracker.remainingTexts)
        assertTrue(tracker.isArmed(t0 + 110_000L))

        // Remaining 2 image replies still fire within refreshed window
        assertTrue(tracker.tryConsumeImageReply(t0 + 111_000L))
        assertTrue(tracker.tryConsumeImageReply(t0 + 112_000L))
        assertEquals(0, tracker.remainingImages)
        assertFalse(tracker.isArmed(t0 + 113_000L))
        assertFalse(tracker.tryConsumeImageReply(t0 + 113_000L))
    }

    @Test
    fun oneTextAndThreeImagesConfigExactScenario() {
        val tracker = ReplySessionTracker(maxTexts = 1, maxImages = 3)
        val t0 = 500_000L

        // 1st text arrives -> sends 1 text reply (0T left, 3I armed)
        assertTrue(tracker.onTextMatch(t0, windowSec = 60))
        assertEquals(0, tracker.remainingTexts)
        assertEquals(3, tracker.remainingImages)

        // 2nd text arrives -> text quota is 0, no text reply, but refreshes window
        assertFalse(tracker.onTextMatch(t0 + 10_000L, windowSec = 60))
        assertEquals(0, tracker.remainingTexts)

        // 3 images arrive -> all 3 reply
        assertTrue(tracker.tryConsumeImageReply(t0 + 12_000L))
        assertTrue(tracker.tryConsumeImageReply(t0 + 13_000L))
        assertTrue(tracker.tryConsumeImageReply(t0 + 14_000L))
        assertEquals(0, tracker.remainingImages)
        assertFalse(tracker.tryConsumeImageReply(t0 + 15_000L))
    }

    @Test
    fun outgoingBubbleGatePreventsDoubleTriggerUntilOutgoingRenders() {
        val gate = OutgoingBubbleGate(timeoutMs = 1500L)
        val t0 = 2_000_000L

        assertFalse(gate.isWaiting(t0))

        // Image 1 arrives at row 7 (lastOutgoingIdx = 6), we dispatch reply
        gate.markReplyDispatched(t0, currentLastOutgoingIdx = 6)
        assertTrue(gate.isWaiting(t0 + 50L))

        // 50ms later, image finishes downloading and UI refreshes, but our outgoing bubble isn't at bottom yet
        gate.onChatScanned(t0 + 50L, lastOutgoingIdx = 6, childCount = 8)
        assertTrue(gate.isWaiting(t0 + 50L))

        // 90ms later, our outgoing bubble renders at childCount - 1 (row 8) -> gate opens immediately
        gate.onChatScanned(t0 + 90L, lastOutgoingIdx = 8, childCount = 9)
        assertFalse(gate.isWaiting(t0 + 90L))

        // If outgoing bubble never rendered, safety timeout releases gate after 1500ms
        gate.markReplyDispatched(t0 + 1000L, currentLastOutgoingIdx = 8)
        assertTrue(gate.isWaiting(t0 + 2000L))
        assertFalse(gate.isWaiting(t0 + 2500L))
    }

    @Test
    fun rollbackRestoresQuotaWhenSendFails() {
        val tracker = ReplySessionTracker(maxTexts = 1, maxImages = 1)
        val t0 = 10_000L

        assertTrue(tracker.onTextMatch(t0, windowSec = 60))
        assertEquals(0, tracker.remainingTexts)
        tracker.rollbackTextReply()
        assertEquals(1, tracker.remainingTexts)

        assertTrue(tracker.tryConsumeImageReply(t0 + 1000L))
        assertEquals(0, tracker.remainingImages)
        assertFalse(tracker.isArmed(t0 + 1000L))
        tracker.rollbackImageReply(t0 + 1000L, windowSec = 60)
        assertEquals(1, tracker.remainingImages)
        assertTrue(tracker.isArmed(t0 + 2000L))
    }

    @Test
    fun windowExpirationDisarmsImageRepliesUntilNextTextMatch() {
        val tracker = ReplySessionTracker(maxTexts = 3, maxImages = 3)
        val t0 = 50_000L

        assertTrue(tracker.onTextMatch(t0, windowSec = 10))
        assertTrue(tracker.isArmed(t0 + 10_000L))
        assertFalse(tracker.isArmed(t0 + 10_001L))
        assertFalse(tracker.tryConsumeImageReply(t0 + 11_000L))

        assertTrue(tracker.onTextMatch(t0 + 15_000L, windowSec = 10))
        assertTrue(tracker.isArmed(t0 + 20_000L))
        assertTrue(tracker.tryConsumeImageReply(t0 + 20_000L))
        assertEquals(2, tracker.remainingImages)
    }

    @Test
    fun resetRestoresBothQuotasAndDisarmsWindow() {
        val tracker = ReplySessionTracker(maxTexts = 3, maxImages = 3)
        tracker.onTextMatch(1000L, 60)
        tracker.tryConsumeImageReply(2000L)

        tracker.reset(maxTexts = 3, maxImages = 3)
        assertEquals(3, tracker.remainingTexts)
        assertEquals(3, tracker.remainingImages)
        assertFalse(tracker.isArmed(2000L))
    }

    @Test
    fun progressiveBuzzerEscalatesAndResetsOnlyOnStop() {
        val tracker = ReplySessionTracker()
        assertFalse(tracker.buzzerActive)
        assertEquals(0, tracker.buzzerLevel)

        assertEquals(1, tracker.triggerOrEscalateBuzzer())
        assertTrue(tracker.buzzerActive)
        assertEquals(2, tracker.triggerOrEscalateBuzzer())
        assertEquals(3, tracker.triggerOrEscalateBuzzer())
        assertTrue(tracker.buzzerActive)

        val l1 = BuzzerController.patternForLevel(1)
        val l2 = BuzzerController.patternForLevel(2)
        val l3 = BuzzerController.patternForLevel(3)
        assertTrue(l2.maxOf { it.freqHz } > l1.maxOf { it.freqHz })
        assertTrue(l3.maxOf { it.freqHz } > l2.maxOf { it.freqHz })

        tracker.stopBuzzer()
        assertFalse(tracker.buzzerActive)
        assertEquals(0, tracker.buzzerLevel)
    }

    @Test
    fun keywordMatchingMatchesFirstNonEmptyLineCaseInsensitively() {
        val keywords = Prefs.parseKeywords("warangal, kazipet, hanamkonda")
        assertEquals("warangal", Prefs.findMatchedKeyword("\n  Pickup at WARANGAL bus stand\nDetails", keywords))
        assertEquals("kazipet", Prefs.findMatchedKeyword("Kazipet railway station", keywords))
        assertNull(Prefs.findMatchedKeyword("Hyderabad airport\nvia Warangal", keywords))
    }
}
