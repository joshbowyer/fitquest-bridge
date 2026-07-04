package com.fitquest.bridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * UI for the FitQuestBridge helper APK.
 *
 * Two persistent concerns:
 *  1. Sign in once with FitQuest username + password (and TOTP
 *     if 2FA is on) to mint a long-lived Bearer token.
 *  2. The "All files access" toggle in system Settings is what
 *     lets the bridge read GB's app-private dir on rooted
 *     devices (the su-based walker uses it for the AppOps grant;
 *     non-rooted users have to reconfigure GB to a public dir).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: Settings
    private lateinit var api: BridgeApi

    private lateinit var serverInput: EditText
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var totpInput: EditText
    private lateinit var gbPackageInput: EditText
    private lateinit var signInButton: Button
    private lateinit var grantStorageButton: Button
    private lateinit var grantBatteryButton: Button
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var signOutButton: Button
    private lateinit var statusText: TextView
    private lateinit var watchPathText: TextView
    private lateinit var storageStatusText: TextView

    private val storagePermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        renderStatus()
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        renderStatus()
        if (granted) {
            BridgeService.start(this)
        } else {
            Toast.makeText(
                this,
                "Notifications denied — the service still runs and uploads, but " +
                "you won't see status updates. Grant POST_NOTIFICATIONS in system " +
                "Settings → Apps → FitQuestBridge → Notifications to fix.",
                Toast.LENGTH_LONG,
            ).show()
            BridgeService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = Settings.get(this)
        api = BridgeApi(settings)

        serverInput = findViewById(R.id.server_url)
        usernameInput = findViewById(R.id.username)
        passwordInput = findViewById(R.id.password)
        totpInput = findViewById(R.id.totp)
        gbPackageInput = findViewById(R.id.gb_package)
        signInButton = findViewById(R.id.sign_in)
        grantStorageButton = findViewById(R.id.grant_storage)
        grantBatteryButton = findViewById(R.id.grant_battery)
        startButton = findViewById(R.id.start_watching)
        stopButton = findViewById(R.id.stop_watching)
        signOutButton = findViewById(R.id.sign_out)
        statusText = findViewById(R.id.status)
        watchPathText = findViewById(R.id.watch_path)
        storageStatusText = findViewById(R.id.storage_status)

        settings.serverUrl?.let { serverInput.setText(it) }
        settings.username?.let { usernameInput.setText(it) }
        gbPackageInput.setText(settings.gbPackageName)

        signInButton.setOnClickListener { attemptLogin() }
        grantStorageButton.setOnClickListener { requestStoragePermission() }
        grantBatteryButton.setOnClickListener { requestBatteryExemption() }
        startButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                BridgeService.start(this)
            }
            renderStatus()
        }
        stopButton.setOnClickListener {
            BridgeService.stop(this)
            renderStatus()
        }
        signOutButton.setOnClickListener {
            api.logout()
            Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show()
            recreate()
        }

        // Persist GB package name as the user edits, so a custom
        // value (e.g. for a forked build of GB) takes effect without
        // requiring a sign-out + sign-in.
        gbPackageInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val v = s?.toString()?.trim().orEmpty()
                if (v.isNotEmpty() && v != settings.gbPackageName) {
                    settings.setGbPackageName(v)
                    renderStatus()
                }
            }
        })

        // URL normalization: only on focus loss + on submit, NOT
        // on every keystroke. A per-keystroke TextWatcher broke
        // typing because `java.net.URI("fitquest")` parses as a
        // relative reference with null scheme/host, and our
        // template string rendered that as the literal "null://null"
        // which silently clobbered the field. Same problem for
        // `https://` (URI has empty authority, host is null, template
        // renders "https://null" and buries the second slash).
        serverInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val current = serverInput.text.toString()
                val normalized = normalizeServerUrl(current)
                if (normalized != current && normalized.isNotEmpty()) {
                    serverInput.setText(normalized)
                    serverInput.setSelection(normalized.length)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
    }

    private fun attemptLogin() {
        // Normalize defensively on submit. If the user pasted a
        // full URL like "https://fitquest.mydomain.com/auth/login"
        // (no time to lose focus), this strips the path.
        val server = normalizeServerUrl(serverInput.text.toString())
        val username = usernameInput.text.toString().trim()
        val password = passwordInput.text.toString()
        val totp = totpInput.text.toString().trim().ifEmpty { null }

        if (server.isEmpty() || username.isEmpty() || password.isEmpty()) {
            Toast.makeText(this, "Server, username, and password are required", Toast.LENGTH_SHORT).show()
            return
        }

        signInButton.isEnabled = false
        statusText.text = "Signing in…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                api.login(server, username, password, totp)
            }
            signInButton.isEnabled = true
            when (result) {
                is BridgeApi.LoginResult.Success -> {
                    Toast.makeText(this@SettingsActivity, "Signed in as ${result.username}", Toast.LENGTH_SHORT).show()
                    passwordInput.setText("")
                    totpInput.setText("")
                    renderStatus()
                }
                BridgeApi.LoginResult.InvalidCredentials -> {
                    statusText.text = "Invalid credentials."
                    Toast.makeText(this@SettingsActivity, "Invalid credentials", Toast.LENGTH_SHORT).show()
                }
                BridgeApi.LoginResult.RequiresTotp -> {
                    totpInput.visibility = View.VISIBLE
                    statusText.text = "2FA enabled — enter your TOTP code."
                    Toast.makeText(this@SettingsActivity, "Enter your 2FA code", Toast.LENGTH_SHORT).show()
                }
                is BridgeApi.LoginResult.NetworkError -> {
                    statusText.text = "Network error: ${result.message}"
                    Toast.makeText(this@SettingsActivity, "Network error", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // Pre-11: legacy storage is automatic.
            Toast.makeText(this, "Pre-Android 11 — storage access is automatic", Toast.LENGTH_SHORT).show()
            renderStatus()
            return
        }
        try {
            val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = android.net.Uri.fromParts("package", packageName, null)
            }
            storagePermLauncher.launch(intent)
        } catch (e: Exception) {
            // Some OEMs don't honor the package-specific URI; fall
            // back to the general "all files access" settings page.
            val fallback = Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            try {
                storagePermLauncher.launch(fallback)
            } catch (e2: Exception) {
                Toast.makeText(
                    this,
                    "Could not open storage settings. Open Settings → Special app access → " +
                    "All files access manually and enable for FitQuestBridge.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Request battery-optimization exemption. Without this, Android
     * can kill the bridge's foreground service during deep doze,
     * especially on OEM ROMs with aggressive background restrictions.
     * There's no in-app prompt for this permission on API 30+ — the
     * only path is to open the system settings page where the user
     * toggles the exemption manually. We open the page directly to
     * the right entry on supported devices, or to the general battery
     * settings page as a fallback.
     */
    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            // Pre-23: no battery optimization concept.
            Toast.makeText(this, "Pre-Android 6 - no battery optimization to disable", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = android.net.Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (e: Exception) {
            // Some OEMs don't honor the package-specific URI; fall
            // back to the general battery settings page.
            try {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                Toast.makeText(
                    this,
                    "Could not open battery settings. Open Settings → Apps → " +
                    "FitQuestBridge → Battery → 'Unrestricted' manually.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun renderStatus() {
        val hasToken = settings.bearerToken != null
        val hasStorage = settings.hasStoragePermission()
        val last = settings.lastUploadAt
        val lastStr = if (last > 0) {
            android.text.format.DateUtils.getRelativeTimeSpanString(
                last, System.currentTimeMillis(),
                android.text.format.DateUtils.MINUTE_IN_MILLIS,
            )
        } else "never"

        val pkg = settings.gbPackageName
        val watchPath = try {
            val sdcard = android.os.Environment.getExternalStorageDirectory()?.absolutePath ?: "/sdcard"
            "$sdcard/Android/data/$pkg/files/"
        } catch (e: Exception) {
            "(unavailable)"
        }
        watchPathText.text = watchPath

        storageStatusText.text = if (hasStorage) {
            "✓ All files access: granted"
        } else {
            "✗ All files access: not granted (required on Android 11+)"
        }

        val status = buildString {
            if (hasToken) append("Signed in as ${settings.username ?: "?"}.\n")
            else append("Not signed in.\n")
            append("Last upload: $lastStr")
            settings.lastErrorMessage?.let { append("\nLast error: $it") }
        }
        statusText.text = status

        val needsStorageGrant = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !hasStorage
        grantStorageButton.visibility = if (needsStorageGrant) View.VISIBLE else View.GONE
        // Battery optimization: show the button only when (a) we
        // can ask (M+) and (b) the user hasn't already granted
        // the exemption. Hiding the button when it's not needed
        // keeps the UI uncluttered.
        val isIgnoringBattery = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            (getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager)
                .isIgnoringBatteryOptimizations(packageName)
        } else true
        grantBatteryButton.visibility = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isIgnoringBattery
        ) View.VISIBLE else View.GONE
        startButton.isEnabled = hasToken && hasStorage
        stopButton.isEnabled = true
        signOutButton.isEnabled = hasToken
        signInButton.isEnabled = true
    }
}

/**
 * Reduce a server URL to its origin. Strips any path beyond
 * the host (so "https://fitquest.example.com/auth/login" →
 * "https://fitquest.example.com") and trims a trailing slash.
 *
 * Deliberately defensive on partial / malformed input: if the
 * scheme or host can't be parsed, return the trimmed input
 * unchanged rather than producing a corrupt string. This
 * matters because `java.net.URI("fitquest")` (no scheme)
 * parses as a relative reference with `scheme == null` and
 * `host == null` — a naive "${scheme}://${host}" template
 * would render that as the literal string "null://null"
 * and silently clobber the field.
 *
 * Top-level (not a member) so JVM unit tests can exercise
 * it without needing an Activity instance.
 */
internal fun normalizeServerUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return trimmed
    return try {
        val u = java.net.URI(trimmed)
        val scheme = u.scheme
        val host = u.host
        if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
            return trimmed.trimEnd('/')
        }
        val portPart = if (u.port == -1) "" else ":${u.port}"
        "$scheme://$host$portPart"
    } catch (e: Exception) {
        trimmed.trimEnd('/')
    }
}