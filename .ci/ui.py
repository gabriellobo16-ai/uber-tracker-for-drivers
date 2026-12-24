import sys
import os
import subprocess, time, re, io, base64, os
from PIL import Image
P="com.ubertracker.drivers"
def sh(c, b=False):
    r=subprocess.run("adb "+c, shell=True, capture_output=True, timeout=120)
    return r.stdout if b else (r.stdout+r.stderr).decode(errors="replace").strip()
out=open("shots.txt","w")
def shot(n):
    im=Image.open(io.BytesIO(sh("exec-out screencap -p",True))).convert("RGB")
    im.thumbnail((1100,1100)); f=io.BytesIO(); im.save(f,"JPEG",quality=72)
    b=base64.b64encode(f.getvalue()).decode()
    out.write(f"@@SHOT {n}\n"); out.writelines(b[i:i+4000]+"\n" for i in range(0,len(b),4000)); out.write("@@END\n"); out.flush()
def ui():
    sh("shell uiautomator dump /sdcard/u.xml"); return sh("shell cat /sdcard/u.xml")
def tap(*texts, tries=6):
    for _ in range(tries):
        x=ui()
        for t in texts:
            m=re.search(r'text="(%s)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%t,x)
            if m:
                a=list(map(int,m.groups()[-4:])); sh(f"shell input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); print("tapped",m.group(1)); time.sleep(2); return True
        time.sleep(1.5)
    print("NOT FOUND",texts, re.findall(r'text="([^"]+)"',x)[:30]); return False
def hud():
    m=re.search(r'Window #\d+ Window\{\S+ u0 com\.ubertracker\.drivers\}:.*?(?=\n  Window #|\Z)', sh("shell dumpsys window windows"), re.S)
    f=re.search(r' frame=(\[\S+\]\[\S+\])', m.group(0)) if m else None
    return f.group(1) if f else None
print(sh("root")); time.sleep(4); sh("wait-for-device")
print(sh("install -g old.apk"))
sh(f"shell appops set {P} SYSTEM_ALERT_WINDOW allow"); sh("logcat -c")
sh("shell settings put global hide_error_dialogs 1"); time.sleep(25)
sh("emu geo fix -97.74 30.27")
main=f"shell am start -n {P}/.ui.MainActivity"; cal=f"shell am start -n {P}/.ui.CalibrationActivity"
import sqlite3, sys; sys.path.insert(0,".ci"); import seed
D=f"/data/data/{P}/databases"
def pull():
    sh(f"shell am force-stop {P}"); subprocess.run("rm -f /tmp/u.db*",shell=True)
    for x in ("","-wal","-shm"): sh(f"pull {D}/ubertracker.db{x} /tmp/u.db{x}")
    return sqlite3.connect("/tmp/u.db")
def push(db):
    db.commit(); db.execute("pragma wal_checkpoint(truncate)"); db.execute("pragma journal_mode=delete"); db.commit(); db.close()
    own=sh(f"shell stat -c %u:%g {D}"); sh(f"shell rm -f {D}/ubertracker.db-wal {D}/ubertracker.db-shm"); sh(f"push /tmp/u.db {D}/ubertracker.db"); sh(f"shell chown {own} {D}/ubertracker.db"); sh(f"shell restorecon {D}/ubertracker.db")
now=int(time.time()*1000)
sh(main); time.sleep(20); db=pull(); print("old version",db.execute("pragma user_version").fetchone())
db.execute("insert into offers(timestampMs,fare,pickupMiles,pickupMinutes,tripMiles,tripMinutes,verdict,accepted,acceptedAtMs,tip,source) values(?,10.4,1,4,8,20,'ACCEPT',1,?,0,'OCR')",(now-60000,now-60000)); push(db)
print("upgrade",sh("install -r -g app/build/outputs/apk/debug/app-debug.apk")); sh(main); time.sleep(6); 
if "responding" in ui(): tap("Wait"); time.sleep(8); sh(main); time.sleep(6)
tap("I'm Online"); tap("AGREE"); tap("CONTINUE WITHOUT"); tap("Start now","Start"); time.sleep(2)
def fake(t,wait=11): sh(f"shell am start -n {P}/.ui.FakeDriverActivity --es t "+t.encode().hex()); time.sleep(wait)

if not hud():
    sh(main); time.sleep(8); tap("I'm Online"); tap("AGREE",tries=2); tap("CONTINUE WITHOUT",tries=2); tap("Start now","Start"); time.sleep(4)
if not hud(): shot("00_noHud"); print("OVERLAY NEVER OPENED DIED"); sys.exit(1)
print("MODE",os.environ["MODE"],sh("get-state"))
if os.environ["MODE"]=="moving":
  for k in ("animator_duration_scale","window_animation_scale","transition_animation_scale"): sh(f"shell settings put global {k} 1")
n=[0]
def burst(secs, keep):
    raw=[]; t0=time.time()
    while time.time()-t0<secs:
        b=sh("exec-out screencap -p",True)
        if b[:4]==b"\x89PNG": raw.append(b)
        else: print("BAD CAPTURE",len(b),sh("get-state")); time.sleep(1)
        time.sleep(0.35)
    if not raw: return
    step=max(1,len(raw)//keep)
    for b in raw[::step][:keep]:
        im=Image.open(io.BytesIO(b)).convert("RGB").crop((0,140,1080,1300)); im.thumbnail((900,900)); f=io.BytesIO(); im.save(f,"JPEG",quality=85); e=base64.b64encode(f.getvalue()).decode()
        out.write(f"@@SHOT f{n[0]:02d}\n"); n[0]+=1; out.writelines(e[k:k+4000]+"\n" for k in range(0,len(e),4000)); out.write("@@END\n")
def ride(fare):
    fake(f"UberX|${fare}|5 min (1.2 mi) away|Main St, Midtown|23 mins (9.4 mi) trip|Airport Blvd, Northside|Accept",14)
    fake("Main St|0.3 mi|Picking up Josefina|4 min - 1.1 mi",14); fake("Airport Blvd|Dropping off Josefina|14 min - 7.7 mi",14); fake("Arrived at dropoff|Josefina|Complete UberX",14)
    fake("Trip completed|Rate your rider",0); burst(17,14); fake("Finding trips",12)
fake("Finding trips",9)
burst(3,1)
def app(): sh(main); time.sleep(6)
def swipe(): sh("shell input swipe 540 1700 540 900 400"); time.sleep(2)
ride("115.00"); burst(2,1)
print("STEP one tap only"); tap("Reset"); burst(1,1); time.sleep(5); burst(1,1)
print("STEP two taps")
tap("Reset")
x=ui(); m=re.search(r'text="Sure\?"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x); print("sure visible",bool(m))
a=list(map(int,m.groups())) if m else [0]*4; sh(f"shell input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(4)
if "$0 out of" not in ui() and not m: print("second tap late")
burst(1,1); shot("01_hud")
tap("Reset"); 
x=ui(); m=re.search(r'text="Sure\?"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',x)
if m: a=list(map(int,m.groups())); sh(f"shell input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}"); time.sleep(1); shot("02_again")
ride("90.00"); burst(2,1)
app(); shot("03_main"); 
if not tap("Reset goal",tries=2): swipe(); tap("Reset goal")
shot("04_dialog"); tap("RESET","Reset"); time.sleep(3); shot("05_after")
fake("Finding trips",4); burst(2,1); app()
if not tap("Undo reset",tries=2): swipe(); tap("Undo reset")
time.sleep(3); shot("06_undone"); fake("Finding trips",4); burst(2,1)
sh("shell wm size 840x2260"); sh("shell wm density 480"); time.sleep(8); shot("07_cover")
db=pull()
for r in db.execute("select fare,accepted,inProgress from offers"): print("offer",r)
out.flush(); print("UICRASH:\n",sh("logcat -d -b crash")[:6000])
