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
sh(main); time.sleep(7); db=pull(); print("old version",db.execute("pragma user_version").fetchone())
db.execute("insert into offers(timestampMs,fare,pickupMiles,pickupMinutes,tripMiles,tripMinutes,verdict,accepted,acceptedAtMs,tip,source) values(?,18.5,1,4,8,20,'ACCEPT',1,?,2,'OCR')",(now-60000,now-60000)); push(db)
print("upgrade",sh("install -r -g app/build/outputs/apk/debug/app-debug.apk")); sh(main); time.sleep(6); tap("I'm Online"); tap("AGREE"); tap("CONTINUE WITHOUT"); tap("Start now","Start"); time.sleep(2)
def fake(t,wait=11): sh(f"shell am start -n {P}/.ui.FakeDriverActivity --es t '"+t.replace(" ","_")+"'"); time.sleep(wait)
geo=[0]
def drive(n):
    for _ in range(n): geo[0]+=1; sh(f"emu geo fix {-97.74+geo[0]*0.0015:.5f} 30.27"); time.sleep(1.5)
drive(3)
fake("Finding trips",9)
fake("UberX|$24.75|5 min (1.2 mi) away|Main St, Midtown|23 mins (9.4 mi) trip|Airport Blvd, Northside|Accept",13); shot("01_green")
fake("Main St|0.3 mi|Picking up Josefina|4 min - 1.1 mi",12); shot("02_pickup"); drive(8); time.sleep(4)
fake("Waiting for rider|1:30|Josefina|Start UberX",11)
fake("Airport Blvd|2.1 mi|Dropping off Josefina|14 min - 7.7 mi",11); drive(8); time.sleep(6); shot("03_trip")
fake("Arrived at dropoff|Josefina|Complete UberX",12)
fake("Trip completed|Rate your rider",11); shot("04_done")
fake("Finding trips",11)
fake("UberX|$6.10|6 min (2.2 mi) away|Oak St, Midtown|18 mins (7.0 mi) trip|Elm Rd, Eastside|Accept",13); shot("05_red")
fake("Finding trips",11); shot("06_idle")
sh(main); time.sleep(5); shot("07_dash"); tap("Ride History"); time.sleep(3); shot("08_history")
db=pull(); print("new version",db.execute("pragma user_version").fetchone())
for r in db.execute("select fare,accepted,inProgress,verdict,(pickedUpAtMs-acceptedAtMs)/1000,(completedAtMs-acceptedAtMs)/1000 from offers"): print("offer",r)
print("points",db.execute("select count(*) from track_points").fetchone())
out.flush(); print("UICRASH:\n",sh("logcat -d -b crash")[:6000])
