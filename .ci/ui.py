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
def tank():
    m=re.search(r'content-desc="(Daily goal[^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',ui()); print("tank",m and m.groups()); return list(map(int,m.groups()[1:])) if m else None
sh(main); time.sleep(6)
sh("shell uiautomator dump /sdcard/u.xml"); a=tank()
shot("00_main")
if a:
    for k in ("animator_duration_scale","window_animation_scale","transition_animation_scale"): sh(f"shell settings put global {k} 1")
    time.sleep(3); raw=[]
    sh(f"shell input tap {(a[0]+a[2])//2} {(a[1]+a[3])//2}")
    t0=time.time()
    while time.time()-t0<14: raw.append((time.time()-t0, sh("exec-out screencap -p",True)))
    print("frames",[round(t,1) for t,_ in raw])
    box=(20,a[1]-60,1060,a[3]+60)
    for n,(t,b) in enumerate(raw[:24]):
        im=Image.open(io.BytesIO(b)).convert("RGB").crop(box); im.thumbnail((620,620)); f=io.BytesIO(); im.save(f,"JPEG",quality=85); e=base64.b64encode(f.getvalue()).decode()
        out.write(f"@@SHOT f{n:02d}\n"); out.writelines(e[k:k+4000]+"\n" for k in range(0,len(e),4000)); out.write("@@END\n")
sh("shell wm density 420"); sh("shell wm size 1812x2176"); time.sleep(6); shot("90_fold")
sh("shell wm size 840x2260"); sh("shell wm density 480"); time.sleep(6); shot("91_cover")
print("gfx",sh(f"shell dumpsys gfxinfo {P} | grep -E 'Total frames|Janky|50th|90th'"))
out.flush(); print("UICRASH:\n",sh("logcat -d -b crash")[:6000])
