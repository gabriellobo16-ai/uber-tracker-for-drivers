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
# 1. upgrade keeps old data
sh(main); time.sleep(7); db=pull()
print("old version",db.execute("pragma user_version").fetchone())
db.execute("insert into offers(timestampMs,fare,pickupMiles,pickupMinutes,tripMiles,tripMinutes,dropoffZone,verdict,accepted,acceptedAtMs,tip,source) values(?,18.5,1,4,8,20,'austin','ACCEPT',1,?,2,'OCR')",(now-3*86400000,now-3*86400000))
db.execute("insert into zones(key,label,keywords,custom,samples) values('austin','Austin','',0,3)")
push(db); print("upgrade",sh("install -r -g app/build/outputs/apk/debug/app-debug.apk"))
sh(main); time.sleep(7); shot("01_dash"); tap("Ride History"); time.sleep(3); shot("02_old_ride"); db=pull()
print("new version",db.execute("pragma user_version").fetchone(),"offers",db.execute("select fare,tip,accepted,dropoffZone,pickupArea from offers").fetchall(),"zones",db.execute("select key from zones").fetchall())
# 2. recording while online
sh(main); time.sleep(5); tap("I'm Online"); tap("AGREE"); tap("CONTINUE WITHOUT"); tap("Start now","Start"); time.sleep(2); sh(cal)
for k in range(40): sh(f"emu geo fix {-97.74+k*0.0009:.5f} 30.27"); time.sleep(1.6)
sh("shell input keyevent BACK"); time.sleep(2); tap("Ride History"); time.sleep(4); shot("03_live"); tap("Dashboard"); tap("I'm Offline"); time.sleep(3); db=pull()
print("OWN SCREEN READ" if db.execute("select count(*) from offers where source='OCR' and pickupArea is not null").fetchone()[0]!=1 else "own screen ignored"); print("recorded shifts",db.execute("select (endMs-startMs)/1000 from shifts").fetchall(),"points",db.execute("select count(*),sum(newStretch) from track_points").fetchall(),"offers",db.execute("select fare,pickupArea,dropoffArea,lat,lon,accepted from offers").fetchall(),"buckets",db.execute("select * from hour_buckets").fetchall())
# 3. a full evening
print("seeded points",seed.shift(db,now-86400000*1-3*3600000)); db.execute("delete from shifts where id=1"); push(db)
sh(main); time.sleep(5); tap("Ride History"); time.sleep(3); tap("‹"); time.sleep(3); shot("04_history")
sh("shell input swipe 500 2000 500 1500 400"); time.sleep(1); tap("\\$27.40","\\$12.10"); time.sleep(2); shot("05_ride"); tap("Declined \\(\\d+\\)"); time.sleep(1); 
x=ui(); m=re.search(r'text="DECLINED"[^>]*?bounds="\[(\d+),(\d+)\]',x); 
if m: sh(f"shell input tap {int(m.group(1))+20} {int(m.group(2))+10}"); time.sleep(2)
shot("06_declined"); tap("Accepted \\(\\d+\\)"); time.sleep(1); shot("07_accepted")
sh("shell wm density 420"); sh("shell wm size 2176x1812"); time.sleep(7); shot("08_fold"); sh("shell wm size 840x2260"); sh("shell wm density 480"); time.sleep(6); shot("09_cover"); sh("shell wm size 2400x1080"); sh("shell wm density 420"); time.sleep(6); shot("10_side")
sh("shell wm size reset"); sh("shell wm density reset"); time.sleep(5); tap("Dashboard"); time.sleep(1)
sh("shell input swipe 500 1700 500 500 300"); time.sleep(2); shot("11_dash_mid")
for _ in range(6): sh("shell input swipe 500 1800 500 400 200")
time.sleep(2); shot("12_dash_end")
x=ui(); print("leftovers",[t for t in ("Zones","Export","Offer area","telemetry") if t in x])
print("shortcut",sh(f"shell dumpsys shortcut {P} | grep -c calibrate"))
out.flush(); print("UICRASH:\n",sh("logcat -d -b crash")[:6000]); print("ERR",sh(f"logcat -d *:E | grep -iE 'room|sqlite|ubertracker' | tail -8"))
