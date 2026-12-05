package ir.smsbridge

import android.content.Context
import android.net.Uri
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object ConfigStore {
    private const val PREFS = "sms_bridge_config"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_PORT = "port"
    private const val KEY_SECRET_ENCRYPTED = "secret_encrypted"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MELLAT_SENDERS = "mellat_senders"
    private const val KEY_MELLI_SENDERS = "melli_senders"
    private const val KEY_TEJARAT_SENDERS = "tejarat_senders"
    private const val KEY_SEEN_SENDERS = "seen_senders"
    private const val KEY_SEEN_HASHES = "seen_hashes"
    private const val KEY_LAST_STATUS = "last_status"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    data class Config(
        val baseUrl: String,
        val port: Int,
        val secret: String,
        val enabled: Boolean,
        val mellatSenders: String,
        val melliSenders: String,
        val tejaratSenders: String
    )

    fun read(context: Context): Config {
        val p = prefs(context)
        val encrypted = p.getString(KEY_SECRET_ENCRYPTED, null)
        val secret = try {
            if (encrypted.isNullOrBlank()) "" else CryptoBox.decrypt(encrypted)
        } catch (_: Exception) {
            ""
        }
        return Config(
            baseUrl = p.getString(KEY_BASE_URL, "") ?: "",
            port = p.getInt(KEY_PORT, 8100),
            secret = secret,
            enabled = p.getBoolean(KEY_ENABLED, false),
            mellatSenders = p.getString(KEY_MELLAT_SENDERS, "") ?: "",
            melliSenders = p.getString(KEY_MELLI_SENDERS, "") ?: "",
            tejaratSenders = p.getString(KEY_TEJARAT_SENDERS, "") ?: ""
        )
    }

    fun save(
        context: Context,
        baseUrl: String,
        port: Int,
        newSecret: String,
        enabled: Boolean,
        mellatSenders: String,
        melliSenders: String,
        tejaratSenders: String
    ) {
        val p = prefs(context)
        val editor = p.edit()
            .putString(KEY_BASE_URL, baseUrl.trim().trimEnd('/'))
            .putInt(KEY_PORT, port)
            .putBoolean(KEY_ENABLED, enabled)
            .putString(KEY_MELLAT_SENDERS, mellatSenders.trim())
            .putString(KEY_MELLI_SENDERS, melliSenders.trim())
            .putString(KEY_TEJARAT_SENDERS, tejaratSenders.trim())

        if (newSecret.isNotBlank()) {
            editor.putString(KEY_SECRET_ENCRYPTED, CryptoBox.encrypt(newSecret.trim()))
        }
        editor.apply()
    }

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun secret(context: Context): String = read(context).secret

    fun webhookUrl(context: Context): String {
        val config = read(context)
        return buildWebhookUrl(config.baseUrl, config.port)
    }

    fun healthUrl(context: Context): String {
        val config = read(context)
        val uri = parseBase(config.baseUrl)
        return "${uri.scheme}://${uri.host}:${config.port}/"
    }

    fun buildWebhookUrl(baseUrl: String, port: Int): String {
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        val uri = parseBase(baseUrl)
        return "${uri.scheme}://${uri.host}:$port/webhook/payment/"
    }

    private fun parseBase(baseUrl: String): Uri {
        val trimmed = baseUrl.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "Server domain is required" }
        val uri = Uri.parse(trimmed)
        require(uri.scheme == "http" || uri.scheme == "https") { "URL must start with http:// or https://" }
        require(!uri.host.isNullOrBlank()) { "A valid domain or IP address is required" }
        require(uri.port == -1) { "Enter the server port in the separate Port field" }
        require(uri.encodedPath.isNullOrEmpty() || uri.encodedPath == "/") {
            "Enter only the base domain, without a path"
        }
        require(uri.query == null && uri.fragment == null) { "Domain must not include query or fragment" }
        return uri
    }

    fun findBankForSender(context: Context, sender: String): Bank? {
        val normalized = SmsFilters.normalizeSender(sender)
        if (normalized.isBlank()) return null
        val config = read(context)
        val matches = listOf(
            Bank.MELLAT to config.mellatSenders,
            Bank.MELLI to config.melliSenders,
            Bank.TEJARAT to config.tejaratSenders
        )
        return matches.firstOrNull { (_, raw) ->
            parseSenderList(raw).any { SmsFilters.normalizeSender(it) == normalized }
        }?.first
    }

    private fun parseSenderList(raw: String): List<String> =
        raw.split(',', ';', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    /** A bounded, local-only list of sender IDs; SMS bodies are never stored here. */
    fun recordSeenSender(context: Context, sender: String) {
        if (sender.isBlank()) return
        synchronized(this) {
            val p = prefs(context)
            val old = p.getString(KEY_SEEN_SENDERS, "") ?: ""
            val values = old.split('\n').filter { it.isNotBlank() }.toMutableList()
            val clean = sender.trim().take(80)
            values.removeAll { it.equals(clean, ignoreCase = true) }
            values.add(0, clean)
            p.edit().putString(KEY_SEEN_SENDERS, values.take(8).joinToString("\n")).apply()
        }
    }

    fun seenSenders(context: Context): List<String> =
        (prefs(context).getString(KEY_SEEN_SENDERS, "") ?: "")
            .split('\n').filter { it.isNotBlank() }

    /** A bounded fingerprint cache prevents duplicate broadcasts from creating duplicate jobs. */
    fun markSmsSeen(context: Context, fingerprint: String): Boolean {
        synchronized(this) {
            val p = prefs(context)
            val current = p.getString(KEY_SEEN_HASHES, "") ?: ""
            val values = current.split('\n').filter { it.isNotBlank() }.toMutableList()
            if (fingerprint in values) return false
            values.add(fingerprint)
            p.edit().putString(KEY_SEEN_HASHES, values.takeLast(500).joinToString("\n")).commit()
            return true
        }
    }

    fun recordStatus(context: Context, text: String) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        prefs(context).edit().putString(KEY_LAST_STATUS, "$timestamp | $text").apply()
    }

    fun lastStatus(context: Context): String =
        prefs(context).getString(KEY_LAST_STATUS, "هنوز رویدادی ثبت نشده است.") ?: "هنوز رویدادی ثبت نشده است."
}
