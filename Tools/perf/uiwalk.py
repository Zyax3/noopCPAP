"""Open the fork's glucose and meal views on an emulator with synthetic data and screenshot them (German)."""
import datetime as dt, json, math, os, re, sqlite3, subprocess, sys, time
apk, pkg, out = sys.argv[1:4]; os.makedirs(out, exist_ok=True)
def adb(*a, t=300): return subprocess.run(["adb", *a], capture_output=True, text=True, timeout=t).stdout
def sh(c): return adb("shell", c)
adb("root"); time.sleep(4); adb("wait-for-device"); print(adb("install", "-r", apk).strip())
for p in ["BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "POST_NOTIFICATIONS", "ACCESS_FINE_LOCATION"]: sh(f"pm grant {pkg} android.permission.{p}")
uid = sh(f"stat -c %u /data/data/{pkg}").strip()
def put(src, sub, name):
    b = f"/data/data/{pkg}/{sub}"; sh(f"mkdir -p {b}"); adb("push", src, f"{b}/{name}"); sh(f"chown -R {uid}:{uid} {b}; restorecon -R {b}; chmod 771 {b}; chmod 660 {b}/{name}")
open("/tmp/p.xml", "w").write("""<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><boolean name="noop.onboarded" value="true" /><string name="noop.appLanguage">de</string>
<string name="noop.acceptedTermsVersion">2.0</string><string name="noop.lastSeenChangelogVersion">12.0.0</string><boolean name="noop.journalReminder" value="false" /></map>""")
now = int(time.time()); tz = dt.timezone.utc
g = sqlite3.connect("/tmp/g.db"); g.execute("CREATE TABLE glucose (ts INTEGER PRIMARY KEY NOT NULL, mgdl REAL NOT NULL, source TEXT NOT NULL)"); g.execute("PRAGMA user_version=1")
meals = []; today = dt.datetime.now(tz).date()
for back in range(14):
    d = today - dt.timedelta(days=back)
    for hh, title, c in ((8, "Haferbrei mit Beeren", 62), (13, "Linsensuppe mit Brot", 70), (19, "Nudeln mit Gemüse", 95)):
        t = dt.datetime.combine(d, dt.time(hh), tz)
        if t.timestamp() < now: meals.append(dict(time=t.isoformat(), title=title, details="Erfundene Testmahlzeit", carbs_g=c, protein_g=20, fat_g=12, kcal=4*c+188, note="Testdaten"))
ts = [dt.datetime.fromisoformat(m["time"]).timestamp() for m in meals]
g.executemany("INSERT INTO glucose VALUES (?,?,?)", [(s, 90 + 6*math.sin(s/2900) + sum(m["carbs_g"]*.8*math.exp(-((s-t-2600)/2000)**2) for m, t in zip(meals, ts) if 0 < s-t < 14400) - (26 if s % 86400 in range(10800, 13000) else 0), "x") for s in range(now - 14*86400, now, 60)])
g.commit(); g.close()
json.dump(dict(schema=1, meals=meals, complete_days=[(today - dt.timedelta(days=1)).isoformat()]), open("/tmp/m.json", "w"))
put("/tmp/p.xml", "shared_prefs", "noop_prefs.xml"); start = f"monkey -p {pkg} -c android.intent.category.LAUNCHER 1"
sh(start); time.sleep(75); sh(f"am force-stop {pkg}")
put("/tmp/p.xml", "shared_prefs", "noop_prefs.xml"); put("/tmp/g.db", "databases", "noop_cgm.db"); put("/tmp/m.json", "files", "noop-meals.json")
sh("logcat -c"); sh(start); time.sleep(25)
w, h = map(int, sh("wm size").split()[-1].split("x")); n = [0]
def shot(name):
    n[0] += 1
    open(f"{out}/{n[0]:02d}-{name}.png", "wb").write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True).stdout)
def nodes():
    sh("uiautomator dump /sdcard/u.xml"); x = sh("cat /sdcard/u.xml")
    return [(m[0] or m[1], [int(v) for v in re.findall(r"\d+", m[2])]) for m in re.findall(r'text="([^"]*)"[^>]*?content-desc="([^"]*)"[^>]*?bounds="([^"]*)"', x) if m[0] or m[1]]
def find(*texts): return next(((t, b) for t, b in nodes() if any(q.lower() in t.lower() for q in texts) and b[1] < h*.88), None)
def tap(hit): b = hit[1]; sh(f"input tap {(b[0]+b[2])//2} {(b[1]+b[3])//2}"); time.sleep(5)
def swipe(): sh(f"input swipe {w//2} {int(h*.75)} {w//2} {int(h*.35)} 400"); time.sleep(1.5)
def hunt(*texts, tries=16):
    for _ in range(tries):
        hit = find(*texts)
        if hit: return hit
        swipe()
    print("NOT FOUND", texts, [t for t, _ in nodes()][:60]); return None
def tab(x): sh(f"input tap {int(w*x)} {int(h*.955)}"); time.sleep(5)
tab(.9); shot("more")
hit = hunt("Gesundheit")
if hit:
    tap(hit); hit = hunt("Tagesverlauf", tries=20); shot("health")
    if hit:
        tap(hit); shot("day"); swipe(); shot("day2"); swipe(); shot("day3")
        for _ in range(4): sh(f"input swipe {w//2} {int(h*.35)} {w//2} {int(h*.8)} 300"); time.sleep(.5)
        b = find("Vorheriger Tag"); 
        if b: tap(b); shot("yesterday"); swipe(); swipe(); shot("yesterday2")
        sh("input keyevent 4"); time.sleep(2)
tab(.5); hit = hunt("Glukose in der Nacht", tries=22); swipe() if hit else None; shot("sleep")
sh("input keyevent 4"); tab(.9); hit = hunt("Trainings", "Workouts")
if hit:
    tap(hit); shot("workouts"); hit = hunt("Radfahren", "Laufen", "Cycling", "Running", "Kraft", "Strength", tries=8)
    if hit: tap(hit); shot("workout"); hunt("Schattiert", tries=6); shot("workout2")
c = sh("logcat -d -b crash | head -60"); print("CRASH LOG:", c[:3000]); print("alive", bool(sh(f"pidof {pkg}").strip()))
