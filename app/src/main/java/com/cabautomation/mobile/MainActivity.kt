package com.cabautomation.mobile

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvCockpitStatePill: TextView
    private lateinit var tvQuotaTexts: TextView
    private lateinit var tvQuotaImages: TextView
    private lateinit var tvQuotaBuzzer: TextView
    private lateinit var tvLogs: TextView
    private lateinit var btnStartOverlay: Button
    private lateinit var btnTestBuzzer: Button
    private lateinit var btnResetMain: Button
    private lateinit var btnStopBuzzerMain: Button
    private lateinit var btnOverlayPermission: Button
    private lateinit var switchEnabled: SwitchCompat
    private lateinit var switchKeepAwake: SwitchCompat
    private lateinit var etGroupName: EditText
    private lateinit var etReplyText: EditText
    private lateinit var etKeywords: EditText
    private lateinit var etWindowSec: EditText
    private lateinit var etMaxTexts: EditText
    private lateinit var etMaxImages: EditText
    private var suppressSwitchCallback = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Notification permission recommended so Android keeps the overlay active",
                Toast.LENGTH_SHORT
            ).show()
        }
        launchOverlayAndMinimize()
    }

    private val updateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Prefs.ACTION_LOG_UPDATED -> tvLogs.text = Prefs.getLogs(this@MainActivity)
                Prefs.ACTION_STATE_UPDATED -> syncUiWithState()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF0B1120.toInt()
        setContentView(R.layout.activity_main)

        AutomationState.ensureInitialized(this)

        tvStatus = findViewById(R.id.tvServiceStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvCockpitStatePill = findViewById(R.id.tvCockpitStatePill)
        tvQuotaTexts = findViewById(R.id.tvQuotaTexts)
        tvQuotaImages = findViewById(R.id.tvQuotaImages)
        tvQuotaBuzzer = findViewById(R.id.tvQuotaBuzzer)
        tvLogs = findViewById(R.id.tvLogs)
        btnStartOverlay = findViewById(R.id.btnStartOverlay)
        btnTestBuzzer = findViewById(R.id.btnTestBuzzer)
        btnResetMain = findViewById(R.id.btnResetMain)
        btnStopBuzzerMain = findViewById(R.id.btnStopBuzzerMain)
        btnOverlayPermission = findViewById(R.id.btnOverlayPermission)
        switchEnabled = findViewById(R.id.switchEnabled)
        switchKeepAwake = findViewById(R.id.switchKeepAwake)
        etGroupName = findViewById(R.id.etGroupName)
        etReplyText = findViewById(R.id.etReplyText)
        etKeywords = findViewById(R.id.etKeywords)
        etWindowSec = findViewById(R.id.etWindowSec)
        etMaxTexts = findViewById(R.id.etMaxTexts)
        etMaxImages = findViewById(R.id.etMaxImages)

        loadFields()

        findViewById<Button>(R.id.btnOpenAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnOverlayPermission.setOnClickListener {
            openOverlayPermissionSettings()
        }

        btnStartOverlay.setOnClickListener {
            onStartFloatingClicked()
        }

        btnTestBuzzer.setOnClickListener {
            if (Prefs.isBuzzerMuted(this)) {
                Prefs.setBuzzerMuted(this, false)
            }
            BuzzerController.triggerOrEscalate(this)
            syncUiWithState()
        }

        btnResetMain.setOnClickListener {
            saveFormSettings()
            AutomationState.resetCounters(this)
            syncUiWithState()
            Toast.makeText(this, "Quotas reset", Toast.LENGTH_SHORT).show()
        }

        btnStopBuzzerMain.setOnClickListener {
            BuzzerController.stop(this)
            syncUiWithState()
        }

        switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            Prefs.setEnabled(this, isChecked)
            Prefs.appendLog(this, if (isChecked) "Automation turned ON" else "Automation turned OFF")
        }

        switchKeepAwake.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            saveFormSettings()
            AutomationState.resetCounters(this)
            syncUiWithState()
            Toast.makeText(this, "Settings saved & quotas updated", Toast.LENGTH_SHORT).show()
            Prefs.appendLog(this, "Settings updated")
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatuses()
        syncUiWithState()
        tvLogs.text = Prefs.getLogs(this)
        val filter = IntentFilter().apply {
            addAction(Prefs.ACTION_LOG_UPDATED)
            addAction(Prefs.ACTION_STATE_UPDATED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(updateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(updateReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(updateReceiver)
    }

    private fun saveFormSettings() {
        Prefs.saveSettings(
            this,
            etGroupName.text.toString(),
            etReplyText.text.toString(),
            etKeywords.text.toString(),
            etWindowSec.text.toString().toIntOrNull() ?: 60,
            etMaxTexts.text.toString().toIntOrNull() ?: Prefs.DEFAULT_MAX_TEXTS,
            etMaxImages.text.toString().toIntOrNull() ?: Prefs.DEFAULT_MAX_IMAGES
        )
    }

    private fun onStartFloatingClicked() {
        saveFormSettings()

        if (!isAccessibilityServiceEnabled()) {
            Toast.makeText(this, "Please enable Accessibility Service first", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Please grant Display Over Other Apps permission", Toast.LENGTH_LONG).show()
            openOverlayPermissionSettings()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        launchOverlayAndMinimize()
    }

    private fun setSwitchEnabledSilently(checked: Boolean) {
        suppressSwitchCallback = true
        switchEnabled.isChecked = checked
        suppressSwitchCallback = false
    }

    private fun launchOverlayAndMinimize() {
        Prefs.setEnabled(this, true)
        setSwitchEnabledSilently(true)
        AutomationState.resetCounters(this)

        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_START_OVERLAY
        }
        ContextCompat.startForegroundService(this, intent)
        Prefs.appendLog(this, "Floating mode started")
        moveTaskToBack(true)
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun loadFields() {
        setSwitchEnabledSilently(Prefs.isEnabled(this))
        etGroupName.setText(Prefs.getGroupName(this))
        etReplyText.setText(Prefs.getReplyText(this))
        etKeywords.setText(Prefs.getKeywordsRaw(this))
        etWindowSec.setText(Prefs.getWindowSec(this).toString())
        etMaxTexts.setText(Prefs.getMaxTexts(this).toString())
        etMaxImages.setText(Prefs.getMaxImages(this).toString())
    }

    private fun syncUiWithState() {
        val snap = AutomationState.snapshot()
        val enabled = Prefs.isEnabled(this)
        val muted = Prefs.isBuzzerMuted(this)

        setSwitchEnabledSilently(enabled)
        tvQuotaTexts.text = snap.remainingTexts.toString()
        tvQuotaImages.text = snap.remainingImages.toString()
        tvQuotaBuzzer.text = when {
            snap.buzzerActive -> "L${snap.buzzerLevel}"
            muted -> "MUTED"
            else -> "ON"
        }
        tvQuotaBuzzer.setTextColor(
            when {
                snap.buzzerActive -> 0xFFF87171.toInt()
                muted -> 0xFFFBBF24.toInt()
                else -> 0xFF34D399.toInt()
            }
        )

        tvCockpitStatePill.text = when {
            snap.buzzerActive -> "BUZZING L${snap.buzzerLevel}"
            !enabled -> "PAUSED"
            snap.isArmed() -> "ARMED"
            else -> "READY"
        }
        tvCockpitStatePill.setTextColor(
            when {
                snap.buzzerActive -> 0xFFF87171.toInt()
                !enabled -> 0xFF94A3B8.toInt()
                snap.isArmed() -> 0xFFFBBF24.toInt()
                else -> 0xFF34D399.toInt()
            }
        )

        btnStopBuzzerMain.visibility = if (snap.buzzerActive) View.VISIBLE else View.GONE
        btnStopBuzzerMain.text = "STOP BUZZER (Level ${snap.buzzerLevel})"
        btnStartOverlay.text = if (snap.overlayRunning) "Return to Floating Orb" else "Launch Floating Orb"
    }

    private fun updatePermissionStatuses() {
        val isActive = isAccessibilityServiceEnabled()
        tvStatus.text = if (isActive) {
            "Accessibility Service: ON (Ready)"
        } else {
            "Accessibility Service: OFF (Tap button below)"
        }
        tvStatus.setTextColor(if (isActive) 0xFF34D399.toInt() else 0xFFF87171.toInt())

        val canOverlay = Settings.canDrawOverlays(this)
        tvOverlayStatus.text = if (canOverlay) {
            "Floating Overlay: GRANTED"
        } else {
            "Floating Overlay: REQUIRED"
        }
        tvOverlayStatus.setTextColor(if (canOverlay) 0xFF34D399.toInt() else 0xFFFBBF24.toInt())
        btnOverlayPermission.visibility = if (canOverlay) View.GONE else View.VISIBLE
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        val expected = ComponentName(this, WhatsAppAccessibilityService::class.java).flattenToString()
        return enabledServices.split(":").any { it.equals(expected, ignoreCase = true) }
    }
}
