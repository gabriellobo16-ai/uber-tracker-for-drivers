import random, math, time, sqlite3
def shift(db, start_ms, seed=4):
    rnd=random.Random(seed); lat,lon=30.2672,-97.7431; t=start_ms; pts=[]; hd=0
    sid=db.execute("insert into shifts(startMs,endMs) values(?,?)",(t,t)).lastrowid
    def add(): pts.append((sid,t,lat,lon,1 if not pts else 0))
    add()
    def drive(minutes, bias):
        nonlocal lat,lon,t,hd
        left=minutes*60
        while left>0:
            block=rnd.choice([30,45,60,75]); block=min(block,left); d=rnd.random()
            ang=bias if d<.6 else bias+rnd.choice([-1,1])*math.pi/2
            ang=round(ang/(math.pi/2))*(math.pi/2)+0.25
            for _ in range(int(block//9)+1):
                m=9*rnd.uniform(9,15); lat+=m*math.cos(ang)/110540; lon+=m*math.sin(ang)/96000; t+=9000; add()
            left-=block
    def wait(s):
        nonlocal t
        t+=int(s*1000)
    places=["S Congress Ave & Live Oak St, Austin","E 6th St & Comal St, Austin","Barton Springs Rd, Austin","Burnet Rd & W 45th St, Austin","Airport Blvd & E 51st St, Austin","S Lamar Blvd & Oltorf St, Austin","Rainey St, Austin","The Domain, Austin","Manor Rd, Austin","Mueller Blvd, Austin"]
    def offer(fare,pm,pt,tm,tt,acc,verdict,tip=0):
        a,b=rnd.sample(places,2)
        db.execute("insert into offers(timestampMs,fare,pickupMiles,pickupMinutes,tripMiles,tripMinutes,verdict,accepted,acceptedAtMs,tip,source,pickupArea,dropoffArea,lat,lon) values(?,?,?,?,?,?,?,?,?,?,'OCR',?,?,?,?)",(t,fare,pm,pt,tm,tt,verdict,acc,t+4000 if acc else None,tip,a,b,lat,lon))
    drive(7,0); offer(4.12,2.1,8,3.0,11,0,"DECLINE")
    for k,(fare,pt,tt,b,tip) in enumerate([(14.75,4,16,math.pi/2,3),(9.80,3,11,math.pi,0),(27.40,6,24,-math.pi/2,5),(12.10,4,13,0,0)]):
        drive(3,b+math.pi/2); 
        if k!=1: offer(round(3+rnd.random()*4,2),3.1,9,2.2,10,0,"DECLINE")
        offer(fare,round(pt*.42,1),pt,round(tt*.42,1),tt,1,"ACCEPT",tip); drive(pt,b+math.pi/2); wait(95); drive(tt,b); wait(60)
    drive(6,math.pi)
    db.executemany("insert into track_points(shiftId,timeMs,lat,lon,newStretch) values(?,?,?,?,?)",pts)
    db.execute("update shifts set endMs=? where id=?",(t,sid)); return len(pts)
