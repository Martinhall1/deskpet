import json, os, sys, time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target
import phase5_tests as p5

adb, serial = require_target('vivo', None)
p5.ensure_app(adb, serial)
wait = float(os.environ.get('WAIT', '10'))
for i, cmd in enumerate(sys.argv[1:]):
    if i > 0 and cmd.startswith('@sleep='):
        time.sleep(float(cmd.split('=')[1]))
        continue
    r = p5.debug_cmd(adb, serial, cmd, wait=wait)
    print('CMD', cmd)
    print(json.dumps(r, ensure_ascii=False)[:2500])
    print()
