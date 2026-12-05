package ir.smsbridge

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var baseUrlInput: EditText
    private lateinit var portInput: EditText
    private lateinit var secretInput: EditText
    private lateinit var mellatInput: EditText
    private lateinit var melliInput: EditText
    private lateinit var tejaratInput: EditText
    private lateinit var enabledSwitch: Switch
    private lateinit var permissionStatus: TextView
    private lateinit var sendersStatus: TextView
    private lateinit var eventStatus: TextView
    private lateinit var testButton: Button

    private val io = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(label("SMS Bridge", 26, bold = true))
        root.addView(label("فوروارد پیامک‌های واریز بانک‌های ملت، ملی و تجارت به وب‌هوک پرداخت.", 14))
        root.addView(gap(14))

        root.addView(label("آدرس پایه سرور", 16, bold = true))
        baseUrlInput = edit("مثلاً https://pay.example.ir", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        root.addView(baseUrlInput)
        root.addView(label("فقط دامنه یا IP را وارد کن؛ مسیر وب‌هوک خودکار اضافه می‌شود.", 12))

        root.addView(label("پورت عمومی وب‌هوک روی سرور", 16, bold = true))
        portInput = edit("8100", InputType.TYPE_CLASS_NUMBER)
        root.addView(portInput)
        root.addView(label("اتصال مستقیم معمولاً 8100 است؛ اگر HTTPS را با reverse proxy ارائه می‌کنی، پورت عمومی آن (معمولاً 443) را وارد کن.", 12))

        root.addView(label("رمز وب‌هوک (Webhook Secret)", 16, bold = true))
        secretInput = edit("برای تغییر رمز، مقدار جدید را وارد کن", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        root.addView(secretInput)
        root.addView(label("رمز روی گوشی با Android Keystore رمزنگاری می‌شود. خالی گذاشتن یعنی حفظ رمز قبلی.", 12))

        root.addView(gap(12))
        root.addView(label("شناسه فرستنده‌های مجاز", 18, bold = true))
        root.addView(label("برای هر بانک Sender ID یا نام فرستنده را دقیقاً وارد کن. چند شناسه را با خط جدید یا کاما جدا کن.", 13))

        root.addView(label("بانک ملت", 15, bold = true))
        mellatInput = edit("مثلاً شناسه یا نام فرستنده پیامک ملت", InputType.TYPE_CLASS_TEXT)
        root.addView(mellatInput)

        root.addView(label("بانک ملی", 15, bold = true))
        melliInput = edit("مثلاً شناسه یا نام فرستنده پیامک ملی", InputType.TYPE_CLASS_TEXT)
        root.addView(melliInput)

        root.addView(label("بانک تجارت", 15, bold = true))
        tejaratInput = edit("مثلاً شناسه یا نام فرستنده پیامک تجارت", InputType.TYPE_CLASS_TEXT)
        root.addView(tejaratInput)

        root.addView(gap(10))
        enabledSwitch = Switch(this).apply {
            text = "فعال‌سازی فوروارد پیامک"
            textSize = 16f
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(enabledSwitch)

        val saveButton = Button(this).apply { text = "ذخیره تنظیمات" }
        root.addView(saveButton, matchWrap())

        testButton = Button(this).apply { text = "بررسی اتصال به سرور" }
        root.addView(testButton, matchWrap())

        root.addView(gap(12))
        root.addView(label("وضعیت مجوز پیامک", 15, bold = true))
        permissionStatus = label("", 13)
        root.addView(permissionStatus)
        val permissionButton = Button(this).apply { text = "درخواست مجوز دریافت پیامک برای شناسایی فرستنده‌ها" }
        root.addView(permissionButton, matchWrap())
        permissionButton.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), REQUEST_SMS_PERMISSION)
            } else {
                Toast.makeText(this, "مجوز از قبل فعال است.", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(label("Sender IDهای دیده‌شده روی گوشی", 15, bold = true))
        root.addView(label("در زمان راه‌اندازی، شناسه فرستنده پیامک‌های ورودی فقط به‌صورت محلی نمایش داده می‌شود؛ متن پیامک ذخیره نمی‌شود.", 12))
        sendersStatus = label("", 13)
        root.addView(sendersStatus)
        val refreshButton = Button(this).apply { text = "به‌روزرسانی فهرست فرستنده‌ها" }
        root.addView(refreshButton, matchWrap())

        root.addView(label("آخرین وضعیت ارسال", 15, bold = true))
        eventStatus = label("", 13)
        root.addView(eventStatus)

        root.addView(gap(8))
        root.addView(label("مسیر ثابت وب‌هوک: /webhook/payment/", 12, bold = true))
        root.addView(label("بدنه ارسالی: {\"sms_body\":\"متن کامل پیامک\"} | هدر: X-Webhook-Secret", 12))

        loadForm()
        updateRuntimeStatus()
        updateLocalStatus()

        saveButton.setOnClickListener { saveForm(showToast = true) }
        testButton.setOnClickListener { testConnection() }
        refreshButton.setOnClickListener { updateLocalStatus() }

        enabledSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), REQUEST_SMS_PERMISSION)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::permissionStatus.isInitialized) updateRuntimeStatus()
        if (::sendersStatus.isInitialized) updateLocalStatus()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_SMS_PERMISSION) {
            updateRuntimeStatus()
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "مجوز دریافت پیامک فعال شد.", Toast.LENGTH_SHORT).show()
            } else {
                enabledSwitch.isChecked = false
                Toast.makeText(this, "بدون مجوز RECEIVE_SMS دریافت پیامک ممکن نیست.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadForm() {
        val config = ConfigStore.read(this)
        baseUrlInput.setText(config.baseUrl)
        portInput.setText(config.port.toString())
        mellatInput.setText(config.mellatSenders)
        melliInput.setText(config.melliSenders)
        tejaratInput.setText(config.tejaratSenders)
        enabledSwitch.isChecked = config.enabled
    }

    private fun saveForm(showToast: Boolean): Boolean {
        val base = baseUrlInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull()
        val secret = secretInput.text.toString()
        val enable = enabledSwitch.isChecked

        try {
            require(port != null && port in 1..65535) { "پورت باید عددی بین 1 تا 65535 باشد." }
            ConfigStore.buildWebhookUrl(base, port)
            if (enable) {
                require(secret.isNotBlank() || ConfigStore.secret(this).isNotBlank()) { "رمز وب‌هوک را وارد کن." }
                require(
                    mellatInput.text.isNotBlank() || melliInput.text.isNotBlank() || tejaratInput.text.isNotBlank()
                ) { "برای فعال‌سازی، حداقل یک Sender ID وارد کن." }
                require(checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED) {
                    "مجوز دریافت پیامک هنوز داده نشده است."
                }
            }

            ConfigStore.save(
                context = this,
                baseUrl = base,
                port = port,
                newSecret = secret,
                enabled = enable,
                mellatSenders = mellatInput.text.toString(),
                melliSenders = melliInput.text.toString(),
                tejaratSenders = tejaratInput.text.toString()
            )
            secretInput.setText("")
            if (showToast) Toast.makeText(this, "تنظیمات ذخیره شد.", Toast.LENGTH_SHORT).show()
            updateLocalStatus()
            return true
        } catch (error: Exception) {
            Toast.makeText(this, error.message ?: "تنظیمات معتبر نیست.", Toast.LENGTH_LONG).show()
            return false
        }
    }

    private fun testConnection() {
        if (!saveForm(showToast = false)) return
        testButton.isEnabled = false
        eventStatus.text = "در حال بررسی اتصال..."

        io.execute {
            var connection: HttpURLConnection? = null
            val result = try {
                connection = (URL(ConfigStore.healthUrl(this)).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    instanceFollowRedirects = false
                }
                val code = connection.responseCode
                val response = (if (code in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.take(180).orEmpty()
                if (code in 200..299) "اتصال برقرار است؛ HTTP $code\n$response" else "پاسخ سرور: HTTP $code\n$response"
            } catch (error: Exception) {
                "اتصال ناموفق: ${error.message ?: error.javaClass.simpleName}"
            } finally {
                connection?.disconnect()
            }

            runOnUiThread {
                eventStatus.text = result
                testButton.isEnabled = true
            }
        }
    }

    private fun updateRuntimeStatus() {
        val granted = checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        permissionStatus.text = if (granted) "دریافت پیامک مجاز است." else "مجوز RECEIVE_SMS داده نشده است. برای فعال‌سازی فوروارد، کلید فعال‌سازی را روشن کن و مجوز را بده."
    }

    private fun updateLocalStatus() {
        val senders = ConfigStore.seenSenders(this)
        sendersStatus.text = if (senders.isEmpty()) "هنوز فرستنده‌ای ثبت نشده؛ یک پیامک بانکی دریافت کن." else senders.joinToString("\n") { "• $it" }
        eventStatus.text = ConfigStore.lastStatus(this)
    }

    private fun label(text: String, size: Int, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        setTextColor(0xFF17231F.toInt())
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(5), 0, dp(5))
    }

    private fun edit(hint: String, inputType: Int): EditText = EditText(this).apply {
        this.hint = hint
        this.inputType = inputType
        textSize = 15f
        setSingleLine(false)
        minHeight = dp(48)
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }

    private fun gap(height: Int) = TextView(this).apply { height.let { layoutParams = LinearLayout.LayoutParams(1, dp(it)) } }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    companion object {
        private const val REQUEST_SMS_PERMISSION = 71
    }
}
