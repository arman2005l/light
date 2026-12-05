"""Standalone tests for the bank-SMS parser in payment_webhook_server.py."""
import importlib.util
import unittest
import json
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

SERVER_FILE = Path(__file__).resolve().parents[1] / "payment_webhook_server.py"
spec = importlib.util.spec_from_file_location("payment_webhook_server", SERVER_FILE)
module = importlib.util.module_from_spec(spec)
assert spec and spec.loader
spec.loader.exec_module(module)


class PaymentWebhookParserTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.original_get_setting = module.get_setting
        cls.original_get_payment = module.get_payment_by_expected_amount
        module.get_setting = lambda key, default="": {
            "auto_payment_secret": "unit-test-secret",
            "auto_payment_enabled": "1",
        }.get(key, default)
        module.get_payment_by_expected_amount = lambda amount: None
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0), module.WebhookHandler)
        cls.thread = threading.Thread(target=cls.httpd.serve_forever, daemon=True)
        cls.thread.start()
        cls.base_url = f"http://127.0.0.1:{cls.httpd.server_address[1]}"

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        cls.thread.join(timeout=2)
        module.get_setting = cls.original_get_setting
        module.get_payment_by_expected_amount = cls.original_get_payment

    def test_mellat_template(self):
        sms = """حساب7730020107
واریز10,000,000
مانده11,299,302
05/09/11-15:31"""
        self.assertEqual(module.parse_transfer_amount_rial(sms), 10_000_000)

    def test_melli_template_with_arabic_letters_and_plus(self):
        sms = """بانك ملي ايران
انتقالي:700,000,000+
حساب:80002
مانده:782,960,194
0911-15:25"""
        self.assertEqual(module.parse_transfer_amount_rial(sms), 700_000_000)

    def test_tejarat_template(self):
        sms = """*بانک تجارت*
حساب: 0279048554395
واریز: 5,000,000 ریال
از طريق: شتاب
مانده: 6,273,561 ریال
1405/09/06
20:52"""
        self.assertEqual(module.parse_transfer_amount_rial(sms), 5_000_000)

    def test_persian_digits_are_supported(self):
        sms = """حساب: ۱۲۳۴۵
واریز: ۱,۲۵۰,۰۰۰
مانده: ۲,۰۰۰,۰۰۰"""
        self.assertEqual(module.parse_transfer_amount_rial(sms), 1_250_000)

    def test_melli_outgoing_transfer_is_rejected(self):
        sms = """بانک ملی ایران
انتقالی:700,000,000-
حساب:80002
مانده:782,960,194"""
        self.assertIsNone(module.parse_transfer_amount_rial(sms))

    def test_non_bank_message_is_rejected(self):
        self.assertIsNone(module.parse_transfer_amount_rial("رمز پویا 123456 واریز 500000"))

    def test_balance_is_not_mistaken_for_transfer(self):
        sms = """*بانک تجارت*
حساب: 0279048554395
مانده: 6,273,561 ریال
1405/09/06
20:52"""
        self.assertIsNone(module.parse_transfer_amount_rial(sms))

    def test_amount_label_must_be_on_its_own_line_for_supported_templates(self):
        sms = """بانک تجارت
حساب: 12345
متن تبلیغاتی واریز: 5,000,000 ریال
مانده: 8,000,000 ریال"""
        self.assertIsNone(module.parse_transfer_amount_rial(sms))

    def test_original_documented_melli_test_sms_remains_supported(self):
        sms = "بانک ملی 656,755 :انتقال حساب 9,790,323 :مانده 0306-08:44"
        self.assertEqual(module.parse_transfer_amount_rial(sms), 656_755)

    def test_webhook_route_accepts_contract_and_extracts_rial_amount(self):
        sms = """*بانک تجارت*
حساب: 0279048554395
واریز: 5,000,000 ریال
مانده: 6,273,561 ریال"""
        payload = json.dumps({"sms_body": sms}).encode("utf-8")
        request = urllib.request.Request(
            self.base_url + "/webhook/payment/",
            data=payload,
            headers={
                "Content-Type": "application/json",
                "X-Webhook-Secret": "unit-test-secret",
            },
            method="POST",
        )
        with urllib.request.urlopen(request, timeout=3) as response:
            data = json.loads(response.read().decode("utf-8"))
        self.assertEqual(data["amount_rial"], 5_000_000)
        self.assertFalse(data["matched"])

    def test_webhook_rejects_wrong_secret(self):
        payload = json.dumps({"sms_body": "test"}).encode("utf-8")
        request = urllib.request.Request(
            self.base_url + "/webhook/payment/",
            data=payload,
            headers={
                "Content-Type": "application/json",
                "X-Webhook-Secret": "wrong-secret",
            },
            method="POST",
        )
        with self.assertRaises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(request, timeout=3)
        self.assertEqual(error.exception.code, 401)


if __name__ == "__main__":
    unittest.main(verbosity=2)
