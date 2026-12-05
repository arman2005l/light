package ir.smsbridge

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class WebhookWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val body = inputData.getString(KEY_BODY).orEmpty()
        val sender = inputData.getString(KEY_SENDER).orEmpty()
        val bank = inputData.getString(KEY_BANK).orEmpty()
        if (body.isBlank()) {
            ConfigStore.recordStatus(applicationContext, "پیام خالی بود؛ ارسال انجام نشد")
            return Result.failure()
        }

        val secret = ConfigStore.secret(applicationContext)
        if (secret.isBlank()) {
            ConfigStore.recordStatus(applicationContext, "رمز وب‌هوک تنظیم نشده است")
            return Result.failure()
        }

        var connection: HttpURLConnection? = null
        try {
            val endpoint = ConfigStore.webhookUrl(applicationContext)
            connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 12_000
                readTimeout = 12_000
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("X-Webhook-Secret", secret)
            }

            // The currently installed BananaBot webhook only parses the canonical
        // "واریز: <amount>" / "انتقال: <amount>" syntax. Keep the bot/server
        // untouched: after strict bank + sender filtering, adapt the SMS to the
        // exact syntax its existing parser understands.
        val parsedBank = when (bank) {
            Bank.MELLAT.title -> Bank.MELLAT
            Bank.MELLI.title -> Bank.MELLI
            Bank.TEJARAT.title -> Bank.TEJARAT
            else -> null
        }
        val amount = parsedBank?.let { SmsFilters.extractDepositAmount(it, body) }
        if (amount == null || amount <= 0L) {
            ConfigStore.recordStatus(applicationContext, "قالب پیامک یا مبلغ معتبر نبود؛ ارسال انجام نشد")
            return Result.failure()
        }
        val compatibleSms = "واریز: $amount"
        val payload = JSONObject().put("sms_body", compatibleSms).toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }

            val code = connection.responseCode
            if (code in 200..299) {
                ConfigStore.recordStatus(
                    applicationContext,
                    "ارسال به وب‌هوک موفق؛ بانک $bank؛ فرستنده $sender؛ HTTP $code"
                )
                // matched=false is still a successful delivery to the webhook; it is not a reason to resend.
                return Result.success()
            }

            val detail = "HTTP $code"
            ConfigStore.recordStatus(applicationContext, "ارسال ناموفق؛ بانک $bank؛ $detail")
            return if (code in listOf(401, 403, 404, 408, 429) || code in 500..599) Result.retry() else Result.failure()
        } catch (error: IOException) {
            ConfigStore.recordStatus(applicationContext, "خطای شبکه؛ ارسال در صف تلاش مجدد قرار گرفت")
            return Result.retry()
        } catch (error: Exception) {
            ConfigStore.recordStatus(applicationContext, "خطای تنظیمات یا درخواست وب‌هوک: ${error.javaClass.simpleName}")
            return Result.failure()
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        const val KEY_BODY = "sms_body"
        const val KEY_SENDER = "sender"
        const val KEY_BANK = "bank"
    }
}
