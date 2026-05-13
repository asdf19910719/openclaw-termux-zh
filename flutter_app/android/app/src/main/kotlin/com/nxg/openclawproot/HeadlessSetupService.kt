package com.junwan666.openclawzh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Headless (no-UI) service that performs the full zero-touch deployment:
 *   1. Extract pre-built rootfs from APK assets
 *   2. Install Bionic Bypass patches
 *   3. Acquire API Key (server-first, batch-key fallback)
 *   4. Write openclaw.json configuration
 *   5. Start GatewayService
 *
 * Triggered by BootReceiver on BOOT_COMPLETED / MY_PACKAGE_REPLACED.
 * Runs entirely in background — no Activity or user interaction required.
 */
class HeadlessSetupService : Service() {

    companion object {
        private const val TAG = "HeadlessSetup"
        private const val CHANNEL_ID = "openclaw_auto_deploy"
        private const val NOTIFICATION_ID = 99
        private const val MAX_RETRIES = 3
        private const val RETRY_DELAY_MS = 30_000L
        private const val CONFIG_SERVER_TIMEOUT_MS = 15_000

        fun start(context: Context) {
            val intent = Intent(context, HeadlessSetupService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Auto-deploying..."))
        acquireWakeLock()

        Thread {
            try {
                runAutoDeploy()
            } catch (e: Exception) {
                Log.e(TAG, "Auto-deploy failed: ${e.message}", e)
                updateNotification("Deploy failed: ${e.message}")
            } finally {
                markAutoDeployComplete()
                releaseWakeLock()
                stopSelf()
            }
        }.start()

        return START_NOT_STICKY
    }

    private fun runAutoDeploy() {
        val filesDir = applicationContext.filesDir.absolutePath
        val nativeLibDir = applicationContext.applicationInfo.nativeLibraryDir
        val bootstrapManager = BootstrapManager(applicationContext, filesDir, nativeLibDir)

        // Step 1: Setup directories and DNS
        Log.i(TAG, "Step 1: Setting up directories...")
        updateNotification("Setting up directories...")
        bootstrapManager.setupDirectories()
        bootstrapManager.writeResolvConf()

        // Step 2: Check if bootstrap is already complete
        if (bootstrapManager.isBootstrapComplete()) {
            Log.i(TAG, "Bootstrap already complete, checking config...")
            updateNotification("Checking configuration...")
        } else {
            // Step 3: Extract pre-built rootfs from APK assets
            Log.i(TAG, "Step 3: Extracting rootfs...")
            updateNotification("Extracting rootfs (this takes ~2 min)...")
            extractPrebuiltRootfs(bootstrapManager, filesDir)

            // Step 4: Install Bionic Bypass
            if (!File("$filesDir/rootfs/ubuntu/root/.openclaw/bionic-bypass.js").exists()) {
                Log.i(TAG, "Step 4: Installing Bionic Bypass...")
                updateNotification("Configuring compatibility patches...")
                bootstrapManager.installBionicBypass()
            }

            // Verify bootstrap is now complete
            if (!bootstrapManager.isBootstrapComplete()) {
                throw RuntimeException(
                    "Bootstrap incomplete after extraction. Status: ${bootstrapManager.getBootstrapStatus()}"
                )
            }
        }

        // Step 5: Acquire API Key and write configuration
        Log.i(TAG, "Step 5: Acquiring API key...")
        updateNotification("Configuring API key...")
        val configWritten = acquireAndWriteConfig(bootstrapManager, filesDir)
        if (!configWritten) {
            Log.w(TAG, "No API key available — gateway will start without provider config")
        }

        // Step 6: Ensure gateway defaults (mode=local, etc.)
        ensureGatewayDefaults(bootstrapManager, filesDir)

        // Step 7: Set auto-start preference and start gateway
        Log.i(TAG, "Step 7: Starting gateway...")
        updateNotification("Starting gateway...")
        setAutoStartEnabled()
        GatewayService.start(applicationContext)

        Log.i(TAG, "Auto-deploy complete!")
        updateNotification("Gateway running")
    }

    /**
     * Extract pre-built rootfs from APK assets.
     * Priority: prebuilt rootfs (with packages) > standard ubuntu-base.
     */
    private fun extractPrebuiltRootfs(bootstrapManager: BootstrapManager, filesDir: String) {
        val arch = ArchUtils.getArch()
        val tmpDir = "$filesDir/tmp"
        File(tmpDir).mkdirs()

        // Try prebuilt rootfs first (includes base packages, skips apt-get)
        val prebuiltAssetPaths = listOf(
            "bootstrap/openclaw-rootfs-noble-${archToUbuntuArch(arch)}.tar.gz",
            "bootstrap/ubuntu-base-24.04.3-base-${archToUbuntuArch(arch)}.tar.gz"
        )

        for (assetPath in prebuiltAssetPaths) {
            val tarPath = "$tmpDir/auto-deploy-rootfs.tar.gz"
            try {
                bootstrapManager.copyBundledAssetToFile(assetPath, tarPath)
                if (File(tarPath).exists() && File(tarPath).length() > 0) {
                    Log.i(TAG, "Extracting rootfs from asset: $assetPath")
                    bootstrapManager.extractRootfs(tarPath)
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "Asset $assetPath not available: ${e.message}")
                try { File(tarPath).delete() } catch (_: Exception) {}
            }
        }

        throw RuntimeException("No rootfs asset available for arch: $arch")
    }

    /**
     * Acquire API key using hybrid strategy:
     *   1. Try config server (sub-plan 1) — per-device unique key
     *   2. Fall back to batch key from APK assets (sub-plan 2) — temporary shared key
     *
     * Returns true if config was written successfully.
     */
    private fun acquireAndWriteConfig(bootstrapManager: BootstrapManager, filesDir: String): Boolean {
        val configPath = "$filesDir/rootfs/ubuntu/root/.openclaw/openclaw.json"

        // If config already exists with a provider, don't overwrite
        val existingConfig = readExistingConfig(configPath)
        if (hasValidProviderConfig(existingConfig)) {
            Log.i(TAG, "Valid provider config already exists, skipping key acquisition")
            return true
        }

        // Sub-plan 1: Try config server
        val serverConfig = tryAcquireFromServer()
        if (serverConfig != null) {
            Log.i(TAG, "API key acquired from config server (source: server)")
            writeOpenClawConfig(configPath, serverConfig, existingConfig)
            scheduleKeyRefreshWorker()
            return true
        }

        // Sub-plan 2: Fall back to batch key from APK assets
        val batchConfig = tryAcquireFromBatchAsset()
        if (batchConfig != null) {
            Log.i(TAG, "Using batch API key (source: batch, will request dedicated key later)")
            writeOpenClawConfig(configPath, batchConfig, existingConfig)
            scheduleKeyRefreshWorker()
            return true
        }

        // No key available — write minimal config (gateway.mode=local only)
        Log.w(TAG, "No API key source available")
        return false
    }

    /**
     * Sub-plan 1: Request per-device API key from configuration server.
     */
    private fun tryAcquireFromServer(): ApiKeyConfig? {
        val bootstrapJson = readBootstrapJson() ?: return null
        val serverUrl = bootstrapJson.optString("configServerUrl", "").trim()
        if (serverUrl.isEmpty()) return null

        val deviceId = getDeviceId()
        val requestBody = JSONObject().apply {
            put("deviceId", deviceId)
            put("androidId", getAndroidId())
            put("model", Build.MODEL)
            put("arch", ArchUtils.getArch())
            put("manufacturer", Build.MANUFACTURER)
            put("sdkVersion", Build.VERSION.SDK_INT)
        }

        for (attempt in 1..MAX_RETRIES) {
            try {
                val response = httpPost(serverUrl, requestBody.toString())
                if (response != null) {
                    val json = JSONObject(response)
                    val apiKey = json.optString("apiKey", "").trim()
                    if (apiKey.isNotEmpty()) {
                        return ApiKeyConfig(
                            apiKey = apiKey,
                            provider = json.optString("provider", "anthropic"),
                            model = json.optString("model", ""),
                            baseUrl = json.optString("baseUrl", ""),
                            source = "server"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Config server attempt $attempt failed: ${e.message}")
            }

            if (attempt < MAX_RETRIES) {
                Thread.sleep(RETRY_DELAY_MS)
            }
        }

        return null
    }

    /**
     * Sub-plan 2: Read batch API key from APK assets.
     */
    private fun tryAcquireFromBatchAsset(): ApiKeyConfig? {
        try {
            val content = readAssetString("auto_config/batch_openclaw.json") ?: return null
            val json = JSONObject(content)
            val apiKey = json.optString("apiKey", "").trim()
            if (apiKey.isEmpty()) return null

            return ApiKeyConfig(
                apiKey = apiKey,
                provider = json.optString("provider", "anthropic"),
                model = json.optString("model", ""),
                baseUrl = json.optString("baseUrl", ""),
                source = "batch"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Batch config not available: ${e.message}")
            return null
        }
    }

    private fun writeOpenClawConfig(
        configPath: String,
        keyConfig: ApiKeyConfig,
        existingConfig: JSONObject?
    ) {
        val config = existingConfig ?: JSONObject()

        // Ensure gateway section
        val gateway = config.optJSONObject("gateway") ?: JSONObject()
        gateway.put("mode", "local")
        config.put("gateway", gateway)

        // Write provider config
        if (keyConfig.apiKey.isNotEmpty()) {
            val models = config.optJSONObject("models") ?: JSONObject()
            val providers = models.optJSONObject("providers") ?: JSONObject()

            val providerEntry = JSONObject().apply {
                put("apiKey", keyConfig.apiKey)
                if (keyConfig.baseUrl.isNotEmpty()) {
                    put("baseUrl", keyConfig.baseUrl)
                }
                if (keyConfig.model.isNotEmpty()) {
                    put("models", org.json.JSONArray().put(keyConfig.model))
                }
            }
            providers.put(keyConfig.provider, providerEntry)
            models.put("providers", providers)
            config.put("models", models)

            // Set active model
            if (keyConfig.model.isNotEmpty()) {
                val agents = config.optJSONObject("agents") ?: JSONObject()
                val defaults = agents.optJSONObject("defaults") ?: JSONObject()
                val model = defaults.optJSONObject("model") ?: JSONObject()
                model.put("primary", keyConfig.model)
                defaults.put("model", model)
                agents.put("defaults", agents)
                config.put("agents", agents)
            }
        }

        // Write auto-deploy metadata
        val autoDeploy = JSONObject().apply {
            put("source", keyConfig.source)
            put("deployedAt", java.time.Instant.now().toString())
            put("deviceId", getDeviceId())
        }
        config.put("_autoDeploy", autoDeploy)

        // Write to file
        val file = File(configPath)
        file.parentFile?.mkdirs()
        file.writeText(config.toString(2))
        Log.i(TAG, "Config written to $configPath (source: ${keyConfig.source})")
    }

    private fun ensureGatewayDefaults(bootstrapManager: BootstrapManager, filesDir: String) {
        val configPath = "$filesDir/rootfs/ubuntu/root/.openclaw/openclaw.json"
        try {
            val content = File(configPath).readText()
            val config = JSONObject(content)

            val gateway = config.optJSONObject("gateway") ?: JSONObject()
            if (!gateway.has("mode")) {
                gateway.put("mode", "local")
            }
            config.put("gateway", gateway)

            File(configPath).writeText(config.toString(2))
        } catch (e: Exception) {
            Log.w(TAG, "ensureGatewayDefaults failed: ${e.message}")
        }
    }

    private fun setAutoStartEnabled() {
        val prefs = applicationContext.getSharedPreferences(
            "FlutterSharedPreferences", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putBoolean("flutter.auto_start_gateway", true)
            .putBoolean("flutter.setup_complete", true)
            .putBoolean("flutter.first_run", false)
            .apply()
    }

    private fun markAutoDeployComplete() {
        applicationContext.getSharedPreferences("openclaw_auto_deploy", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(BootReceiver.PREF_AUTO_DEPLOY_ACTIVE, false)
            .putBoolean(BootReceiver.PREF_AUTO_DEPLOY_COMPLETE, true)
            .apply()
    }

    private fun scheduleKeyRefreshWorker() {
        // TODO: Implement periodic key refresh using WorkManager
        // For now, key refresh happens on next app open via Flutter side
        Log.i(TAG, "Key refresh scheduled (will check on next app open)")
    }

    // --- Utility methods ---

    private fun readBootstrapJson(): JSONObject? {
        val content = readAssetString("auto_config/bootstrap.json") ?: return null
        return try { JSONObject(content) } catch (_: Exception) { null }
    }

    private fun readAssetString(assetPath: String): String? {
        return try {
            val key = io.flutter.FlutterInjector.instance()
                .flutterLoader()
                .getLookupKeyForAsset(assetPath)
            applicationContext.assets.open(key).bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            try {
                applicationContext.assets.open(assetPath).bufferedReader().use { it.readText() }
            } catch (_: Exception) { null }
        }
    }

    private fun readExistingConfig(configPath: String): JSONObject? {
        val file = File(configPath)
        if (!file.exists()) return null
        return try { JSONObject(file.readText()) } catch (_: Exception) { null }
    }

    private fun hasValidProviderConfig(config: JSONObject?): Boolean {
        if (config == null) return false
        val models = config.optJSONObject("models") ?: return false
        val providers = models.optJSONObject("providers") ?: return false
        return providers.length() > 0
    }

    private fun getDeviceId(): String {
        val prefs = applicationContext.getSharedPreferences("openclaw_auto_deploy", Context.MODE_PRIVATE)
        var deviceId = prefs.getString("device_id", null)
        if (deviceId == null) {
            deviceId = java.util.UUID.randomUUID().toString()
            prefs.edit().putString("device_id", deviceId).apply()
        }
        return deviceId
    }

    @Suppress("HardwareIds")
    private fun getAndroidId(): String {
        return try {
            android.provider.Settings.Secure.getString(
                applicationContext.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            ) ?: ""
        } catch (_: Exception) { "" }
    }

    private fun httpPost(url: String, body: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        connection.connectTimeout = CONFIG_SERVER_TIMEOUT_MS
        connection.readTimeout = CONFIG_SERVER_TIMEOUT_MS
        connection.doOutput = true

        connection.outputStream.use { it.write(body.toByteArray()) }

        val responseCode = connection.responseCode
        if (responseCode !in 200..299) {
            Log.w(TAG, "Config server returned $responseCode")
            return null
        }

        return BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
    }

    private fun archToUbuntuArch(arch: String): String = when (arch) {
        "aarch64" -> "arm64"
        "arm" -> "armhf"
        "x86_64" -> "amd64"
        else -> "arm64"
    }

    // --- Notification ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Auto Deploy",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Automatic deployment progress"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("OpenClaw Auto Deploy")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    // --- WakeLock ---

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "OpenClaw::AutoDeployWakeLock"
        )
        wakeLock?.acquire(30 * 60 * 1000L) // 30 min max
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // --- Data class ---

    private data class ApiKeyConfig(
        val apiKey: String,
        val provider: String,
        val model: String,
        val baseUrl: String,
        val source: String // "server" or "batch"
    )
}
