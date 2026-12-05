package ir.smsbridge

import java.security.MessageDigest

internal enum class Bank(val title: String) {
    MELLAT("ملت"),
    MELLI("ملی"),
    TEJARAT("تجارت")
}

internal object SmsFilters {
    private val accountLine = Regex("(?m)^\\s*حساب\\s*[:：]?\\s*[0-9]+\\s*$")
    private val balanceLine = Regex("(?m)^\\s*مانده\\s*[:：]?\\s*[0-9][0-9,٬]*\\s*(?:ریال)?\\s*$")
    private val mellatDepositLine = Regex("(?m)^\\s*واریز\\s*[:：]?\\s*([0-9][0-9,٬]*)\\s*(?:ریال)?\\s*$")
    private val melliDepositLine = Regex("(?m)^\\s*انتقال(?:ی)?\\s*[:：]\\s*([0-9][0-9,٬]*)\\s*\\+\\s*$")
    private val tejaratDepositLine = Regex("(?m)^\\s*واریز\\s*[:：]\\s*([0-9][0-9,٬]*)\\s*(?:ریال)?\\s*$")

    /** Normalize Persian/Arabic letter and digit variants for matching only.
     * The original SMS body is never changed before it is sent to the server.
     */
    fun normalizeText(value: String): String = value
        .replace('ك', 'ک')
        .replace('ي', 'ی')
        .replace('ى', 'ی')
        .replace("\u0640", "")
        .replace("\u200c", " ")
        .replace("\u200e", "")
        .replace("\u200f", "")
        .map { ch ->
            when (ch) {
                in '۰'..'۹' -> ('0'.code + ch.code - '۰'.code).toChar()
                in '٠'..'٩' -> ('0'.code + ch.code - '٠'.code).toChar()
                else -> ch
            }
        }
        .joinToString("")
        .lowercase()

    fun normalizeSender(value: String): String = normalizeText(value).trim()

    fun isCandidate(bank: Bank, body: String): Boolean {
        val text = normalizeText(body)
        val hasAccountAndBalance = accountLine.containsMatchIn(text) && balanceLine.containsMatchIn(text)
        if (!hasAccountAndBalance) return false

        return when (bank) {
            // Mellat's supplied SMS body does not contain the bank's name;
            // sender ID is checked separately by ConfigStore before this call.
            Bank.MELLAT -> mellatDepositLine.containsMatchIn(text)
            Bank.MELLI -> text.contains("بانک ملی") && melliDepositLine.containsMatchIn(text)
            Bank.TEJARAT -> text.contains("بانک تجارت") && tejaratDepositLine.containsMatchIn(text)
        }
    }

    /**
     * Extract the amount only after isCandidate() has accepted the bank-specific
     * deposit template. The existing BananaBot webhook parser accepts the
     * canonical form "واریز: 12345"; the app adapts the accepted SMS to that
     * shape without changing the server or bot installation.
     */
    fun extractDepositAmount(bank: Bank, body: String): Long? {
        if (!isCandidate(bank, body)) return null
        val text = normalizeText(body)
        val match = when (bank) {
            Bank.MELLAT -> mellatDepositLine.find(text)
            Bank.MELLI -> melliDepositLine.find(text)
            Bank.TEJARAT -> tejaratDepositLine.find(text)
        } ?: return null
        return match.groupValues[1].replace(",", "").replace("٬", "").toLongOrNull()
    }

    fun fingerprint(sender: String, timestamp: Long, body: String): String {
        val raw = "$sender\u0000$timestamp\u0000$body".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(raw)
            .joinToString("") { "%02x".format(it) }
    }
}
