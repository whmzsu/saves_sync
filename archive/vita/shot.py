import subprocess, sys
W,H=2400,1080
dev='ZY22G2JHJG'
subprocess.run(['adb','-s',dev,'shell','screencap -p /sdcard/cur.png'],capture_output=True)
subprocess.run(['adb','-s',dev,'pull','/sdcard/cur.png','archive/vita/cur.png'],capture_output=True)
raw=subprocess.check_output(['ffmpeg','-v','error','-i','archive/vita/cur.png','-f','rawvideo','-pix_fmt','rgb24','-'])
def px(x,y):
    i=(y*W+x)*3; return raw[i],raw[i+1],raw[i+2]
def boxes(pred):
    seen=bytearray(W*H); comps=[]
    for y in range(0,H,4):
        for x in range(0,W,4):
            if seen[y*W+x] or not pred(x,y): continue
            stack=[(x,y)]; minx=maxx=x; miny=maxy=y; cnt=0
            seen[y*W+x]=1
            while stack:
                cx,cy=stack.pop()
                for nx,ny in ((cx+4,cy),(cx-4,cy),(cx,cy+4),(cx,cy-4)):
                    if 0<=nx<W and 0<=ny<H and not seen[ny*W+nx] and pred(nx,ny):
                        seen[ny*W+nx]=1; cnt+=1
                        minx=min(minx,nx);maxx=max(maxx,nx);miny=min(miny,ny);maxy=max(maxy,ny)
                        stack.append((nx,ny))
            if cnt>150:
                comps.append((minx,miny,maxx,maxy,((minx+maxx)//2,(miny+maxy)//2),cnt))
    return comps
print('DARK:')
for c in boxes(lambda x,y: all(v<95 for v in px(x,y))): print(c)
print('BLUE:')
for c in boxes(lambda x,y: px(x,y)[2]>180 and px(x,y)[2]-px(x,y)[0]>60): print(c)
