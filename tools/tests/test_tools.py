"""Runs the shell tools against a fake adb and fake phones on loopback.

HOME is a temporary directory and `ip` reports no network, so nothing here can reach a real phone,
its token or the LAN.
"""

import json
import os
import shutil
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

TOOLS = Path(__file__).resolve().parent.parent
PORT = 47821
TOKEN = "0123456789abcdef"
ENABLED = {"ok": True, "debuggingEnabled": True, "port": 40123, "permissionGranted": True}
TLS = "adb-{}-AbCdEf._adb-tls-connect._tcp"

FAKE_ADB = r"""#!/usr/bin/env bash
echo "$*" >> "$HOME/adb.log"
serial=""; [ "$1" = -s ] && { serial="$2"; shift 2; }
case "$*" in
  devices) echo "List of devices attached"; cat "$HOME/attached" 2>/dev/null || true ;;
  "mdns services") echo "List of discovered mdns services" ;;
  "shell getprop ro.serialno") sed -n "s/^$serial //p" "$HOME/serials" ;;
  "connect "*)
    if grep -qxF "$2" "$HOME/connectable" 2>/dev/null; then
      printf '%s\tdevice\n' "$2" >> "$HOME/attached"; echo "connected to $2"
    else echo "failed to connect to $2"; fi ;;
  "disconnect "*) sed -i "/^$2\t/d" "$HOME/attached" ;;
  "shell dumpsys window") [ -e "$HOME/unlocked" ] || echo "isKeyguardShowing=true" ;;
  "shell run-as com.ezhou.adbconnect cat files/token.txt") cat "$HOME/phone-token" 2>/dev/null ;;
  "shell ip route get 1.1.1.1") echo "1.1.1.1 via 10.0.0.1 dev wlan0 src 10.0.0.5 uid 2000" ;;
  "shell wm size") printf 'Physical size: 1440x3120\nOverride size: 1080x2340\n' ;;
  shell) cat >> "$HOME/adb.stdin"; touch "$HOME/unlocked" ;;
esac
"""


class FakePhone:
    def __init__(self, host="127.0.0.1", token=TOKEN, status=200, body=ENABLED):
        self.requests = []
        phone = self

        class Handler(BaseHTTPRequestHandler):
            def answer(self):
                upload = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                path, _, query = self.path.partition("?")
                phone.requests.append((self.command, path, upload))
                code, reply = (status, body) if query == f"token={token}" else (401, {"ok": False})
                data = json.dumps(reply).encode()
                self.send_response(code)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            do_GET = do_POST = answer

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer((host, PORT), Handler)
        threading.Thread(target=self.server.serve_forever, args=(0.05,), daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class ToolTest(unittest.TestCase):
    def setUp(self):
        # aconnect detaches its keep-awake ping, which can still be writing the fake adb log.
        tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.addCleanup(tmp.cleanup)
        self.home = Path(tmp.name)
        self.config = self.home / ".config"
        self.config.mkdir()
        self.write(".config/adbconnect-token", TOKEN)
        self.script("Android/Sdk/platform-tools/adb", FAKE_ADB)
        self.script("bin/ip", "#!/bin/sh\n")
        (self.home / "bin/adbwake").symlink_to(TOOLS / "adbwake")

    def write(self, name, text):
        path = self.home / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        return path

    def script(self, name, text):
        self.write(name, text).chmod(0o755)

    def phone(self, **kwargs):
        phone = FakePhone(**kwargs)
        self.addCleanup(phone.close)
        return phone

    def attach(self, *phones):
        """Each phone is (transport, hardware serial)."""
        self.write("attached", "".join(f"{t}\tdevice\n" for t, _ in phones))
        self.write("serials", "".join(f"{t} {s}\n" for t, s in phones))

    def run_tool(self, name, *args, **env):
        return subprocess.run(
            [TOOLS / name, *args], capture_output=True, text=True, timeout=60, cwd=self.home,
            env={
                "HOME": str(self.home), "PATH": f"{self.home}/bin:{os.environ['PATH']}",
                "ADBWAKE_PROBE_TIMEOUT": "0.5", "ACONNECT_AUTOCONNECT_SECS": "0",
                "ACONNECT_DISCOVER_SECS": "0", "ACONNECT_RETRY_SECS": "0", **env,
            },
        )


class AdbwakeTest(ToolTest):
    def test_prints_the_endpoint_and_remembers_the_address(self):
        phone = self.phone()
        self.write(".config/adbconnect", "IP=127.0.0.9\nOTHER=kept\n")
        result = self.run_tool("adbwake", "127.0.0.1")
        self.assertEqual((result.returncode, result.stdout), (0, "127.0.0.1:40123\n"), result.stderr)
        self.assertEqual(phone.requests, [("GET", "/enable", b"")])
        self.assertEqual((self.config / "adbconnect").read_text(), "OTHER=kept\nIP=127.0.0.1\n")

    def test_another_phones_rejection_does_not_end_the_search(self):
        self.phone(host="127.0.0.1", token="someone else's")
        self.phone(host="127.0.0.2")
        self.write(".config/adbconnect", "IP=127.0.0.1\n")
        self.write(".config/android-device", "adb-X-y._adb-tls-connect._tcp\n127.0.0.2:5555\n")
        result = self.run_tool("adbwake")
        self.assertEqual((result.returncode, result.stdout), (0, "127.0.0.2:40123\n"), result.stderr)

    def test_a_phone_at_an_unknown_address_is_found_by_sweeping(self):
        self.phone(host="127.0.0.77")
        self.write(".config/adbconnect", "IP=127.0.0.5\n")
        result = self.run_tool("adbwake")
        self.assertEqual((result.returncode, result.stdout), (0, "127.0.0.77:40123\n"), result.stderr)

    def test_failures_name_their_cause_and_print_no_endpoint(self):
        cases = [
            (503, {"ok": False, "awaitingConsent": True}, "tap Allow"),
            (503, {"ok": False, "awaitingConsent": False}, "could not resolve"),
            (200, {**ENABLED, "port": None}, "no port resolved"),
            (200, {**ENABLED, "permissionGranted": False}, "WRITE_SECURE_SETTINGS"),
            (500, {"ok": False, "error": "internal error"}, "HTTP 500"),
        ]
        for status, body, expected in cases:
            with self.subTest(expected):
                phone = FakePhone(status=status, body=body)
                try:
                    result = self.run_tool("adbwake", "127.0.0.1")
                finally:
                    phone.close()
                self.assertEqual((result.returncode, result.stdout), (1, ""))
                self.assertIn(expected, result.stderr)

    def test_the_token_never_reaches_a_command_line_or_the_output(self):
        self.phone(status=500)
        self.script("bin/curl", '#!/bin/sh\necho "$*" >> "$HOME/curl.log"\nPATH="${PATH#*:}" exec curl "$@"\n')
        result = self.run_tool("adbwake", "127.0.0.1")
        self.assertIn("HTTP 500", result.stderr)
        self.assertNotIn(TOKEN, result.stdout + result.stderr + (self.home / "curl.log").read_text())


class AdbpushTest(ToolTest):
    def test_uploads_the_apk_bytes(self):
        phone = self.phone(body={"ok": True, "versionName": "0.1", "versionCode": 1})
        apk = self.home / "app.apk"
        apk.write_bytes(b"PK\x03\x04\r\n\r\n\x00apk")
        result = self.run_tool("adbpush", str(apk), "127.0.0.1")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(phone.requests, [("POST", "/install", apk.read_bytes())])
        self.assertIn("version 0.1 (1)", result.stderr)

    def test_a_refused_apk_reports_the_reason(self):
        self.phone(status=400, body={"ok": False, "error": "APK is not signed by this app's key"})
        self.write("app.apk", "PK")
        result = self.run_tool("adbpush", str(self.home / "app.apk"), "127.0.0.1")
        self.assertEqual(result.returncode, 1)
        self.assertIn("not signed by this app's key", result.stderr)


class AconnectTest(ToolTest):
    def register(self, text):
        self.write(".config/adbconnect-devices", text)

    def test_help_and_mistyped_commands_print_usage_and_connect_to_nothing(self):
        for argument, code in (("--help", 0), ("satus", 2)):
            with self.subTest(argument):
                result = self.run_tool("aconnect", argument)
                self.assertEqual(result.returncode, code)
                self.assertIn("aconnect pair <ip:pairport>", result.stdout + result.stderr)
                self.assertFalse((self.home / "adb.log").exists())

    def test_serial_prefers_the_service_name_and_drops_its_twin(self):
        self.attach(("10.0.0.5:41000", "MAIN"), (TLS.format("MAIN"), "MAIN"))
        result = self.run_tool("aconnect", "serial")
        self.assertEqual((result.returncode, result.stdout), (0, TLS.format("MAIN") + "\n"), result.stderr)
        self.assertIn("disconnect 10.0.0.5:41000", (self.home / "adb.log").read_text())

    def test_a_reserved_phone_is_only_for_its_projects(self):
        self.register("main MAIN\nspare SPARE projectx\n")
        self.attach((TLS.format("SPARE"), "SPARE"))
        self.assertEqual(self.run_tool("aconnect", "serial").returncode, 1)
        self.assertEqual(self.run_tool("aconnect", "serial", "spare").returncode, 3)
        self.assertEqual(self.run_tool("aconnect", "serial", "nosuch").returncode, 2)
        allowed = self.run_tool("aconnect", "serial", "spare", ACONNECT_PROJECT="projectx")
        self.assertEqual(allowed.stdout, TLS.format("SPARE") + "\n", allowed.stderr)

    def test_an_emulator_is_never_handed_out_as_the_phone(self):
        self.register("main MAIN\n")
        self.attach(("emulator-5554", "EMULATOR"))
        result = self.run_tool("aconnect", "serial")
        self.assertEqual((result.returncode, result.stdout), (1, ""))

    def test_attach_wakes_the_phone_when_nothing_is_listening(self):
        self.phone()
        self.write(".config/adbconnect", "IP=127.0.0.1\n")
        self.write("connectable", "127.0.0.1:40123\n")
        self.write("serials", "127.0.0.1:40123 MAIN\n")
        # try_connect probes the port before dialling, so something has to be listening on it.
        with ThreadingHTTPServer(("127.0.0.1", 40123), BaseHTTPRequestHandler):
            result = self.run_tool("aconnect")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("127.0.0.1:40123\tdevice", result.stdout)
        self.assertEqual((self.config / "android-device").read_text(), "127.0.0.1:40123\n")

    def test_pair_fails_when_the_given_endpoint_does_not_connect(self):
        result = self.run_tool("aconnect", "pair", "127.0.0.1:1", "123456", "127.0.0.1:2")
        self.assertEqual(result.returncode, 1)

    def test_unlock_types_the_pin_without_exposing_it(self):
        self.register("main MAIN\n")
        self.attach((TLS.format("MAIN"), "MAIN"))
        pins = self.write("pins", "main 864209\n")
        result = self.run_tool("aconnect", "unlock", ACONNECT_PINS=str(pins))
        self.assertEqual(result.returncode, 0, result.stderr)
        log = (self.home / "adb.log").read_text()
        self.assertEqual((self.home / "adb.stdin").read_text(), "input text 864209\n")
        self.assertNotIn("864209", log + result.stdout + result.stderr)
        self.assertIn("input swipe 540 1872 540 585", log)

    def test_unlock_finds_the_pin_file_named_in_the_config(self):
        self.register("main MAIN\n")
        self.attach((TLS.format("MAIN"), "MAIN"))
        self.write(".config/adbconnect-pins", "main 111111\n")
        pins = self.write("elsewhere/pins", "main 864209\n")
        self.write(".config/adbconnect", f"IP=127.0.0.9\nPINS={pins}\n")
        result = self.run_tool("aconnect", "unlock")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.home / "adb.stdin").read_text(), "input text 864209\n")

    def test_unlock_falls_back_to_the_default_pin_file(self):
        self.register("main MAIN\n")
        self.attach((TLS.format("MAIN"), "MAIN"))
        self.write(".config/adbconnect-pins", "main 864209\n")
        result = self.run_tool("aconnect", "unlock")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.home / "adb.stdin").read_text(), "input text 864209\n")


class BootstrapTest(ToolTest):
    def setUp(self):
        super().setUp()
        shutil.copytree(TOOLS, self.home / "repo/tools")
        self.write("repo/app/build/outputs/apk/debug/app-debug.apk", "PK")
        self.write("phone-token", "fresh-token\n")

    def bootstrap(self, *args):
        return self.run_tool(self.home / "repo/tools/bootstrap.sh", *args)

    def test_keeps_the_other_settings_in_the_config(self):
        self.write(".config/adbconnect", "IP=127.0.0.9\nPINS=/elsewhere/pins\n")
        self.attach((TLS.format("MAIN"), "MAIN"))
        result = self.bootstrap()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((self.config / "adbconnect").read_text(), "PINS=/elsewhere/pins\nIP=10.0.0.5\n")

    def test_sets_up_the_one_phone_and_keeps_its_token_private(self):
        self.attach(("emulator-5554", "EMULATOR"), (TLS.format("MAIN"), "MAIN"), ("10.0.0.5:41000", "MAIN"))
        result = self.bootstrap()
        self.assertEqual(result.returncode, 0, result.stderr)
        token = self.config / "adbconnect-token"
        self.assertEqual(token.read_text(), "fresh-token")
        self.assertEqual(token.stat().st_mode & 0o777, 0o600)
        self.assertEqual((self.config / "adbconnect").read_text(), "IP=10.0.0.5\n")
        for tool in ("aconnect", "adbwake", "adbpush"):
            self.assertTrue(os.access(self.home / ".local/bin" / tool, os.X_OK))
        log = (self.home / "adb.log").read_text()
        self.assertIn("WRITE_SECURE_SETTINGS", log)
        self.assertNotIn("-s emulator-5554", log)

    def test_several_phones_need_a_serial(self):
        self.attach(("USB1", "MAIN"), ("USB2", "SPARE"))
        self.assertEqual(self.bootstrap().returncode, 1)
        self.assertNotIn("install", (self.home / "adb.log").read_text())
        self.assertEqual(self.bootstrap("USB2").returncode, 0)
        self.assertIn("-s USB2 install", (self.home / "adb.log").read_text())

    def test_an_unreadable_token_is_reported_and_the_old_one_kept(self):
        self.attach(("USB1", "MAIN"))
        self.write("phone-token", "")
        self.script("bin/sleep", "#!/bin/sh\n")
        result = self.bootstrap()
        self.assertEqual(result.returncode, 1)
        self.assertIn("could not read token.txt", result.stderr)
        self.assertEqual((self.config / "adbconnect-token").read_text(), TOKEN)


if __name__ == "__main__":
    unittest.main()
