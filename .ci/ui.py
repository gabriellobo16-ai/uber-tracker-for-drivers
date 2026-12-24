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
print(sh("install -g app/build/outputs/apk/debug/app-debug.apk"))
sh(f"shell appops set {P} SYSTEM_ALERT_WINDOW allow"); sh("logcat -c")
sh("emu geo fix -97.74 30.27")
main=f"shell am start -n {P}/.ui.MainActivity"; cal=f"shell am start -n {P}/.ui.CalibrationActivity"
print(sh(main)); time.sleep(6); shot("01_phone_main")
tap("I'm Online","I&apos;m Online"); tap("AGREE","Agree"); tap("CONTINUE WITHOUT","Continue without")
time.sleep(2); shot("02_consent")
tap("Start now","Start","Share screen","Start recording","START NOW"); time.sleep(4)
print("HUD phone",hud()); shot("03_phone_online")
print(sh(cal)); time.sleep(12); shot("04_phone_offer"); print("HUD offer",hud())
f=list(map(int,re.findall(r"\d+",hud())))
W=f[2]-f[0]
def btn(n, dy=70): sh(f"shell input tap {f[0]+int(W*(0.05+0.235*(n+0.5)))} {f[3]-dy}"); time.sleep(1.5)
btn(0); shot("05_logged"); f=list(map(int,re.findall(r"\d+",hud())))
btn(2); f=list(map(int,re.findall(r"\d+",hud()))); shot("06_tips"); btn(2)
sh(f"shell appops set {P} GET_USAGE_STATS allow"); time.sleep(5); shot("07_standby")
sh("shell wm density 420"); sh("shell wm size 1812x2176"); time.sleep(6); sh("shell input keyevent BACK"); print(sh(main)); time.sleep(4)
a=list(map(int,re.findall(r"\d+",hud()))); sh(f"shell input swipe {a[0]+300} {a[1]+40} {a[0]+300} 4000 600"); time.sleep(2); shot("08_fold_main_clear")
sh("shell wm size reset"); sh("shell wm density reset"); time.sleep(5)
tap("I'm Offline"); time.sleep(3); shot("09_offline")
sh("root"); sh(f"pull /data/data/{P}/databases/ubertracker.db /tmp/u.db"); sh(f"pull /data/data/{P}/databases/ubertracker.db-wal /tmp/u.db-wal")
import sqlite3
try:
    d=sqlite3.connect("/tmp/u.db"); print("offers:",d.execute("select fare,pickupMiles,pickupMinutes,tripMiles,tripMinutes,dropoffZone,verdict,accepted,tip,source from offers").fetchall()); print("zones:",d.execute("select key,label,lat,lon,samples from zones").fetchall()); print("buckets:",d.execute("select * from hour_buckets").fetchall())
except Exception as e: print("db",e)
for _ in range(9):
    if "Check for Updates" in ui(): break
    sh("shell input swipe 500 1900 500 700 300"); time.sleep(1)
sh("shell input swipe 500 1500 500 1100 300"); time.sleep(1)
tap("Check for Updates"); time.sleep(5); shot("10_update_dialog"); tap("UPDATE NOW","Update Now"); time.sleep(1); shot("11_downloading"); 
for k in range(6): time.sleep(4); shot(f"12_after_{k}")
print("UICHK:\n",sh("logcat -d -v time -s UICHK")[:9000])
print("CRASHES:\n",sh("logcat -d -b crash")[:6000])
