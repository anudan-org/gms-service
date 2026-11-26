"""Payment system simulator for the Anudan disbursement payment integration.

Accepts payment requests, stores them in payments.json and, after a delay, calls the
request's callbackUrl (the grant system's webhook) with status PAID or FAILED.
Standard library only.  See docs/payment-integration/DISBURSEMENT_PAYMENT_INTEGRATION.md
section 6 (paths relative to the gmsservice repository root).

    python tools/payment-simulator/simulator.py --port 8090 --delay 300 --fail-rate 0.0
"""

import argparse
import base64
import json
import random
import re
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
MAX_CALLBACK_ATTEMPTS = 5

lock = threading.Lock()
args = None
config = {}
payments = {}  # externalReference -> payment record


def now_iso():
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def log(message):
    print(f"[{datetime.now().strftime('%H:%M:%S')}] {message}", flush=True)


# --- storage -----------------------------------------------------------------

def load_payments():
    path = Path(args.db)
    if path.exists():
        payments.update(json.loads(path.read_text(encoding="utf-8")))
        log(f"Loaded {len(payments)} payment(s) from {path}")


def save_payments():
    path = Path(args.db)
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(payments, indent=2), encoding="utf-8")
    tmp.replace(path)


def next_reference():
    numbers = [int(ref.split("-")[1]) for ref in payments if re.match(r"^SIM-\d+$", ref)]
    return f"SIM-{(max(numbers) + 1 if numbers else 1):06d}"


# --- webhook callback --------------------------------------------------------

def load_config():
    path = Path(args.config)
    if not path.exists():
        return {}
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except ValueError as e:
        log(f"{path} is not valid JSON: {e}")
        return config


def credentials_for(tenant_code):
    # Re-read on every callback so credentials can be added or fixed without restarting.
    global config
    config = load_config()
    tenant = config.get("tenants", {}).get(tenant_code)
    if not tenant:
        return None
    return tenant.get("username"), tenant.get("password")


def send_callback(payment):
    """POST the outcome to callbackUrl. Returns (ok, detail). Caller holds no lock."""
    body = {
        "requestId": payment["requestId"],
        "externalReference": payment["externalReference"],
        "status": payment["outcome"],
        "paidAmount": payment["amount"] if payment["outcome"] == "PAID" else None,
        "paidOn": now_iso() if payment["outcome"] == "PAID" else None,
        "paymentReference": payment.get("paymentReference"),
        "message": payment.get("outcomeMessage"),
    }
    headers = {"Content-Type": "application/json", "X-TENANT-CODE": payment.get("tenantCode") or ""}
    creds = credentials_for(payment.get("tenantCode"))
    if creds:
        token = base64.b64encode(f"{creds[0]}:{creds[1]}".encode("utf-8")).decode("ascii")
        headers["Authorization"] = f"Basic {token}"
    else:
        log(f"No credentials configured for tenant {payment.get('tenantCode')!r}; callback will be rejected")

    request = urllib.request.Request(payment["callbackUrl"], data=json.dumps(body).encode("utf-8"),
                                     headers=headers, method="POST")
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return True, f"HTTP {response.status}: {response.read().decode('utf-8', 'replace')}"
    except urllib.error.HTTPError as e:
        return False, f"HTTP {e.code}: {e.read().decode('utf-8', 'replace')}"
    except Exception as e:  # connection refused, timeout, ...
        return False, str(e)


def complete(reference, outcome=None, message=None):
    """Decide the outcome (if not forced) and deliver the callback."""
    with lock:
        payment = payments.get(reference)
        if not payment or payment["status"] == "CALLBACK_OK":
            return payment
        # The dispatcher stops after MAX_CALLBACK_ATTEMPTS; a forced complete/fail still delivers.
        if payment["status"] == "CALLBACK_GAVE_UP" and not outcome:
            return payment
        if outcome:
            payment["outcome"] = outcome
            payment["outcomeMessage"] = message
            payment["callbackAttempts"] = 0
        elif not payment.get("outcome"):
            failed = random.random() < args.fail_rate
            payment["outcome"] = "FAILED" if failed else "PAID"
            payment["outcomeMessage"] = "Simulated payment failure" if failed else None
        if payment["outcome"] == "PAID" and not payment.get("paymentReference"):
            payment["paymentReference"] = "UTR" + str(random.randint(10**11, 10**12 - 1))
        payment["status"] = "CALLBACK_IN_PROGRESS"
        save_payments()
        snapshot = dict(payment)

    ok, detail = send_callback(snapshot)

    with lock:
        payment = payments[reference]
        payment["callbackAttempts"] = payment.get("callbackAttempts", 0) + 1
        payment["lastCallbackAt"] = now_iso()
        payment["lastCallbackResult"] = detail
        if ok:
            payment["status"] = "CALLBACK_OK"
            log(f"{reference}: {payment['outcome']} delivered ({detail})")
        elif payment["callbackAttempts"] >= MAX_CALLBACK_ATTEMPTS:
            payment["status"] = "CALLBACK_GAVE_UP"
            log(f"{reference}: callback failed {MAX_CALLBACK_ATTEMPTS} times, giving up ({detail})")
        else:
            backoff = 30 * 2 ** (payment["callbackAttempts"] - 1)
            payment["status"] = "CALLBACK_ERROR"
            payment["dueAt"] = time.time() + backoff
            log(f"{reference}: callback failed, retry in {backoff}s ({detail})")
        save_payments()
        return dict(payment)


def dispatcher():
    while True:
        time.sleep(2)
        with lock:
            due = [ref for ref, p in payments.items()
                   if p["status"] in ("ACCEPTED", "CALLBACK_ERROR") and p.get("dueAt", 0) <= time.time()]
        for reference in due:
            complete(reference)


# --- HTTP API ----------------------------------------------------------------

class Handler(BaseHTTPRequestHandler):
    server_version = "PaymentSimulator/1.0"

    def log_message(self, fmt, *a):
        pass  # requests are logged explicitly

    def reply(self, status, payload):
        data = json.dumps(payload, indent=2).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        return json.loads(raw.decode("utf-8")) if raw else {}

    def do_GET(self):
        path = self.path.rstrip("/")
        with lock:
            if path == "/payments":
                return self.reply(200, sorted(payments.values(), key=lambda p: p["receivedAt"], reverse=True))
            match = re.match(r"^/payments/([\w-]+)$", path)
            if match and match.group(1) in payments:
                return self.reply(200, payments[match.group(1)])
        self.reply(404, {"message": "Not found"})

    def do_POST(self):
        path = self.path.rstrip("/")
        if path == "/payments":
            return self.create_payment()
        match = re.match(r"^/payments/([\w-]+)/(complete|fail)$", path)
        if match:
            reference, action = match.groups()
            if reference not in payments:
                return self.reply(404, {"message": "Unknown payment"})
            try:
                body = self.read_json()
            except ValueError:
                body = {}
            outcome = "PAID" if action == "complete" else "FAILED"
            message = body.get("message") or (None if outcome == "PAID" else "Payment rejected by bank (forced)")
            return self.reply(200, complete(reference, outcome, message))
        self.reply(404, {"message": "Not found"})

    def create_payment(self):
        try:
            body = self.read_json()
        except ValueError:
            return self.reply(400, {"message": "Body is not valid JSON"})
        missing = [f for f in ("requestId", "amount", "callbackUrl") if body.get(f) in (None, "")]
        if missing:
            return self.reply(400, {"message": f"Missing field(s): {', '.join(missing)}"})

        with lock:
            existing = next((p for p in payments.values() if p["requestId"] == body["requestId"]), None)
            if existing:  # idempotent: same requestId returns the original payment
                log(f"{existing['externalReference']}: duplicate request {body['requestId']}")
                return self.reply(200, {"externalReference": existing["externalReference"], "status": "ACCEPTED"})
            reference = next_reference()
            payments[reference] = {
                "externalReference": reference,
                "requestId": body["requestId"],
                "tenantCode": body.get("tenantCode"),
                "disbursementId": body.get("disbursementId"),
                "grant": body.get("grant"),
                "payee": body.get("payee"),
                "amount": body["amount"],
                "currency": body.get("currency"),
                "callbackUrl": body["callbackUrl"],
                "status": "ACCEPTED",
                "receivedAt": now_iso(),
                "dueAt": time.time() + args.delay,
                "request": body,
            }
            save_payments()
        grant = body.get("grant") or {}
        log(f"{reference}: accepted {body.get('currency', '')} {body['amount']} for grant "
            f"{grant.get('referenceNo') or grant.get('name')} (tenant {body.get('tenantCode')}); "
            f"callback in {args.delay}s")
        self.reply(200, {"externalReference": reference, "status": "ACCEPTED"})


def main():
    global args, config
    parser = argparse.ArgumentParser(description="Payment system simulator")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--delay", type=int, default=300, help="seconds before the payment completes (default 300)")
    parser.add_argument("--fail-rate", type=float, default=0.0, help="share of payments that fail, 0..1")
    parser.add_argument("--config", default=str(HERE / "config.json"), help="webhook credentials per tenant")
    parser.add_argument("--db", default=str(HERE / "payments.json"))
    args = parser.parse_args()

    config = load_config()
    if not Path(args.config).exists():
        log(f"{args.config} not found - callbacks will be sent without credentials (copy config.example.json)")

    load_payments()
    threading.Thread(target=dispatcher, daemon=True).start()
    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    log(f"Payment simulator on http://localhost:{args.port}/payments (delay {args.delay}s, fail rate {args.fail_rate})")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
