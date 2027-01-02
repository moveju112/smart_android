#!/usr/bin/env python3
"""커밋에 실제 비밀번호·기기 주소·서명 키가 들어가는 것을 막는다.

스테이징된 파일 전체와 커밋 메시지를 검사하고, 걸리면 위치와 종류만 알린다. 값은 출력하지 않는다.
이 저장소는 공개라 한 번 푸시한 값은 되돌릴 수 없다.

이 컴퓨터의 실제 비밀값은 `.git/secret-values`에 한 줄에 하나씩 적는다.
.git 안이라 커밋될 수 없다.

새로 clone하면 `git config core.hooksPath .githooks`를 한 번 실행해야 동작한다.
"""
import re
import subprocess
import sys
from pathlib import Path, PurePosixPath

# 테스트에 써도 되는 가짜 값. 새 가짜 값이 필요하면 여기에 더한다.
FAKE_MACS = {'AA:BB:CC:DD:EE:FF'}
FAKE_VALUES = {'', 'home', 'home-server', 'hunter2', 'secret', 'secret-pw', 'test-password'}

PRIVATE_NAMES = {'local.properties', 'macros.json'}
PRIVATE_SUFFIXES = {'.jks', '.keystore', '.bks', '.p12', '.pfx', '.pem', '.key', '.pk8'}

MAC = re.compile(r'(?<![0-9A-Za-z:-])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Za-z:-])')
# 코드의 extraValue 대입과 MacroDroid JSON의 m_extra1Value 항목
EXTRA = re.compile(r'(?:\bextraValue|\bm_extra\d+Value\\?")\s*[=:]\s*\\?"([^"\\]*)')
# 이름이 비밀번호인 변수에 문자열을 바로 적은 것
PASSWORD = re.compile(r'(?i)(?:password|passwd|비밀번호)"?\s*[=:]\s*["\']([^"\'$]+)["\']')
PRIVATE_KEY = re.compile(r'-----BEGIN [A-Z ]*PRIVATE KEY-----')


def git(*args):
    return subprocess.run(['git', *args], check=True, capture_output=True).stdout


def knownSecrets(root):
    values = set()
    properties = root / 'local.properties'
    if properties.is_file():
        for line in properties.read_text(encoding='utf-8').splitlines():
            key, separator, value = line.partition('=')
            if separator and 'password' in key.lower():
                values.add(value.strip())
    gitDir = Path(git('rev-parse', '--absolute-git-dir').decode().strip())
    listed = gitDir / 'secret-values'
    if listed.is_file():
        values.update(line.strip() for line in listed.read_text(encoding='utf-8').splitlines())
    values.discard('')
    return [re.compile(rf'(?<!\w){re.escape(value)}(?!\w)') for value in values]


def problems(path, text, secrets):
    name = PurePosixPath(path)
    if name.name.lower() in PRIVATE_NAMES or name.suffix.lower() in PRIVATE_SUFFIXES:
        yield path, '커밋하면 안 되는 파일'
    for number, line in enumerate(text.splitlines(), 1):
        where = f'{path}:{number}'
        if any(secret.search(line) for secret in secrets):
            yield where, '이 컴퓨터의 실제 비밀값'
        if any(mac.upper().replace('-', ':') not in FAKE_MACS for mac in MAC.findall(line)):
            yield where, '실제일 수 있는 기기 주소'
        if any(value not in FAKE_VALUES for value in EXTRA.findall(line)):
            yield where, '허용 목록에 없는 추가값'
        if any(value not in FAKE_VALUES for value in PASSWORD.findall(line)):
            yield where, '허용 목록에 없는 비밀번호'
        if PRIVATE_KEY.search(line):
            yield where, '개인키'


def main():
    root = Path(git('rev-parse', '--show-toplevel').decode().strip())
    secrets = knownSecrets(root)
    if len(sys.argv) > 1:
        # commit-msg 훅: 인자로 받은 커밋 메시지 파일만 검사한다.
        message = Path(sys.argv[1]).read_text(encoding='utf-8', errors='replace')
        return report(list(problems('커밋 메시지', message, secrets)))
    staged = git('diff', '--cached', '--name-only', '--no-renames', '--diff-filter=ACMT', '-z')
    found = []
    for path in filter(None, staged.decode('utf-8', 'surrogateescape').split('\0')):
        text = git('cat-file', 'blob', f':{path}').decode('utf-8', 'replace')
        found.extend(problems(path, text, secrets))
    return report(found)


def report(found):
    if not found:
        return 0
    print('커밋을 막았다 — 공개 저장소에 올리면 안 되는 값이 있다.', file=sys.stderr)
    for where, reason in found:
        print(f'  {where}: {reason}', file=sys.stderr)
    print('가짜 값으로 바꾼다. 새 가짜 값이면 .githooks/check_secrets.py의 허용 목록에 더한다.',
          file=sys.stderr)
    return 1


if __name__ == '__main__':
    sys.exit(main())
