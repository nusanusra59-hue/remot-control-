package com.smartremote.companion

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var sessionInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var consentCheckbox: CheckBox
    private lateinit var statusConnText: TextView
    private lateinit var statusShareText: TextView
    private lateinit var statusTouchText: TextView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startShareService(result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, "Screen sharing permission denied.", Toast.LENGTH_SHORT).show()
            refreshStatusViews()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestMediaProjectionPrompt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            buildUi()
            handleDeepLink(intent)
            ScreenShareService.onStatusChanged = { _, _ ->
                runOnUiThread { refreshStatusViews() }
            }
            refreshStatusViews()
        } catch (t: Throwable) {
            val tv = TextView(this).apply {
                text = "Startup error:\n${Log.getStackTraceString(t)}"
                setPadding(32, 64, 32, 32)
                setTextColor(Color.RED)
            }
            setContentView(ScrollView(this).apply { addView(tv) })
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshStatusViews()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(hex: String, radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(hex))
        }
    }

    private fun marginParams(b: Int = 10): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, dp(b)) }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(32), dp(18), dp(24))
        }

        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", 18)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        headerCard.addView(TextView(this).apply {
            text = "Smart Remote Companion"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        })
        headerCard.addView(TextView(this).apply {
            text = "Explicit-Consent Remote Support. Screen sharing & touch control only run with your permission and visible notification."
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(headerCard, marginParams(12))

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        statusCard.addView(TextView(this).apply {
            text = "Permission & Connection Status"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        })

        statusConnText = TextView(this).apply { textSize = 13f; setPadding(0, dp(3), 0, dp(3)) }
        statusShareText = TextView(this).apply { textSize = 13f; setPadding(0, dp(3), 0, dp(3)) }
        statusTouchText = TextView(this).apply { textSize = 13f; setPadding(0, dp(3), 0, dp(10)) }

        val accBtn = Button(this).apply {
            text = "Enable Remote Touch (Accessibility Settings)"
            setTextColor(Color.WHITE)
            background = roundedBg("#334155", 12)
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        statusCard.addView(statusConnText)
        statusCard.addView(statusShareText)
        statusCard.addView(statusTouchText)
        statusCard.addView(accBtn)
        root.addView(statusCard, marginParams(12))

        val pairCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1E293B", 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        pairCard.addView(TextView(this).apply {
            text = "Pairing Session"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(10))
        })

        sessionInput = EditText(this).apply {
            hint = "6-digit Pairing Code"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            background = roundedBg("#0F172A", 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        tokenInput = EditText(this).apply {
            hint = "Pairing Token"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            background = roundedBg("#0F172A", 10)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        consentCheckbox = CheckBox(this).apply {
            text = "I explicitly consent to share my screen during this remote support session."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
        }

        startBtn = Button(this).apply {
            text = "Allow & Start Screen Share"
            setTextColor(Color.WHITE)
            background = roundedBg("#059669", 12)
            setOnClickListener { onStartClicked() }
        }

        stopBtn = Button(this).apply {
            text = "Stop & Disconnect"
            setTextColor(Color.WHITE)
            background = roundedBg("#DC2626", 12)
            setOnClickListener { onStopClicked() }
        }

        pairCard.addView(sessionInput, marginParams(10))
        pairCard.addView(tokenInput, marginParams(10))
        pairCard.addView(consentCheckbox, marginParams(12))
        pairCard.addView(startBtn, marginParams(10))
        pairCard.addView(stopBtn)

        root.addView(pairCard)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "smartremote" && data.host == "connect") {
            val s = data.getQueryParameter("session") ?: ""
            val t = data.getQueryParameter("token") ?: ""
            if (s.isNotBlank()) sessionInput.setText(s)
            if (t.isNotBlank()) tokenInput.setText(t)
        }
    }

    private fun onStartClicked() {
        val sId = sessionInput.text.toString().trim()
        val pTok = tokenInput.text.toString().trim()

        // Support pasting "CODE:TOKEN" into sessionInput
        if (sId.contains(":") && pTok.isBlank()) {
            val parts = sId.split(":", limit = 2)
            sessionInput.setText(parts[0].trim())
            tokenInput.setText(parts[1].trim())
        }

        val finalSess = sessionInput.text.toString().trim()
        val finalTok = tokenInput.text.toString().trim()
        if (finalSess.length != 6 || finalTok.length < 8) {
            Toast.makeText(this, "Enter valid 6-digit Pairing Code & Token.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!consentCheckbox.isChecked) {
            Toast.makeText(this, "Please check the explicit consent box first.", Toast.LENGTH_SHORT).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestMediaProjectionPrompt()
        }
    }

    private fun requestMediaProjectionPrompt() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun startShareService(resultCode: Int, data: Intent) {
        val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_START
            putExtra(ScreenShareService.EXTRA_SESSION_ID, sessionInput.text.toString().trim())
            putExtra(ScreenShareService.EXTRA_PAIR_TOKEN, tokenInput.text.toString().trim())
            putExtra(ScreenShareService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenShareService.EXTRA_RESULT_DATA, data)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        refreshStatusViews()
    }

    private fun onStopClicked() {
        val stopIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_STOP
        }
        startService(stopIntent)
        refreshStatusViews()
    }

    private fun refreshStatusViews() {
        val sharing = ScreenShareService.isSharing
        val accOn = RemoteAccessibilityService.isEnabled()

        statusConnText.text = "Connection: ${ScreenShareService.currentStatusText}"
        statusConnText.setTextColor(Color.parseColor(if (sharing) "#6EE7B7" else "#FACC15"))

        statusShareText.text = "Screen Share: ${if (sharing) "ACTIVE (Visible Notification)" else "OFF"}"
        statusShareText.setTextColor(Color.parseColor(if (sharing) "#6EE7B7" else "#FCA5A5"))

        statusTouchText.text = "Remote Touch (Accessibility): ${if (accOn) "ENABLED" else "OFF (View-Only Mode)"}"
        statusTouchText.setTextColor(Color.parseColor(if (accOn) "#6EE7B7" else "#FDE68A"))

        startBtn.isEnabled = !sharing
        stopBtn.isEnabled = sharing
    }

    override fun onDestroy() {
        super.onDestroy()
        ScreenShareService.onStatusChanged = null
    }
}
