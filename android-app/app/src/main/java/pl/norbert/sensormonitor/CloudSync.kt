package pl.norbert.sensormonitor

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.work.*
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

data class CloudConfig(val endpoint: String, val key: String, val gateway: String)

// Only a function-scoped ingest key is stored here, never a storage/account key.
// Android Keystore holds the non-exportable AES key; backup is disabled.
class CloudSettings(context: Context) {
    private val prefs = context.getSharedPreferences("azure-sync", Context.MODE_PRIVATE)
    private fun cipherKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("sensor-cloud", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("sensor-cloud", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun endpoint() = prefs.getString("endpoint", "")!!
    fun enabled() = prefs.getBoolean("enabled", false)
    fun status() = prefs.getString("status", "Nie skonfigurowano Azure")!!
    fun status(value: String) { prefs.edit().putString("status", value).apply() }
    fun disable() { prefs.edit().putBoolean("enabled", false).apply(); status("Synchronizacja wyłączona") }
    fun save(endpoint: String, secret: String) {
        val uri = URI(endpoint.trim())
        require(uri.scheme == "https" && uri.host?.endsWith(".azurewebsites.net") == true &&
            uri.rawUserInfo == null && uri.port == -1 && uri.rawQuery == null && uri.fragment == null &&
            uri.path == "/api/ingest") { "Podaj adres HTTPS funkcji Azure zakończony /api/ingest, bez klucza w adresie" }
        require(secret.trim().length in 20..512 && !secret.trim().any { it.isWhitespace() }) { "Podaj klucz funkcji ingest" }
        require(endpoint().isEmpty() || endpoint() == uri.toString()) {
            "Zmiana serwera wymaga migracji kolejki. Możesz zaktualizować klucz obecnego serwera."
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, cipherKey()) }
        val encrypted = cipher.doFinal(secret.trim().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("endpoint", uri.toString())
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("secret", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString("gateway", prefs.getString("gateway", null) ?: UUID.randomUUID().toString())
            .putBoolean("enabled", true).commit())
        status("Oczekiwanie na synchronizację")
    }
    fun load(): CloudConfig? {
        if (!enabled()) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, cipherKey(), GCMParameterSpec(128, Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP)))
        }
        val secret = cipher.doFinal(Base64.decode(prefs.getString("secret", ""), Base64.NO_WRAP)).toString(Charsets.UTF_8)
        return CloudConfig(endpoint(), secret, prefs.getString("gateway", "")!!)
    }
}

object CloudSync {
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    fun schedule(context: Context) {
        if (!CloudSettings(context).enabled()) return
        val manager = WorkManager.getInstance(context)
        manager.enqueueUniqueWork("azure-upload", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CloudWorker>().setConstraints(constraints())
                .setInitialDelay(5, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build())
        manager.enqueueUniquePeriodicWork("azure-upload-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CloudWorker>(15, TimeUnit.MINUTES).setConstraints(constraints()).build())
    }
    fun stop(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork("azure-upload")
        WorkManager.getInstance(context).cancelUniqueWork("azure-upload-periodic")
    }
}

class CloudWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val settings = CloudSettings(applicationContext)
        val config = try { settings.load() } catch (_: Exception) {
            settings.status("Nie można odczytać klucza. Zapisz konfigurację ponownie.")
            return Result.failure()
        } ?: return Result.success()
        return try {
            EventStore(applicationContext).use { db ->
                db.queueReady()
                repeat(50) {
                    if (isStopped || !settings.enabled()) return Result.success()
                    val (key, payload) = db.pendingUpload() ?: run {
                        settings.status(db.uploadCounts()); return Result.success()
                    }
                    val connection = URL(config.endpoint).openConnection() as HttpsURLConnection
                    val code = try {
                        connection.requestMethod = "POST"
                        connection.instanceFollowRedirects = false
                        connection.connectTimeout = 20000; connection.readTimeout = 30000
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.setRequestProperty("x-functions-key", config.key)
                        connection.setRequestProperty("X-Gateway-Id", config.gateway)
                        val bytes = payload.toByteArray(Charsets.UTF_8)
                        connection.setFixedLengthStreamingMode(bytes.size)
                        connection.outputStream.use { it.write(bytes) }
                        connection.responseCode
                    } finally { connection.disconnect() }
                    when {
                        code == 200 || code == 201 -> db.uploadResult(key, null)
                        code == 401 || code == 403 -> {
                            settings.status("Azure: brak uprawnień ($code). Sprawdź klucz funkcji.")
                            return Result.failure()
                        }
                        code == 408 || code == 429 || code >= 500 -> {
                            settings.status("Azure chwilowo niedostępne ($code). Ponowię wysyłkę.")
                            return Result.retry()
                        }
                        else -> {
                            db.uploadResult(key, "HTTP $code")
                            settings.status("Odrzucone zdarzenie: HTTP $code. Dane pozostają w telefonie.")
                            return Result.failure()
                        }
                    }
                }
                settings.status(db.uploadCounts())
                Result.retry()
            }
        } catch (_: Exception) {
            // Never log endpoints with credentials, payloads or the function key.
            settings.status("Błąd sieci lub zapisu. Dane czekają na ponowienie.")
            Result.retry()
        }
    }
}
