"""校验/同步云端记忆管理 system prompt：
tools/phase6/prompts/memory_manager_system_zh.txt（权威源） -> app/src/main/assets/memory_manager_system_zh.txt（APK 资源）。

用法：python tools/phase6/sync_prompt.py [--check]
"""
import os
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SRC = os.path.join(ROOT, 'tools', 'phase6', 'prompts', 'memory_manager_system_zh.txt')
DST = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'memory_manager_system_zh.txt')


def main():
    check = '--check' in sys.argv
    a = open(SRC, encoding='utf-8').read().strip()
    b = open(DST, encoding='utf-8').read().strip() if os.path.exists(DST) else ''
    if a == b:
        print('SYNC OK: assets prompt matches tools prompt')
        return 0
    if check:
        print('MISMATCH: assets prompt differs from tools source')
        return 1
    os.makedirs(os.path.dirname(DST), exist_ok=True)
    shutil.copyfile(SRC, DST)
    print('SYNCED: copied prompt to assets')
    return 0


if __name__ == '__main__':
    sys.exit(main())
