package com.cabautomation.mobile

import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Prefs {
    private const val PREF_NAME = "cab_automation_prefs"
    const val ACTION_LOG_UPDATED = "com.cabautomation.mobile.LOG_UPDATED"
    const val ACTION_STATE_UPDATED = "com.cabautomation.mobile.STATE_UPDATED"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_GROUP_NAME = "group_name"
    private const val KEY_REPLY_TEXT = "reply_text"
    private const val KEY_KEYWORDS = "keywords"
    private const val KEY_WINDOW_SEC = "window_sec"
    private const val KEY_MAX_TEXTS = "max_texts"
    private const val KEY_MAX_IMAGES = "max_images"
    private const val KEY_BUZZER_MUTED = "buzzer_muted"
    private const val KEY_LOGS = "logs"

    const val DEFAULT_GROUP = "HYDERABAD GTi-CAMEL 3500 Deposit"
    const val DEFAULT_REPLY = "TS24TA1786, Yakub Pasha"
    const val DEFAULT_KEYWORDS =
        "warangal, warengal, hanamkonda, hanumakonda, kazipet, subedari, balasamudram, fathimanagar"
    const val DEFAULT_MAX_TEXTS = 3
    const val DEFAULT_MAX_IMAGES = 3

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context) = prefs(ctx).getBoolean(KEY_ENABLED, true)
    fun setEnabled(ctx: Context, value: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, value).apply()
        AutomationState.notifyStateChanged(ctx)
    }

    fun getGroupName(ctx: Context) = prefs(ctx).getString(KEY_GROUP_NAME, DEFAULT_GROUP) ?: DEFAULT_GROUP
    fun getReplyText(ctx: Context) = prefs(ctx).getString(KEY_REPLY_TEXT, DEFAULT_REPLY) ?: DEFAULT_REPLY
    fun getKeywordsRaw(ctx: Context) = prefs(ctx).getString(KEY_KEYWORDS, DEFAULT_KEYWORDS) ?: DEFAULT_KEYWORDS
    fun getWindowSec(ctx: Context) = prefs(ctx).getInt(KEY_WINDOW_SEC, 60)
    fun getMaxTexts(ctx: Context) = prefs(ctx).getInt(KEY_MAX_TEXTS, DEFAULT_MAX_TEXTS)
    fun getMaxImages(ctx: Context) = prefs(ctx).getInt(KEY_MAX_IMAGES, DEFAULT_MAX_IMAGES)
    fun isBuzzerMuted(ctx: Context) = prefs(ctx).getBoolean(KEY_BUZZER_MUTED, false)
    fun setBuzzerMuted(ctx: Context, muted: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_BUZZER_MUTED, muted).apply()
        AutomationState.notifyStateChanged(ctx)
    }

    fun getKeywords(ctx: Context): List<String> = parseKeywords(getKeywordsRaw(ctx))

    fun parseKeywords(raw: String): List<String> =
        raw.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun findMatchedKeyword(msgText: String, keywords: List<String>): String? {
        val firstLine = msgText.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.lowercase() ?: return null
        return keywords.firstOrNull { firstLine.contains(it) }
    }

    fun saveSettings(
        ctx: Context,
        groupName: String,
        replyText: String,
        keywords: String,
        windowSec: Int,
        maxTexts: Int,
        maxImages: Int
    ) {
        prefs(ctx).edit()
            .putString(KEY_GROUP_NAME, groupName.trim())
            .putString(KEY_REPLY_TEXT, replyText.trim())
            .putString(KEY_KEYWORDS, keywords.trim())
            .putInt(KEY_WINDOW_SEC, windowSec.coerceIn(5, 300))
            .putInt(KEY_MAX_TEXTS, maxTexts.coerceIn(1, 10))
            .putInt(KEY_MAX_IMAGES, maxImages.coerceIn(1, 10))
            .apply()
    }

    fun appendLog(ctx: Context, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val line = "[$ts] $msg"
        val existing = prefs(ctx).getString(KEY_LOGS, "") ?: ""
        val lines = (listOf(line) + existing.split("\n").filter { it.isNotBlank() }).take(30)
        prefs(ctx).edit().putString(KEY_LOGS, lines.joinToString("\n")).apply()
        ctx.sendBroadcast(Intent(ACTION_LOG_UPDATED).setPackage(ctx.packageName))
    }

    fun getLogs(ctx: Context): String = prefs(ctx).getString(KEY_LOGS, "Waiting for WhatsApp...") ?: ""
}
