package ir.smsbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.Data
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: Exception) {
            return
        }
        if (messages.isNullOrEmpty()) return

        val sender = messages.firstOrNull()?.originatingAddress.orEmpty()
        if (sender.isBlank()) return

        // Only sender metadata is kept for setup; message bodies are not logged or saved in preferences.
        ConfigStore.recordSeenSender(context, sender)
        if (!ConfigStore.isEnabled(context)) return

        val bank = ConfigStore.findBankForSender(context, sender) ?: return
        val body = messages.joinToString(separator = "") { it.messageBody.orEmpty() }
        if (body.isBlank() || !SmsFilters.isCandidate(bank, body)) return

        val timestamp = messages.firstOrNull()?.timestampMillis ?: System.currentTimeMillis()
        val fingerprint = SmsFilters.fingerprint(sender, timestamp, body)
        if (!ConfigStore.markSmsSeen(context, fingerprint)) return

        val input = Data.Builder()
            .putString(WebhookWorker.KEY_BODY, body)
            .putString(WebhookWorker.KEY_SENDER, sender)
            .putString(WebhookWorker.KEY_BANK, bank.title)
            .build()

        val request = OneTimeWorkRequest.Builder(WebhookWorker::class.java)
            .setInputData(input)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            "smsbridge-$fingerprint",
            ExistingWorkPolicy.KEEP,
            request
        )
    }
}
