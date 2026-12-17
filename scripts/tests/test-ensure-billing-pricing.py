#!/usr/bin/env python3
"""Exercise the first-run pricing migration against a local mock Control Plane."""

import http.server
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "ensure-billing-pricing.sh"


def discounted(monthly, months, discount):
    return math.floor(monthly * months * (100 - discount) / 100 + 0.5)


def main():
    if shutil.which("curl") is None:
        raise SystemExit("curl is required for this test")

    with tempfile.TemporaryDirectory(prefix="astravpn-pricing-test-") as tmp:
        install_dir = Path(tmp) / "install"
        (install_dir / "data").mkdir(parents=True)
        pricing = {
            "monthly_price_rub": 250,
            "monthly_price_stars": 150,
            "monthly_price_usdt": 3.0,
            "three_month_discount_percent": 20,
            "annual_discount_percent": 30,
        }

        def current_plans():
            month_rub = pricing["monthly_price_rub"]
            month_stars = pricing["monthly_price_stars"]
            month_usdt = pricing["monthly_price_usdt"]
            quarter_discount = pricing["three_month_discount_percent"]
            annual_discount = pricing["annual_discount_percent"]
            return {
                "plans": [
                    {
                        "id": "pro_30d",
                        "name": "month",
                        "price_rub": month_rub,
                        "price_stars": month_stars,
                        "price_usdt": month_usdt,
                    },
                    {
                        "id": "pro_90d",
                        "name": f"quarter (-{quarter_discount}%)",
                        "price_rub": discounted(month_rub, 3, quarter_discount),
                        "price_stars": discounted(month_stars, 3, quarter_discount),
                        "price_usdt": round(month_usdt * 3 * (100 - quarter_discount) / 100, 2),
                    },
                    {
                        "id": "pro_365d",
                        "name": f"year (-{annual_discount}%)",
                        "price_rub": discounted(month_rub, 12, annual_discount),
                        "price_stars": discounted(month_stars, 12, annual_discount),
                        "price_usdt": round(month_usdt * 12 * (100 - annual_discount) / 100, 2),
                    },
                ]
            }

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, _format, *_args):
                pass

            def reply(self, status, payload=b"{}", headers=()):
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                for name, value in headers:
                    self.send_header(name, value)
                self.end_headers()
                self.wfile.write(payload)

            def body(self):
                return self.rfile.read(int(self.headers.get("Content-Length", "0")))

            def do_GET(self):
                if self.path != "/api/billing/v1/plans":
                    return self.reply(404)
                return self.reply(200, json.dumps(current_plans()).encode())

            def do_POST(self):
                if self.path == "/api/auth/login":
                    if json.loads(self.body()).get("password") != "test-password":
                        return self.reply(401)
                    return self.reply(
                        200,
                        b'{"authenticated":true,"token":"test-token"}',
                        [("Set-Cookie", "astravpn_auth=test-token; Path=/; HttpOnly")],
                    )
                if self.path == "/api/auth/logout":
                    return self.reply(200, b'{"ok":true}')
                return self.reply(404)

            def do_PUT(self):
                if self.path != "/api/billing/pricing":
                    return self.reply(404)
                if "astravpn_auth=test-token" not in self.headers.get("Cookie", ""):
                    return self.reply(401)
                pricing.update(json.loads(self.body()))
                return self.reply(200, b'{"ok":true}')

        server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        env = os.environ.copy()
        env.update(
            {
                "ASTRAVPN_DIR": str(install_dir),
                "ASTRAVPN_ADMIN_PASSWORD": "test-password",
                "ASTRAVPN_CONTROL_URL": f"http://127.0.0.1:{server.server_port}",
            }
        )

        def run(*args):
            return subprocess.run(
                ["bash", str(SCRIPT), *args],
                env=env,
                text=True,
                capture_output=True,
                check=False,
            )

        try:
            applied = run()
            assert applied.returncode == 0, (applied.stdout, applied.stderr)
            assert pricing == {
                "monthly_price_rub": 190,
                "monthly_price_stars": 100,
                "monthly_price_usdt": 2.2,
                "three_month_discount_percent": 20,
                "annual_discount_percent": 30,
            }, pricing
            marker = install_dir / "data" / "billing-pricing-target-v1.applied"
            assert marker.is_file()
            assert "Тарифный API подтверждён" in applied.stdout

            pricing.update(
                monthly_price_rub=210,
                monthly_price_stars=110,
                monthly_price_usdt=2.5,
                three_month_discount_percent=15,
                annual_discount_percent=25,
            )
            preserved = run()
            assert preserved.returncode == 10, (preserved.stdout, preserved.stderr)
            assert pricing["monthly_price_rub"] == 210

            check = run("--check")
            assert check.returncode == 1, (check.stdout, check.stderr)
            forced = run("--force")
            assert forced.returncode == 0, (forced.stdout, forced.stderr)
            assert pricing == {
                "monthly_price_rub": 190,
                "monthly_price_stars": 100,
                "monthly_price_usdt": 2.2,
                "three_month_discount_percent": 20,
                "annual_discount_percent": 30,
            }, pricing
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    print("billing-pricing migration/check/preserve tests passed")


if __name__ == "__main__":
    main()
