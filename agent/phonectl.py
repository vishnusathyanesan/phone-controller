#!/usr/bin/env python3
"""phonectl: a small HTTP control agent for the home server phone.

Runs in Termux (Python 3 standard library only). Root commands go through `su -c`.
Every request except /api/ping needs the header  Authorization: Bearer <token>.

Layout (all under PHONECTL_HOME, default ~/phonectl):
  config.json     settings, command hooks, token
  parental.json   parental control rules (edited from the app)
  lists/          downloaded category block lists
  out/            generated block file for the DNS server
"""
import json
import os
import re
import shlex
import socket
import subprocess
import threading
import time
import urllib.request
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

VERSION = "1.0.0"
HOME = os.environ.get("PHONECTL_HOME", os.path.expanduser("~/phonectl"))
LOCK = threading.RLock()
DOMAIN_RE = re.compile(r"^(?=.{1,253}$)([a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$")

# ---------------------------------------------------------------- categories
# url: hosts-format list downloaded and refreshed weekly; domains: built in.
CATEGORIES = {
    "adult": {
        "label": "Adult content",
        "url": "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/porn-only/hosts",
    },
    "gambling": {
        "label": "Gambling and betting",
        "url": "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/gambling-only/hosts",
    },
    "social": {
        "label": "Social media",
        "url": "https://raw.githubusercontent.com/StevenBlack/hosts/master/alternates/social-only/hosts",
        "domains": ["instagram.com", "facebook.com", "snapchat.com", "tiktok.com", "x.com",
                    "twitter.com", "threads.net", "reddit.com", "sharechat.com", "moj.in"],
    },
    "youtube": {
        "label": "YouTube",
        "domains": ["youtube.com", "m.youtube.com", "youtu.be", "youtubei.googleapis.com",
                    "youtube-nocookie.com", "ytimg.com", "i.ytimg.com", "googlevideo.com",
                    "youtubekids.com", "music.youtube.com"],
    },
    "games": {
        "label": "Online games",
        "domains": ["roblox.com", "rbxcdn.com", "epicgames.com", "fortnite.com", "minecraft.net",
                    "playfabapi.com", "pubgmobile.com", "battlegroundsmobileindia.com", "krafton.com",
                    "freefiremobile.com", "garena.com", "supercell.com", "clashofclans.com",
                    "brawlstars.com", "miniclip.com", "poki.com", "crazygames.com", "steampowered.com",
                    "steamcommunity.com", "callofduty.com", "activision.com", "ea.com", "riotgames.com"],
    },
    "streaming": {
        "label": "Video streaming apps",
        "domains": ["netflix.com", "nflxvideo.net", "hotstar.com", "jiocinema.com", "jiohotstar.com",
                    "primevideo.com", "sonyliv.com", "zee5.com", "mxplayer.in", "sunnxt.com",
                    "manoramamax.com", "twitch.tv"],
    },
}

# Hostnames forced to their safe-search variant: host -> safe hostname to resolve.
SAFESEARCH = {
    "www.google.com": "forcesafesearch.google.com",
    "google.com": "forcesafesearch.google.com",
    "www.google.co.in": "forcesafesearch.google.com",
    "google.co.in": "forcesafesearch.google.com",
    "www.bing.com": "strict.bing.com",
    "bing.com": "strict.bing.com",
    "duckduckgo.com": "safe.duckduckgo.com",
    "www.duckduckgo.com": "safe.duckduckgo.com",
}
YOUTUBE_RESTRICT = {h: "restrictmoderate.youtube.com" for h in (
    "www.youtube.com", "m.youtube.com", "youtube.com", "youtubei.googleapis.com",
    "youtube.googleapis.com", "www.youtube-nocookie.com")}

DEFAULT_CONFIG = {
    "port": 8091,
    "token": "",
    "dns": {
        # "hosts": lines "0.0.0.0 domain"; "dnsmasq": address=/domain/0.0.0.0 (also blocks subdomains)
        "format": "hosts",
        "output": "out/parental.hosts",
        "reload_cmd": "",
        "reload_root": True,
    },
    # Each service: status_cmd (exit 0 = running), start_cmd, stop_cmd. Root flag per service.
    "services": {
        "sshd": {"label": "SSH", "status_cmd": "pgrep -x sshd", "start_cmd": "sshd",
                 "stop_cmd": "pkill -x sshd", "root": False, "protected": True},
    },
    # Actions shown as buttons in the app. {param} placeholders are shell-quoted.
    "actions": {
        "speak": {"label": "Speak text", "group": "Sound", "cmd": "termux-tts-speak {text}",
                  "params": ["text"], "root": False},
        "volume": {"label": "Media volume (0-15)", "group": "Sound",
                   "cmd": "cmd media_session volume --stream 3 --set {level}", "params": ["level"], "root": True},
        "ring": {"label": "Ring the phone", "group": "Sound",
                 "cmd": "cmd media_session volume --stream 3 --set 12; termux-tts-speak 'I am here'",
                 "params": [], "root": True},
        "charge_on": {"label": "Charging on", "group": "Battery",
                      "cmd": "echo 1 > /sys/class/power_supply/battery/charging_enabled", "params": [], "root": True},
        "charge_off": {"label": "Charging off", "group": "Battery",
                       "cmd": "echo 0 > /sys/class/power_supply/battery/charging_enabled", "params": [], "root": True},
    },
    "camera": {"front_cmd": "", "back_cmd": "", "root": False},
    "allow_shell": True,
    "list_update_days": 7,
    # Self-update: every few hours fetch phonectl.py from the latest GitHub release and restart if it changed.
    "auto_update": True,
    "update_repo": "vishnusathyanesan/phone-controller",
    "update_hours": 6,
}

DEFAULT_PARENTAL = {
    "enabled": True,
    "categories": {k: {"enabled": False, "schedule": None} for k in CATEGORIES},
    "custom_block": [],
    "allow": [],
    "safesearch": False,
    "youtube_restricted": False,
    # Bedtime: during this window every enabled category AND the bedtime_extra categories are blocked.
    "bedtime": {"enabled": False, "start": "22:00", "end": "06:00", "days": [0, 1, 2, 3, 4, 5, 6],
                "extra": ["social", "youtube", "games", "streaming"]},
}


def path(*p):
    return os.path.join(HOME, *p)


def load_json(name, default):
    try:
        with open(path(name)) as f:
            data = json.load(f)
    except (OSError, ValueError):
        return json.loads(json.dumps(default))
    return merge(json.loads(json.dumps(default)), data)


def merge(base, over):
    if isinstance(base, dict) and isinstance(over, dict):
        for k, v in over.items():
            base[k] = merge(base[k], v) if k in base and isinstance(base[k], dict) and isinstance(v, dict) else v
        return base
    return over


def save_json(name, data):
    tmp = path(name + ".tmp")
    with open(tmp, "w") as f:
        json.dump(data, f, indent=2)
    os.replace(tmp, path(name))


def run(cmd, root=False, timeout=30):
    """Run a shell command, return (exit_code, combined output)."""
    argv = ["su", "-c", cmd] if root else ["sh", "-c", cmd]
    try:
        p = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
        return p.returncode, p.stdout.decode("utf-8", "replace")[-20000:]
    except subprocess.TimeoutExpired:
        return 124, "timed out after %ss" % timeout
    except OSError as e:
        return 127, str(e)


def read_file(p, root=False):
    try:
        with open(p) as f:
            return f.read().strip()
    except OSError:
        if not root:
            return None
        code, out = run("cat " + shlex.quote(p), root=True, timeout=5)
        return out.strip() if code == 0 else None


# ---------------------------------------------------------------- status
def status(cfg):
    ps = "/sys/class/power_supply/battery/"
    def num(v, div=1):
        try:
            return int(v) / div
        except (TypeError, ValueError):
            return None
    battery = {
        "level": num(read_file(ps + "capacity", True)),
        "status": read_file(ps + "status", True),
        "temp_c": num(read_file(ps + "temp", True), 10),
        "charging_enabled": read_file(ps + "charging_enabled", True),
        "current_ma": num(read_file(ps + "current_now", True), 1000),
    }
    up = read_file("/proc/uptime")
    load = read_file("/proc/loadavg")
    mem = {}
    for line in (read_file("/proc/meminfo") or "").splitlines():
        k, _, v = line.partition(":")
        if k in ("MemTotal", "MemAvailable"):
            mem[k] = int(v.split()[0]) // 1024
    st = os.statvfs(os.path.expanduser("~"))
    return {
        "version": VERSION,
        "hostname": socket.gethostname(),
        "time": datetime.now().isoformat(timespec="seconds"),
        "uptime_s": int(float(up.split()[0])) if up else None,
        "load": load.split()[:3] if load else None,
        "mem_mb": {"total": mem.get("MemTotal"), "available": mem.get("MemAvailable")},
        "storage_gb": {"total": round(st.f_blocks * st.f_frsize / 1e9, 1),
                       "free": round(st.f_bavail * st.f_frsize / 1e9, 1)},
        "ip": local_ip(),
        "battery": battery,
        "services": services_status(cfg),
        "parental_active": PARENTAL_STATE.get("active", []),
        "agent_update": UPDATE_STATE,
    }


def local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.168.1.1", 9))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except OSError:
        return None


def services_status(cfg):
    out = []
    for sid, s in cfg["services"].items():
        code, _ = run(s.get("status_cmd", "false"), s.get("root", False), timeout=10)
        out.append({"id": sid, "label": s.get("label", sid), "running": code == 0,
                    "protected": bool(s.get("protected"))})
    return out


def devices():
    code, out = run("ip neigh show", root=True, timeout=10)
    if code != 0:
        code, out = run("cat /proc/net/arp", root=True, timeout=10)
    res = []
    for line in out.splitlines():
        parts = line.split()
        if not parts or not re.match(r"^\d+\.\d+\.\d+\.\d+$", parts[0]):
            continue
        mac = next((p for p in parts if re.match(r"^([0-9a-f]{2}:){5}[0-9a-f]{2}$", p, re.I)), None)
        if not mac or mac == "00:00:00:00:00:00":
            continue
        name = None
        try:
            name = socket.gethostbyaddr(parts[0])[0]
        except OSError:
            pass
        res.append({"ip": parts[0], "mac": mac.lower(), "name": name,
                    "state": parts[-1] if parts[-1].isupper() else None})
    res.sort(key=lambda d: tuple(int(x) for x in d["ip"].split(".")))
    return res


# ---------------------------------------------------------------- parental controls
PARENTAL_STATE = {"active": [], "signature": None, "last_apply": None, "last_error": None}


def parse_hosts(text):
    out = set()
    for line in text.splitlines():
        line = line.split("#", 1)[0].strip().lower()
        if not line:
            continue
        parts = line.split()
        d = parts[1] if len(parts) >= 2 and parts[0] in ("0.0.0.0", "127.0.0.1", "::", "::1") else (
            parts[0] if len(parts) == 1 else None)
        if d and d not in ("localhost", "0.0.0.0", "broadcasthost") and DOMAIN_RE.match(d):
            out.add(d)
    return out


def clean_domain(d):
    d = d.strip().lower()
    d = re.sub(r"^[a-z]+://", "", d).split("/", 1)[0].split(":", 1)[0].strip(".")
    return d if DOMAIN_RE.match(d) else None


def in_window(window, now):
    """window: {start: 'HH:MM', end: 'HH:MM', days: [0..6] (Mon=0)}. Overnight windows allowed."""
    if not window:
        return False
    try:
        sh, sm = map(int, window["start"].split(":"))
        eh, em = map(int, window["end"].split(":"))
    except (KeyError, ValueError, AttributeError):
        return False
    days = window.get("days") or list(range(7))
    t, s, e = now.hour * 60 + now.minute, sh * 60 + sm, eh * 60 + em
    if s == e:
        return now.weekday() in days
    if s < e:
        return now.weekday() in days and s <= t < e
    # overnight: the part after midnight belongs to the previous day's window
    if t >= s:
        return now.weekday() in days
    return t < e and (now.weekday() - 1) % 7 in days


def active_categories(p, now):
    if not p.get("enabled", True):
        return []
    active = set()
    for cid, c in p["categories"].items():
        if cid not in CATEGORIES or not c.get("enabled"):
            continue
        sched = c.get("schedule")
        if not sched or in_window(sched, now):
            active.add(cid)
    bt = p.get("bedtime") or {}
    if bt.get("enabled") and in_window(bt, now):
        active.update(x for x in bt.get("extra", []) if x in CATEGORIES)
    return sorted(active)


def category_domains(cid):
    c = CATEGORIES[cid]
    doms = set(c.get("domains", []))
    try:
        with open(path("lists", cid + ".txt")) as f:
            doms |= parse_hosts(f.read())
    except OSError:
        pass
    return doms


def resolve4(host):
    try:
        return socket.getaddrinfo(host, 443, socket.AF_INET)[0][4][0]
    except OSError:
        return None


def build_block(cfg, p, now):
    active = active_categories(p, now)
    block = set()
    if p.get("enabled", True):
        for cid in active:
            block |= category_domains(cid)
        block |= {d for d in (clean_domain(x) for x in p.get("custom_block", [])) if d}
    allow = {d for d in (clean_domain(x) for x in p.get("allow", [])) if d}
    block -= allow
    redirects = {}
    if p.get("enabled", True):
        if p.get("safesearch"):
            redirects.update(SAFESEARCH)
        if p.get("youtube_restricted") and "youtube" not in active:
            redirects.update(YOUTUBE_RESTRICT)
    fmt = cfg["dns"].get("format", "hosts")
    lines = ["# generated by phonectl %s at %s; active: %s" % (VERSION, now.isoformat(timespec="minutes"),
                                                              ",".join(active) or "none")]
    for host, target in sorted(redirects.items()):
        ip = resolve4(target)
        if ip and host not in block:
            lines.append(("address=/%s/%s" % (host, ip)) if fmt == "dnsmasq" else "%s %s" % (ip, host))
    for d in sorted(block):
        if fmt == "dnsmasq":
            lines.append("address=/%s/0.0.0.0" % d)
        else:
            lines.append("0.0.0.0 %s" % d)
            if not d.startswith("www."):
                lines.append("0.0.0.0 www.%s" % d)
    return active, "\n".join(lines) + "\n"


def apply_parental(cfg, force=False):
    with LOCK:
        p = load_json("parental.json", DEFAULT_PARENTAL)
        now = datetime.now()
        active, body = build_block(cfg, p, now)
        sig = hash(body.split("\n", 1)[1])
        PARENTAL_STATE["active"] = active
        if sig == PARENTAL_STATE["signature"] and not force:
            return {"changed": False, "active": active}
        outp = cfg["dns"]["output"]
        outp = outp if os.path.isabs(outp) else path(outp)
        os.makedirs(os.path.dirname(outp), exist_ok=True)
        with open(outp + ".tmp", "w") as f:
            f.write(body)
        os.replace(outp + ".tmp", outp)
        result = {"changed": True, "active": active, "entries": body.count("\n") - 1, "file": outp}
        if cfg["dns"].get("reload_cmd"):
            code, out = run(cfg["dns"]["reload_cmd"], cfg["dns"].get("reload_root", True), timeout=60)
            result["reload"] = {"code": code, "output": out[-2000:]}
            PARENTAL_STATE["last_error"] = None if code == 0 else out[-500:]
        PARENTAL_STATE["signature"] = sig
        PARENTAL_STATE["last_apply"] = now.isoformat(timespec="seconds")
        return result


def update_lists(only=None):
    os.makedirs(path("lists"), exist_ok=True)
    res = {}
    for cid, c in CATEGORIES.items():
        if not c.get("url") or (only and cid not in only):
            continue
        try:
            req = urllib.request.Request(c["url"], headers={"User-Agent": "phonectl/" + VERSION})
            with urllib.request.urlopen(req, timeout=60) as r:
                text = r.read().decode("utf-8", "replace")
            doms = parse_hosts(text)
            if len(doms) < 10:
                raise ValueError("list looks empty")
            with open(path("lists", cid + ".txt"), "w") as f:
                f.write("\n".join(sorted(doms)) + "\n")
            res[cid] = len(doms)
        except Exception as e:  # keep the old list on any failure
            res[cid] = "error: %s" % e
    return res


def parental_view(p):
    counts = {}
    for cid in CATEGORIES:
        counts[cid] = len(category_domains(cid))
    return {
        "rules": p,
        "categories": [{"id": k, "label": v["label"], "domains": counts[k]} for k, v in CATEGORIES.items()],
        "state": PARENTAL_STATE,
    }


UPDATE_STATE = {"last_check": None, "last_result": None}


def self_update(cfg):
    """Replace this script with the release copy if it differs, then re-exec. Returns a status string."""
    import hashlib
    import py_compile
    import sys
    api = "https://api.github.com/repos/%s/releases/latest" % cfg["update_repo"]
    req = urllib.request.Request(api, headers={"User-Agent": "phonectl/" + VERSION,
                                                "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(req, timeout=30) as r:
        rel = json.load(r)
    asset = next((a for a in rel.get("assets", []) if a.get("name") == "phonectl.py"), None)
    if not asset:
        return "no agent in release %s" % rel.get("tag_name")
    req = urllib.request.Request(asset["browser_download_url"], headers={"User-Agent": "phonectl/" + VERSION})
    with urllib.request.urlopen(req, timeout=60) as r:
        new = r.read()
    me = os.path.abspath(__file__)
    with open(me, "rb") as f:
        cur = f.read()
    if hashlib.sha256(new).digest() == hashlib.sha256(cur).digest():
        return "up to date (%s)" % rel.get("tag_name")
    if b"def main()" not in new or len(new) < 2000:
        return "release file looks wrong; skipped"
    tmp = me + ".new"
    with open(tmp, "wb") as f:
        f.write(new)
    py_compile.compile(tmp, doraise=True)  # never install a file that doesn't parse
    os.replace(me, me + ".bak")
    os.replace(tmp, me)
    print("updated to %s, restarting" % rel.get("tag_name"), flush=True)
    os.execv(sys.executable, [sys.executable, me])


def updater(cfg_getter):
    time.sleep(60)
    while True:
        cfg = cfg_getter()
        if cfg.get("auto_update"):
            try:
                UPDATE_STATE["last_result"] = self_update(cfg)
            except Exception as e:
                UPDATE_STATE["last_result"] = "error: %s" % e
            UPDATE_STATE["last_check"] = datetime.now().isoformat(timespec="seconds")
        time.sleep(max(1, float(cfg.get("update_hours", 6))) * 3600)


def scheduler(cfg_getter):
    last_update = 0.0
    while True:
        cfg = cfg_getter()
        try:
            days = cfg.get("list_update_days", 7)
            stamp = path("lists", ".updated")
            try:
                last_update = os.path.getmtime(stamp)
            except OSError:
                pass
            if days and time.time() - last_update > days * 86400:
                update_lists()
                os.makedirs(path("lists"), exist_ok=True)
                open(stamp, "w").close()
                apply_parental(cfg, force=True)
            else:
                apply_parental(cfg)
        except Exception as e:
            PARENTAL_STATE["last_error"] = str(e)
        time.sleep(30)


# ---------------------------------------------------------------- HTTP
class Handler(BaseHTTPRequestHandler):
    server_version = "phonectl/" + VERSION
    cfg = None

    def log_message(self, fmt, *args):
        pass

    def send(self, code, obj=None, body=None, ctype="application/json"):
        data = body if body is not None else json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def authed(self):
        token = Handler.cfg.get("token")
        got = self.headers.get("Authorization", "")
        import hmac
        return bool(token) and hmac.compare_digest(got.encode(), ("Bearer " + token).encode())

    def body_json(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n > 1_000_000:
            raise ValueError("body too large")
        raw = self.rfile.read(n) if n else b"{}"
        return json.loads(raw or b"{}")

    def do_GET(self):
        self.route("GET")

    def do_POST(self):
        self.route("POST")

    def do_PUT(self):
        self.route("PUT")

    def route(self, method):
        u = urlparse(self.path)
        parts = [x for x in u.path.split("/") if x]
        q = parse_qs(u.query)
        try:
            if parts == ["api", "ping"]:
                return self.send(200, {"app": "phonectl", "version": VERSION})
            if not self.authed():
                return self.send(401, {"error": "bad or missing token"})
            cfg = Handler.cfg
            if method == "GET" and parts == ["api", "status"]:
                return self.send(200, status(cfg))
            if method == "GET" and parts == ["api", "devices"]:
                return self.send(200, {"devices": devices()})
            if method == "GET" and parts == ["api", "actions"]:
                return self.send(200, {"actions": [
                    {"id": k, "label": v.get("label", k), "group": v.get("group", "Other"),
                     "params": v.get("params", [])} for k, v in cfg["actions"].items()],
                    "camera": [c for c in ("front", "back") if cfg["camera"].get(c + "_cmd")],
                    "shell": bool(cfg.get("allow_shell"))})
            if method == "POST" and len(parts) == 3 and parts[:2] == ["api", "actions"]:
                return self.action(cfg, parts[2], self.body_json())
            if method == "POST" and len(parts) == 4 and parts[:2] == ["api", "services"]:
                return self.service(cfg, parts[2], parts[3])
            if method == "GET" and parts == ["api", "parental"]:
                return self.send(200, parental_view(load_json("parental.json", DEFAULT_PARENTAL)))
            if method == "PUT" and parts == ["api", "parental"]:
                new = self.body_json()
                with LOCK:
                    p = merge(load_json("parental.json", DEFAULT_PARENTAL), new)
                    p["custom_block"] = sorted({d for d in (clean_domain(x) for x in p["custom_block"]) if d})
                    p["allow"] = sorted({d for d in (clean_domain(x) for x in p["allow"]) if d})
                    save_json("parental.json", p)
                res = apply_parental(cfg, force=True)
                return self.send(200, dict(parental_view(p), apply=res))
            if method == "POST" and parts == ["api", "parental", "update-lists"]:
                res = update_lists()
                open(path("lists", ".updated"), "w").close()
                return self.send(200, {"lists": res, "apply": apply_parental(cfg, force=True)})
            if method == "POST" and parts == ["api", "agent", "update"]:
                def later():
                    time.sleep(1)
                    try:
                        UPDATE_STATE["last_result"] = self_update(cfg)
                    except Exception as e:
                        UPDATE_STATE["last_result"] = "error: %s" % e
                    UPDATE_STATE["last_check"] = datetime.now().isoformat(timespec="seconds")
                threading.Thread(target=later, daemon=True).start()
                return self.send(202, {"started": True})
            if method == "GET" and parts == ["api", "camera"]:
                return self.camera(cfg, (q.get("cam") or ["back"])[0])
            if method == "POST" and parts == ["api", "shell"]:
                if not cfg.get("allow_shell"):
                    return self.send(403, {"error": "shell disabled in config"})
                b = self.body_json()
                code, out = run(str(b.get("cmd", "")), bool(b.get("root")), timeout=min(int(b.get("timeout", 30)), 120))
                return self.send(200, {"code": code, "output": out})
            return self.send(404, {"error": "not found"})
        except Exception as e:
            return self.send(500, {"error": str(e)})

    def action(self, cfg, aid, body):
        a = cfg["actions"].get(aid)
        if not a:
            return self.send(404, {"error": "unknown action"})
        cmd = a["cmd"]
        for prm in a.get("params", []):
            cmd = cmd.replace("{%s}" % prm, shlex.quote(str(body.get(prm, ""))))
        code, out = run(cmd, a.get("root", False), timeout=a.get("timeout", 30))
        return self.send(200, {"code": code, "output": out})

    def service(self, cfg, sid, op):
        s = cfg["services"].get(sid)
        if not s or op not in ("start", "stop", "restart"):
            return self.send(404, {"error": "unknown service or operation"})
        if s.get("protected") and op != "start":
            return self.send(403, {"error": "%s is protected; stopping it could lock you out" % s.get("label", sid)})
        root = s.get("root", False)
        out = ""
        code = 0
        if op in ("stop", "restart"):
            code, o = run(s["stop_cmd"], root)
            out += o
            time.sleep(1)
        if op in ("start", "restart"):
            # start in the background so long-running daemons don't block the request
            code, o = run("nohup sh -c %s >/dev/null 2>&1 &" % shlex.quote(s["start_cmd"]), root)
            out += o
            time.sleep(2)
        return self.send(200, {"code": code, "output": out, "services": services_status(cfg)})

    def camera(self, cfg, cam):
        cmd = cfg["camera"].get(cam + "_cmd")
        if not cmd:
            return self.send(404, {"error": "camera not configured"})
        outp = path("out", "cam.jpg")
        os.makedirs(path("out"), exist_ok=True)
        if os.path.exists(outp):
            os.remove(outp)
        code, out = run(cmd.replace("{out}", shlex.quote(outp)), cfg["camera"].get("root", False), timeout=40)
        if code != 0 or not os.path.exists(outp):
            return self.send(500, {"error": "camera failed", "output": out[-1000:]})
        with open(outp, "rb") as f:
            return self.send(200, body=f.read(), ctype="image/jpeg")


def main():
    os.makedirs(HOME, exist_ok=True)
    cfg = load_json("config.json", DEFAULT_CONFIG)
    if not cfg.get("token"):
        raise SystemExit("No token in %s; run install.sh first" % path("config.json"))
    Handler.cfg = cfg
    threading.Thread(target=scheduler, args=(lambda: Handler.cfg,), daemon=True).start()
    threading.Thread(target=updater, args=(lambda: Handler.cfg,), daemon=True).start()
    ThreadingHTTPServer.allow_reuse_address = True
    srv = ThreadingHTTPServer(("0.0.0.0", int(cfg["port"])), Handler)
    print("phonectl %s listening on :%s" % (VERSION, cfg["port"]), flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
