import subprocess, re, sys, json

ADB = r'C:\Users\admin\AppData\Local\Android\Sdk\platform-tools\adb.exe'
SERIAL = '10AD141NKB0011G'


def sh(cmd):
    r = subprocess.run([ADB, '-s', SERIAL, 'shell', cmd], capture_output=True, timeout=30)
    return r.stdout.decode('utf-8', errors='replace')


def probe():
    out = {}
    pid = sh('pidof llama-server').strip()
    out['pid'] = pid
    if pid:
        st = sh(f'cat /proc/{pid}/status')
        for k in ('VmRSS', 'VmHWM', 'VmSize'):
            m = re.search(rf'{k}:\s+(\d+) kB', st)
            if m:
                out[k + '_mb'] = round(int(m.group(1)) / 1024, 1)
        out['cpu_time'] = sh(f'cat /proc/{pid}/stat').split()[13:15]
    temps = []
    tz = sh('ls /sys/class/thermal/ | grep thermal_zone | head -30').split()
    for z in tz[:20]:
        t = sh(f'cat /sys/class/thermal/{z}/temp').strip()
        ty = sh(f'cat /sys/class/thermal/{z}/type').strip()
        try:
            v = int(t)
            if v > 0:
                temps.append((ty, round(v / 1000.0, 1)))
        except Exception:
            pass
    # keep likely cpu/skin sensors
    out['temps'] = [x for x in temps if any(k in x[0].lower() for k in ('cpu', 'skin', 'soc', 'ap', 'gpu', 'battery', 'board'))][:12]
    return out


if __name__ == '__main__':
    print(json.dumps(probe(), ensure_ascii=False))
