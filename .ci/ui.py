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
print(sh(cal)); time.sleep(7); shot("04_phone_offer"); print("HUD offer",hud())
# drag over bright area, starting on a button
f=hud(); 
if f:
    a=list(map(int,re.findall(r'\d+',f))); sh(f"shell input swipe {a[0]+200} {a[3]-60} {a[0]+200} {a[3]+700} 600"); time.sleep(1.5); shot("05_phone_dragged_bright"); print("HUD dragged",hud())
    sh(f"shell input swipe 500 {int(re.findall(r'\d+',hud())[1])+60} 3000 5000 600"); time.sleep(1); print("HUD clamped",hud())
sh("shell wm density 420"); sh("shell wm size 2176x1812"); time.sleep(6); print("HUD fold",hud()); print(sh(cal)); time.sleep(6); shot("06_fold_offer"); print("HUD fold offer",hud())
sh("shell input keyevent BACK"); print(sh(main)); time.sleep(4); shot("07_fold_main")
sh("shell wm size 1812x2176"); time.sleep(5); shot("08_fold_portrait_main"); print("HUD fold portrait",hud())
sh("shell wm size 840x2260"); sh("shell wm density 480"); time.sleep(6); print(sh(cal)); time.sleep(6); shot("09_cover_offer"); print("HUD cover",hud())
sh("shell wm size 2400x1080"); sh("shell wm density 420"); time.sleep(5); print(sh(cal)); time.sleep(6); shot("10_sideways_offer"); print("HUD sideways",hud())
sh("shell wm size reset"); sh("shell wm density reset"); time.sleep(5)
sh("shell input keyevent BACK"); print(sh(main)); time.sleep(4); print("HUD back on phone",hud())
print("service:",sh(f"shell dumpsys activity services {P} | grep -E 'isForeground|types='"))
tap("I'm Offline","I&apos;m Offline"); time.sleep(2); print("HUD after offline",hud()); shot("11_offline")
print("service after:",sh(f"shell dumpsys activity services {P} | grep -E 'ServiceRecord' | head -3"))
print("offers:",sh(f"shell sqlite3 /data/data/{P}/databases/ubertracker.db 'select fare,pickupMiles,pickupMinutes,tripMiles,tripMinutes,dropoffZone,verdict from offers'"))
print("CRASHES:\n",sh("logcat -d -b crash")[:6000])
print("WARN:\n",sh(f"logcat -d *:W | grep -iE 'ubertracker|mlkit|datatransport|MediaProjection' | tail -30")[:5000])
