import os, sys, time, threading, urllib.request

def head(url):
    req = urllib.request.Request(url, method='HEAD', headers={'User-Agent': 'curl/8'})
    with urllib.request.urlopen(req, timeout=30) as r:
        return int(r.headers.get('Content-Length', 0)), r.headers.get('Accept-Ranges', '')

def fetch(url, name, nthreads=8):
    try:
        total, ranges = head(url)
    except Exception as e:
        print('HEAD fail', name, e, flush=True)
        total, ranges = 0, ''
    if total <= 0:
        print('no length', name, flush=True)
        return False
    print(name, 'total', total, 'ranges', ranges, flush=True)
    parts = [None] * nthreads
    chunk = (total + nthreads - 1) // nthreads
    def worker(i):
        start = i * chunk
        end = min(total, start + chunk) - 1
        for attempt in range(6):
            try:
                req = urllib.request.Request(url, headers={'Range': f'bytes={start}-{end}', 'User-Agent': 'curl/8'})
                with urllib.request.urlopen(req, timeout=60) as r:
                    if r.status not in (200, 206):
                        raise RuntimeError(f'status {r.status}')
                    buf = bytearray()
                    while True:
                        b = r.read(65536)
                        if not b:
                            break
                        buf.extend(b)
                if len(buf) != end - start + 1:
                    raise RuntimeError(f'short {len(buf)} != {end-start+1}')
                parts[i] = bytes(buf)
                print(name, 'part', i, 'done', flush=True)
                return
            except Exception as e:
                print(name, 'part', i, 'retry', attempt, e, flush=True)
                time.sleep(2)
    ts = [threading.Thread(target=worker, args=(i,)) for i in range(nthreads)]
    for t in ts: t.start()
    for t in ts: t.join()
    if any(p is None for p in parts):
        print(name, 'FAILED', flush=True)
        return False
    with open(name, 'wb') as f:
        for p in parts:
            f.write(p)
    print(name, 'OK', os.path.getsize(name), flush=True)
    return True

jobs = [
    ('http://dus01.psv.update.playstation.net/update/psv/image/2022_0209/rel_f2c7b12fe85496ec88a0391b514d6e3b/PSVUPDAT.PUP', 'PSVUPDAT.PUP', 10),
    ('http://dus01.psp2.update.playstation.net/update/psp2/image/2019_0924/sd_8b5f60b56c3da8365b973dba570c53a5/PSP2UPDAT.PUP', 'PSP2UPDAT.PUP', 6),
    ('https://gh-proxy.com/https://github.com/Vita3K/Vita3K-Android/releases/download/v12/vita3k-android-release-12.apk', 'vita3k-android-release-12.apk', 8),
]
os.chdir(os.path.dirname(os.path.abspath(__file__)))
for url, name, n in jobs:
    if os.path.exists(name) and os.path.getsize(name) > 0:
        os.remove(name)
    ok = fetch(url, name, n)
    print('RESULT', name, ok, flush=True)
