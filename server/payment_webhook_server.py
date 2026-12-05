"""Standalone auto-payment (bank SMS) webhook server.

Runs as its own systemd service (bananabot-webhook) on its OWN port —
deliberately separate from the web panel's port, so it can be exposed,
firewalled, or reconfigured independently. Uses ONLY the Python standard
library (http.server, sqlite3, urllib) so it has zero third-party
dependencies and doesn't share a process (or a port) with either the bot
or the Django web panel.

The port is read from the shared `settings` DB table (key:
auto_payment_port) once at startup. Changing it from the bot's own admin
settings menu (⚙️ تنظیمات ربات → 🔌 پورت وبهوک پرداخت خودکار) restarts this
service automatically so the new port takes effect right away — see
bot/handlers/admin.py's cfg_save_value.

Enabling/disabling auto-payment itself (auto_payment_enabled) does NOT
require a restart: this process keeps running either way and just replies
"disabled" while it's off, so toggling it is instant.
"""

import collections
import hmac
import json
import logging
import os
import re
import sqlite3
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

try:
    import psycopg2
    from psycopg2.extras import DictCursor
except ImportError:
    psycopg2 = None
    DictCursor = None

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] payment_webhook: %(message)s",
    stream=sys.stdout,
)
logger = logging.getLogger("payment_webhook")

BASE_DIR = Path(__file__).resolve().parent
DB_PATH = os.environ.get("DATABASE_PATH", "data/bot.db")
if not os.path.isabs(DB_PATH):
    DB_PATH = str(BASE_DIR / DB_PATH)
BOT_TOKEN = os.environ.get("BOT_TOKEN", "")
DB_TYPE = os.environ.get("DB_TYPE", "sqlite").strip().strip('\'"').lower()

TELEGRAM_API_BASE = "https://api.telegram.org"

# Bank-specific SMS parsers. We deliberately match the transfer/deposit line
# rather than searching for the first number: account and balance values must
# never be mistaken for the transferred amount.
_PERSIAN_DIGITS = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")


def _normalize_bank_sms(value: str) -> str:
    value = value.translate(_PERSIAN_DIGITS)
    return (
        value.replace("ك", "ک")
        .replace("ي", "ی")
        .replace("ى", "ی")
        .replace("\u200c", " ")
        .replace("\u200e", "")
        .replace("\u200f", "")
        .replace("\u202a", "")
        .replace("\u202c", "")
    )


def _amount_from_line(pattern: re.Pattern[str], text: str) -> int | None:
    match = pattern.search(text)
    if not match:
        return None
    digits = match.group(1).replace(",", "").replace("٬", "")
    try:
        amount = int(digits)
    except ValueError:
        return None
    return amount if amount > 0 else None


# Bank Mellat sample:
#   حساب7730020107\nواریز10,000,000\nمانده11,299,302\n05/09/11-15:31
_MELLAT_DEPOSIT_RE = re.compile(
    r"(?im)^\s*واریز\s*[:：]?\s*([0-9][0-9,٬]*)\s*(?:ریال)?\s*$"
)
_ACCOUNT_LINE_RE = re.compile(r"(?im)^\s*حساب\s*[:：]?\s*[0-9]+\s*$")
_BALANCE_LINE_RE = re.compile(
    r"(?im)^\s*مانده\s*[:：]?\s*[0-9][0-9,٬]*\s*(?:ریال)?\s*$"
)

# Bank Melli sample uses Arabic Yeh in "انتقالي" and a trailing plus sign:
#   بانك ملي ايران\nانتقالي:700,000,000+\nحساب:80002\nمانده:782,960,194
_MELLI_DEPOSIT_RE = re.compile(
    r"(?im)^\s*انتقال(?:ی)?\s*[:：]\s*([0-9][0-9,٬]*)\s*\+\s*$"
)

# Bank Tejarat sample explicitly names the bank and labels the amount in Rial.
_TEJARAT_DEPOSIT_RE = re.compile(
    r"(?im)^\s*واریز\s*[:：]\s*([0-9][0-9,٬]*)\s*(?:ریال)?\s*$"
)

# Compatibility with the older documented/test SMS shape:
#   بانک ملی 656,755 :انتقال حساب ... :مانده ...
_LEGACY_MELLI_AMOUNT_RE = re.compile(r"([0-9][0-9,٬]*)\s*[:：]\s*انتقال(?:ی)?")


def parse_transfer_amount_rial(sms_text: str) -> int | None:
    """Return a verified incoming amount in Rial for the supported banks.

    Supported formats are the supplied Mellat, Melli and Tejarat templates.
    The parser requires each bank's surrounding structural markers and only
    reads the amount on the explicit deposit/transfer line. It never falls
    back to arbitrary numbers elsewhere in the SMS.
    """
    if not sms_text:
        return None
    text = _normalize_bank_sms(sms_text)

    # Mellat does not include its name in the supplied SMS body, so its
    # recognizable account + deposit + balance layout is used here. The app
    # additionally enforces the configured Mellat sender ID before forwarding.
    if (
        _ACCOUNT_LINE_RE.search(text)
        and _BALANCE_LINE_RE.search(text)
    ):
        amount = _amount_from_line(_MELLAT_DEPOSIT_RE, text)
        if amount is not None:
            return amount

    # National Bank: require its bank heading, account and balance, and the
    # positive (+) transfer marker. A negative/outgoing transfer is rejected.
    if re.search(r"بانک\s*ملی(?:\s*ایران)?", text):
        if _ACCOUNT_LINE_RE.search(text) and _BALANCE_LINE_RE.search(text):
            amount = _amount_from_line(_MELLI_DEPOSIT_RE, text)
            if amount is not None:
                return amount

        # Keep compatibility with the synthetic legacy national-bank example
        # included in the original server's manual test instructions. It is
        # accepted only when the national-bank heading, account and balance
        # labels are all present.
        if "حساب" in text and "مانده" in text and "انتقال" in text:
            legacy = _amount_from_line(_LEGACY_MELLI_AMOUNT_RE, text)
            if legacy is not None:
                return legacy

    # Tejarat: require the bank name, account and balance lines, then read
    # only its explicit "واریز" line.
    if (
        "بانک تجارت" in text
        and _ACCOUNT_LINE_RE.search(text)
        and _BALANCE_LINE_RE.search(text)
    ):
        amount = _amount_from_line(_TEJARAT_DEPOSIT_RE, text)
        if amount is not None:
            return amount

    return None


@contextmanager
def get_conn():
    if DB_TYPE == "postgres" and psycopg2 is not None:
        conn = psycopg2.connect(
            dbname=os.environ.get("DB_NAME", "bananabot"),
            user=os.environ.get("DB_USER", "bananabot"),
            password=os.environ.get("DB_PASS", ""),
            host=os.environ.get("DB_HOST", "127.0.0.1"),
            port=os.environ.get("DB_PORT", "5432"),
            connect_timeout=5,
        )

        class PgCursor:
            def __init__(self, cur):
                self._cur = cur

            @property
            def rowcount(self):
                return self._cur.rowcount

            def fetchone(self):
                row = self._cur.fetchone()
                return dict(row) if row else None

            def fetchall(self):
                rows = self._cur.fetchall()
                return [dict(r) for r in rows] if rows else []

        class PgConn:
            def __init__(self, c):
                self._conn = c

            def execute(self, query, params=()):
                q = query.replace("?", "%s")
                q = q.replace("datetime('now')", "TO_CHAR(CURRENT_TIMESTAMP AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS')")
                cur = self._conn.cursor(cursor_factory=DictCursor)
                cur.execute(q, params)
                return PgCursor(cur)

            def commit(self):
                self._conn.commit()

            def rollback(self):
                self._conn.rollback()

        wrapper = PgConn(conn)
        try:
            yield wrapper
            wrapper.commit()
        except Exception:
            wrapper.rollback()
            raise
        finally:
            conn.close()
    else:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        conn.row_factory = sqlite3.Row
        try:
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise
        finally:
            conn.close()


def get_setting(key: str, default: str = "") -> str:
    with get_conn() as conn:
        row = conn.execute("SELECT value FROM settings WHERE key = ?", (key,)).fetchone()
    return row["value"] if row else default


def get_payment_by_expected_amount(amount: int) -> dict | None:
    with get_conn() as conn:
        row = conn.execute(
            "SELECT py.*, u.telegram_id FROM payments py JOIN users u ON py.user_id = u.id "
            "WHERE py.expected_amount = ? AND py.status = 'pending' "
            "AND (py.expires_at IS NULL OR py.expires_at > datetime('now')) "
            "ORDER BY py.id DESC LIMIT 1",
            (amount,),
        ).fetchone()
    return dict(row) if row else None


def approve_payment(payment_id: int) -> bool:
    """Atomically moves a payment from 'pending' to 'approved'. The
    previous version here did a SELECT to check status, THEN a separate
    UPDATE with no status condition — despite the docstring's claim, that
    is NOT race-safe: two concurrent approvals (e.g. this webhook and a
    human admin clicking approve at the same instant) could both pass the
    SELECT check before either UPDATE runs, double-crediting the user's
    balance. The WHERE clause on the UPDATE itself is what makes this
    actually atomic — only one caller's UPDATE can ever match the row."""
    with get_conn() as conn:
        cur = conn.execute(
            "UPDATE payments SET status='approved', admin_note='تایید خودکار (پیامک بانکی)' "
            "WHERE id=? AND status='pending'",
            (payment_id,),
        )
        if cur.rowcount == 0:
            return False
        row = conn.execute("SELECT * FROM payments WHERE id = ?", (payment_id,)).fetchone()
        conn.execute(
            "UPDATE users SET balance = balance + ? WHERE id=?",
            (row["amount"], row["user_id"]),
        )
        conn.commit()
        return True


def get_product(product_id: int) -> dict | None:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM products WHERE id = ?", (product_id,)).fetchone()
    return dict(row) if row else None


def get_reseller_plan(plan_id: int) -> dict | None:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM reseller_plans WHERE id = ?", (plan_id,)).fetchone()
    return dict(row) if row else None


def get_user_balance(user_id: int) -> int:
    with get_conn() as conn:
        row = conn.execute("SELECT balance FROM users WHERE id = ?", (user_id,)).fetchone()
    return row["balance"] if row else 0


def send_telegram_message(chat_id: int, text: str, reply_markup: dict | None = None):
    if not BOT_TOKEN:
        logger.warning("BOT_TOKEN not available to this process — cannot notify user %s.", chat_id)
        return
    payload = {"chat_id": chat_id, "text": text}
    if reply_markup:
        payload["reply_markup"] = reply_markup
    req = urllib.request.Request(
        f"{TELEGRAM_API_BASE}/bot{BOT_TOKEN}/sendMessage",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        urllib.request.urlopen(req, timeout=10)
    except (urllib.error.URLError, TimeoutError):
        logger.exception("Failed to notify user %s", chat_id)


def notify_payment_approved(payment: dict):
    telegram_id = payment.get("telegram_id")
    if not telegram_id:
        return
    text = f"✅ پرداخت شما تأیید شد.\n💰 موجودی: {get_user_balance(payment['user_id']):,} تومان"
    reply_markup = None
    if payment.get("renew_sub_id"):
        text += f"\n\nحالا می‌توانید تمدید سرویس #{payment['renew_sub_id']} را تکمیل کنید 👇"
        reply_markup = {"inline_keyboard": [[
            {"text": "🔁 تکمیل تمدید سرویس", "callback_data": f"svc_renew_ok:{payment['renew_sub_id']}"},
        ]]}
    elif payment.get("reseller_plan_id"):
        plan = get_reseller_plan(payment["reseller_plan_id"])
        if plan:
            text += f"\n\nحالا می‌توانید خرید/تمدید نمایندگی «{plan['name']}» را تکمیل کنید 👇"
            reply_markup = {"inline_keyboard": [[
                {"text": "🤝 تکمیل خرید/تمدید نمایندگی", "callback_data": f"res_confirm:{payment['reseller_plan_id']}"},
            ]]}
    elif payment.get("product_id"):
        product = get_product(payment["product_id"])
        if product:
            text += f"\n\nحالا می‌توانید خرید «{product['name']}» را تکمیل کنید 👇"
            reply_markup = {"inline_keyboard": [[
                {"text": "🛒 تکمیل خرید", "callback_data": f"confirm_buy:{payment['product_id']}"},
            ]]}
    send_telegram_message(int(telegram_id), text, reply_markup)


_RATE_LIMIT_WINDOW = 60  # seconds
_RATE_LIMIT_MAX_REQUESTS = 30  # max 30 requests per minute per IP
_ip_request_history = collections.defaultdict(list)
_rate_limit_lock = threading.Lock()


def _is_rate_limited(ip: str) -> bool:
    now = time.time()
    with _rate_limit_lock:
        timestamps = _ip_request_history[ip]
        cutoff = now - _RATE_LIMIT_WINDOW
        _ip_request_history[ip] = [t for t in timestamps if t > cutoff]
        if len(_ip_request_history[ip]) >= _RATE_LIMIT_MAX_REQUESTS:
            return True
        _ip_request_history[ip].append(now)
        if len(_ip_request_history) > 1000:
            for k in list(_ip_request_history.keys()):
                if not _ip_request_history[k]:
                    del _ip_request_history[k]
        return False


class WebhookHandler(BaseHTTPRequestHandler):
    server_version = "BananaBotPaymentWebhook/1.0"
    MAX_BODY_SIZE = 64 * 1024  # 64 KB limit

    def log_message(self, fmt, *args):
        logger.info("%s - %s", self.address_string(), fmt % args)

    def _json_response(self, status: int, payload: dict):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        client = self.client_address[0]
        if _is_rate_limited(client):
            self._json_response(429, {"ok": False, "error": "rate_limited"})
            return
        # Simple health check — hit this in a browser to confirm the
        # service is up and listening on the right port.
        self._json_response(200, {"ok": True, "service": "bananabot-payment-webhook"})

    def _read_body(self) -> bytes:
        try:
            length = int(self.headers.get("Content-Length", 0) or 0)
        except ValueError:
            return b""
        if length > self.MAX_BODY_SIZE:
            logger.warning("Rejected request: body size %d exceeds limit %d", length, self.MAX_BODY_SIZE)
            return b""
        return self.rfile.read(length) if length > 0 else b""

    def _extract_sms_text(self, raw_body: bytes) -> str | None:
        """Tries a few ways to pull the SMS text out of the request body,
        since not every SMS-forwarding app sends clean
        {"sms_body": "..."} JSON exactly as documented — some send
        form-urlencoded fields, and some just send the raw SMS text with
        no wrapper at all. Logs which shape actually showed up so this can
        be tightened later if needed."""
        text = raw_body.decode("utf-8", errors="replace")

        # 1) Proper JSON: {"sms_body": "..."}
        try:
            payload = json.loads(text)
            if isinstance(payload, dict) and "sms_body" in payload:
                return (payload.get("sms_body") or "").strip()
        except ValueError:
            pass

        # 1b) Almost-JSON: some forwarder apps build the JSON by naively
        # substituting the raw SMS text into a template without escaping
        # embedded newlines/quotes — real bank SMS are multi-line, so this
        # is common. That makes it technically invalid JSON (raw control
        # characters aren't allowed inside a JSON string, so json.loads
        # above fails), but the {"sms_body": "...."} shape is still clearly
        # recognizable, so pull the value out directly instead of falling
        # through to the "use the whole raw body" last resort below.
        match = re.search(r'"sms_body"\s*:\s*"(.*)"\s*\}\s*$', text, re.DOTALL)
        if match:
            return match.group(1).strip()

        # 2) application/x-www-form-urlencoded: sms_body=...
        content_type = self.headers.get("Content-Type", "")
        if "form-urlencoded" in content_type or "=" in text:
            parsed = urllib.parse.parse_qs(text)
            if "sms_body" in parsed and parsed["sms_body"]:
                return parsed["sms_body"][0].strip()

        # 3) Last resort: some forwarder apps are misconfigured and send
        # the raw SMS text with no wrapper at all — if the body itself
        # looks like it contains a transfer amount, just use it directly.
        if text.strip():
            return text.strip()

        return None

    def do_POST(self):
        client = self.client_address[0]
        if _is_rate_limited(client):
            logger.warning("Rate limit exceeded for %s", client)
            self._json_response(429, {"ok": False, "error": "rate_limited"})
            return

        if self.path.rstrip("/") != "/webhook/payment":
            logger.warning("Request to unknown path %r from %s — check the forwarder app's URL.", self.path, client)
            self._json_response(404, {"ok": False, "error": "not_found"})
            return

        raw_body = self._read_body()  # always drain the body, even if we reject below
        logger.info("Incoming webhook POST from %s (%d bytes body).", client, len(raw_body))

        configured_secret = get_setting("auto_payment_secret", "")
        if not configured_secret:
            logger.warning("Rejected request from %s: no auto_payment_secret configured yet.", client)
            self._json_response(403, {"ok": False, "error": "not_configured"})
            return

        provided_secret = self.headers.get("X-Webhook-Secret", "")
        if not provided_secret or not hmac.compare_digest(provided_secret, configured_secret):
            # Never log a supplied secret: misconfigured logs often outlive
            # the credential and become an avoidable credential leak.
            logger.warning("Rejected request from %s: missing/incorrect webhook secret.", client)
            self._json_response(401, {"ok": False, "error": "unauthorized"})
            return

        if get_setting("auto_payment_enabled", "0") != "1":
            logger.info("Request from %s ignored: auto-payment is currently disabled in bot settings.", client)
            self._json_response(200, {"ok": False, "error": "auto_payment_disabled"})
            return

        sms_text = self._extract_sms_text(raw_body)
        if not sms_text:
            logger.warning("Request from %s had an empty/unparsable body.", client)
            self._json_response(400, {"ok": False, "error": "invalid_body"})
            return

        # SMS bodies contain financial and account data. Never put the raw
        # message into logs; log only the parser outcome.
        amount_rial = parse_transfer_amount_rial(sms_text)
        if amount_rial is None:
            logger.warning("Received SMS did not match a supported deposit template.")
            self._json_response(200, {"ok": False, "error": "amount_not_found"})
            return

        payment = get_payment_by_expected_amount(amount_rial)
        if not payment:
            logger.info("Parsed amount %s rial — no pending auto-payment is currently expecting exactly this.", amount_rial)
            self._json_response(200, {"ok": False, "matched": False, "amount_rial": amount_rial})
            return

        if not approve_payment(payment["id"]):
            logger.info("Amount %s rial matched payment #%s, but it was already handled by then.", amount_rial, payment["id"])
            self._json_response(200, {"ok": False, "error": "already_handled", "payment_id": payment["id"]})
            return

        notify_payment_approved(payment)
        try:
            from services.payment_notifier import notify_admins_payment_success_sync
            notify_admins_payment_success_sync(payment["id"])
        except Exception as notify_err:
            logger.warning("Could not send admin payment alert from webhook server: %s", notify_err)
        logger.info("Auto-approved payment #%s for %s rial.", payment["id"], amount_rial)
        self._json_response(200, {
            "ok": True, "matched": True,
            "payment_id": payment["id"], "amount_rial": amount_rial,
        })


def main():
    port = int(get_setting("auto_payment_port", "8100") or "8100")
    server = ThreadingHTTPServer(("0.0.0.0", port), WebhookHandler)
    logger.info("Payment webhook server listening on 0.0.0.0:%s (DB: %s)", port, DB_PATH)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        server.shutdown()


if __name__ == "__main__":
    main()
