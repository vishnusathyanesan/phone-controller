import json
import os
import tempfile
import threading
import unittest
import urllib.request
from datetime import datetime

os.environ["PHONECTL_HOME"] = tempfile.mkdtemp()
import phonectl as pc  # noqa: E402


class Pure(unittest.TestCase):
    def test_parse_hosts(self):
        txt = "# c\n0.0.0.0 ads.example.com\n127.0.0.1 localhost\n0.0.0.0 bad_domain\nplain.org\n0.0.0.0 x.y.com # t\n"
        self.assertEqual(pc.parse_hosts(txt), {"ads.example.com", "plain.org", "x.y.com"})

    def test_clean_domain(self):
        self.assertEqual(pc.clean_domain(" https://WWW.Insta.com/foo "), "www.insta.com")
        self.assertIsNone(pc.clean_domain("not a domain"))

    def test_window_same_day(self):
        w = {"start": "09:00", "end": "17:00", "days": [0]}
        self.assertTrue(pc.in_window(w, datetime(2026, 12, 14, 10, 0)))   # Monday
        self.assertFalse(pc.in_window(w, datetime(2026, 12, 14, 17, 0)))
        self.assertFalse(pc.in_window(w, datetime(2026, 12, 15, 10, 0)))  # Tuesday

    def test_window_overnight(self):
        w = {"start": "22:00", "end": "06:00", "days": [4]}  # Friday night
        self.assertTrue(pc.in_window(w, datetime(2026, 12, 18, 23, 0)))   # Fri 23:00
        self.assertTrue(pc.in_window(w, datetime(2026, 12, 19, 5, 59)))   # Sat 05:59
        self.assertFalse(pc.in_window(w, datetime(2026, 12, 19, 6, 0)))
        self.assertFalse(pc.in_window(w, datetime(2026, 12, 19, 23, 0)))  # Sat night

    def test_active_and_build(self):
        p = json.loads(json.dumps(pc.DEFAULT_PARENTAL))
        p["categories"]["games"]["enabled"] = True
        p["categories"]["youtube"] = {"enabled": True, "schedule": {"start": "15:00", "end": "18:00", "days": []}}
        p["custom_block"] = ["Example.org"]
        p["allow"] = ["poki.com"]
        p["bedtime"]["enabled"] = True
        noon = datetime(2026, 12, 14, 12, 0)
        self.assertEqual(pc.active_categories(p, noon), ["games"])
        self.assertEqual(pc.active_categories(p, datetime(2026, 12, 14, 16, 0)), ["games", "youtube"])
        self.assertIn("social", pc.active_categories(p, datetime(2026, 12, 14, 23, 0)))
        active, body = pc.build_block(pc.DEFAULT_CONFIG, p, noon)
        self.assertIn("0.0.0.0 roblox.com\n", body)
        self.assertIn("0.0.0.0 www.example.org\n", body)
        self.assertNotIn(" poki.com", body)
        p["enabled"] = False
        self.assertEqual(pc.active_categories(p, noon), [])


class Http(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cfg = json.loads(json.dumps(pc.DEFAULT_CONFIG))
        cfg["token"] = "secret"
        cfg["actions"]["echo"] = {"label": "Echo", "cmd": "echo {text}", "params": ["text"], "root": False}
        pc.Handler.cfg = cfg
        cls.srv = pc.ThreadingHTTPServer(("127.0.0.1", 0), pc.Handler)
        cls.base = "http://127.0.0.1:%d" % cls.srv.server_address[1]
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()

    def call(self, method, p, body=None, token="secret"):
        req = urllib.request.Request(self.base + p, method=method,
                                     data=json.dumps(body).encode() if body is not None else None)
        if token:
            req.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(req) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_auth(self):
        self.assertEqual(self.call("GET", "/api/ping", token=None)[0], 200)
        self.assertEqual(self.call("GET", "/api/status", token=None)[0], 401)
        self.assertEqual(self.call("GET", "/api/status", token="wrong")[0], 401)

    def test_status(self):
        code, s = self.call("GET", "/api/status")
        self.assertEqual(code, 200)
        self.assertIn("battery", s)
        self.assertEqual(s["services"][0]["id"], "sshd")

    def test_action_quotes_params(self):
        code, r = self.call("POST", "/api/actions/echo", {"text": "hi; touch /tmp/pwned_phonectl"})
        self.assertEqual(r["output"].strip(), "hi; touch /tmp/pwned_phonectl")
        self.assertFalse(os.path.exists("/tmp/pwned_phonectl"))

    def test_protected_service(self):
        self.assertEqual(self.call("POST", "/api/services/sshd/stop")[0], 403)

    def test_parental_roundtrip(self):
        code, r = self.call("PUT", "/api/parental", {"custom_block": ["https://bad.example.com/x", "junk!"],
                                                     "categories": {"games": {"enabled": True}}})
        self.assertEqual(code, 200)
        self.assertEqual(r["rules"]["custom_block"], ["bad.example.com"])
        self.assertIn("games", r["apply"]["active"])
        with open(r["apply"]["file"]) as f:
            self.assertIn("0.0.0.0 bad.example.com", f.read())

    def test_shell(self):
        code, r = self.call("POST", "/api/shell", {"cmd": "echo ok"})
        self.assertEqual(r, {"code": 0, "output": "ok\n"})


if __name__ == "__main__":
    unittest.main()
