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
nums=lambda: list(map(int,re.findall(r"\d+",hud())))
sh("shell input keyevent HOME"); time.sleep(3); sh("shell input swipe 540 1700 540 300 250"); time.sleep(4); shot("00_launcher")
sh(main); time.sleep(6); shot("01_main")
tap("I'm Online"); tap("AGREE"); tap("CONTINUE WITHOUT"); tap("Start now","Start"); time.sleep(3); shot("02_online")
sh(cal); time.sleep(14); f=nums(); print("HUD",f); shot("03_offer")
sh(f"shell input tap {f[0]+160} {f[3]-250}"); time.sleep(2); shot("04_no"); f=nums()
sh(f"shell input swipe 300 {f[1]+60} 300 {f[1]+900} 500"); time.sleep(1); shot("05_bright")
sh("shell wm density 420"); sh("shell wm size 1812x2176"); time.sleep(5); sh("shell input keyevent BACK"); time.sleep(3); shot("06_fold_main")
sh("shell wm size reset"); sh("shell wm density reset"); time.sleep(4)
print("UICRASH:\n",sh("logcat -d -b crash")[:6000])
