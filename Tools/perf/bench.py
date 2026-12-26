"""Scroll benchmark on an emulator: UI-thread time per frame for each bottom tab. Synthetic data only."""
import json, math, random, subprocess, sys, time, sqlite3, datetime as dt, os
def adb(*a, check=False, t=120):
    r = subprocess.run(["adb", *a], capture_output=True, text=True, timeout=t)
    if check and r.returncode: raise SystemExit(r.stdout + r.stderr)
    return r.stdout
def sh(c, **k): return adb("shell", c, **k)
def pct(v, p): v = sorted(v); return v[min(len(v) - 1, int(p / 100 * len(v)))] if v else float("nan")
label, apk, pkg = sys.argv[1:4]; out = sys.argv[4]; os.makedirs(out, exist_ok=True)
adb("root"); time.sleep(4); adb("wait-for-device")
adb("uninstall", pkg); print(adb("install", "-r", apk, t=300).strip())
for p in ["BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "POST_NOTIFICATIONS", "ACCESS_FINE_LOCATION"]: sh(f"pm grant {pkg} android.permission.{p}")
prefs = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><boolean name="noop.onboarded" value="true" />
<string name="noop.acceptedTermsVersion">2.0</string><string name="noop.lastSeenChangelogVersion">12.0.0</string>
<boolean name="noop.journalReminder" value="false" /></map>"""
open("/tmp/noop_prefs.xml", "w").write(prefs)
zone = dt.datetime.now().astimezone().tzinfo
def dbs():
    today = dt.date.today(); rng = random.Random(4)
    for f in ("/tmp/noop_oximetry.db", "/tmp/noop_cgm.db"):
        if os.path.exists(f): os.remove(f)
    o = sqlite3.connect("/tmp/noop_oximetry.db"); o.execute("CREATE TABLE spo2 (ts INTEGER PRIMARY KEY NOT NULL, spo2 INTEGER, hr INTEGER, motion INTEGER, source TEXT NOT NULL)"); o.execute("PRAGMA user_version=1")
    g = sqlite3.connect("/tmp/noop_cgm.db"); g.execute("CREATE TABLE glucose (ts INTEGER PRIMARY KEY NOT NULL, mgdl REAL NOT NULL, source TEXT NOT NULL)"); g.execute("PRAGMA user_version=1")
    for back in range(3):
        d = today - dt.timedelta(days=back); s = int(dt.datetime.combine(d - dt.timedelta(days=1), dt.time(23)).timestamp())
        o.executemany("INSERT INTO spo2 VALUES (?,?,?,?,?)", [(s + 2*i, 95 - (4 if i % 700 < 10 else 0) + rng.randint(-1, 0), 60, 0, "x") for i in range(14400)])
        g.executemany("INSERT OR REPLACE INTO glucose VALUES (?,?,?)", [(s + 60*i, 95 + 20*math.sin(i/40), "x") for i in range(1440)])
    o.commit(); g.commit(); o.close(); g.close()
dbs()
uid = sh(f"stat -c %u /data/data/{pkg}").strip()
def put(src, sub, name):
    base = f"/data/data/{pkg}/{sub}"; sh(f"mkdir -p {base}"); adb("push", src, f"{base}/{name}"); sh(f"chown -R {uid}:{uid} {base}; restorecon -R {base}; chmod 771 {base}; chmod 660 {base}/{name}")
put("/tmp/noop_prefs.xml", "shared_prefs", "noop_prefs.xml")
start = f"monkey -p {pkg} -c android.intent.category.LAUNCHER 1"
sh(start); time.sleep(75); sh(f"am force-stop {pkg}")
put("/tmp/noop_oximetry.db", "databases", "noop_oximetry.db"); put("/tmp/noop_cgm.db", "databases", "noop_cgm.db")
put("/tmp/noop_prefs.xml", "shared_prefs", "noop_prefs.xml")   # again: the first start can drop it
print("compile:", sh(f"cmd package compile -m speed-profile -f {pkg}", t=300).strip()); print(sh(f"dumpsys package {pkg} | grep -A3 -i 'dexopt state' ; dumpsys package {pkg} | grep -i 'status=' | head -2").strip())
sh("logcat -c"); res = {}
t = sh(f"am start -W -n $(cmd package resolve-activity --brief {pkg} | tail -1)"); res["cold_start_ms"] = [l for l in t.splitlines() if "TotalTime" in l]
time.sleep(25)
sh("uiautomator dump /sdcard/u.xml"); gate = "Before you use NOOP" in sh("cat /sdcard/u.xml")
if gate: print("STUCK ON TERMS GATE"); sys.exit(1)
w, h = map(int, sh("wm size").split()[-1].split("x"))
def shot(n):
    with open(f"{out}/{label}-{n}.png", "wb") as f: f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
def frames():
    txt = sh(f"dumpsys gfxinfo {pkg} framestats"); ui, tot = [], []; cols = None; inside = False
    for l in txt.splitlines():
        if l.startswith("---PROFILEDATA---"): inside = not inside; cols = None; continue
        if not inside: continue
        f = l.strip().rstrip(",").split(",")
        if cols is None: cols = {n: i for i, n in enumerate(f)}; continue
        try:
            v = [int(x) for x in f]
            if v[cols["Flags"]] & 1: continue
            ui.append((v[cols["SyncQueued"]] - v[cols["HandleInputStart"]]) / 1e6); tot.append((v[cols["FrameCompleted"]] - v[cols["IntendedVsync"]]) / 1e6)
        except Exception: pass
    return ui, tot
for i, x in enumerate([.1, .3, .5, .7, .9]):
    sh(f"input tap {int(w*x)} {int(h*.955)}"); time.sleep(6); shot(f"tab{i}")
    ui, tot = [], []
    for rnd in range(3):
        for direction in (1, 1, 1, 1, -1, -1, -1, -1):
            a, b = (int(h*.78), int(h*.25)) if direction > 0 else (int(h*.25), int(h*.78))
            sh(f"dumpsys gfxinfo {pkg} reset"); sh(f"input swipe {w//2} {a} {w//2} {b} 110"); time.sleep(.9)
            u, f = frames(); ui += u; tot += f
        if rnd == 0: shot(f"tab{i}-after")
    r = dict(frames=len(ui), ui_p50=pct(ui, 50), ui_p90=pct(ui, 90), ui_p95=pct(ui, 95), ui_p99=pct(ui, 99), ui_max=max(ui or [0]), ui_over16=100*sum(u > 16.7 for u in ui)/max(1, len(ui)), ui_over8=100*sum(u > 8.3 for u in ui)/max(1, len(ui)))
    res[f"tab{i}"] = {k: round(v, 1) for k, v in r.items()}; print(label, f"tab{i}", res[f"tab{i}"], flush=True)
crash = sh("logcat -d -b crash | head -60"); res["crash"] = crash[-3000:]; print("CRASH LOG:", crash[:3000])
res["alive"] = bool(sh(f"pidof {pkg}").strip()); json.dump(res, open(f"{out}/{label}.json", "w"), indent=1); print(json.dumps(res["cold_start_ms"]), "alive", res["alive"])
