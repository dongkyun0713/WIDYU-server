#!/usr/bin/env python3
"""운영 배포 동안만 이 러너의 IP에 22번을 연다(LLD-0233).

사용법: deploy-ssh-access.py open|close
22번 규칙은 고정돼 있고, 이 스크립트는 그 규칙이 허용하는 IP 목록(관리형 접두사 목록)만 바꾼다.
입력: PREFIX_LIST_ID, AWS CLI가 읽는 자격 증명과 AWS_REGION
"""
import ipaddress
import json
import os
import re
import subprocess
import sys
import time

CHECK_IP_URL = "https://checkip.global.api.aws/"
POLL_SECONDS = 2
MAX_POLLS = 45  # 취소된 실행의 정리 단계는 5분 안에 끝나야 한다.


def run(*command):
    result = subprocess.run(command, stdout=subprocess.PIPE, text=True)
    if result.returncode != 0:
        sys.exit(f"명령이 실패했습니다: {' '.join(command[:3])}")
    return result.stdout


def ec2(operation, prefix_list_id, *arguments):
    key = "--prefix-list-id"
    if operation == "describe-managed-prefix-lists":
        key = "--prefix-list-ids"
    return json.loads(run("aws", "ec2", operation, key, prefix_list_id, *arguments, "--output", "json"))


def settled_version(prefix_list_id, previous=None):
    """진행 중인 수정이 끝나기를 기다려 버전을 돌려준다.

    previous를 주면 버전이 그보다 커질 때까지 기다린다. 수정 직후의 조회가 수정 전 상태를 돌려줄 수 있어서다.
    """
    for _ in range(MAX_POLLS):
        found = ec2("describe-managed-prefix-lists", prefix_list_id)["PrefixLists"][0]
        if not found["State"].endswith("-in-progress"):
            if previous is None or found["Version"] > previous:
                return found["Version"]
            if found["State"].endswith("-failed"):
                sys.exit(f"IP 목록 수정이 실패했습니다: {found.get('StateMessage', found['State'])}")
        time.sleep(POLL_SECONDS)
    sys.exit("IP 목록 수정이 제한 시간 안에 끝나지 않았습니다.")


def modify(prefix_list_id, version, *change):
    ec2("modify-managed-prefix-list", prefix_list_id, "--current-version", str(version), *change)
    return settled_version(prefix_list_id, previous=version)


def clear(prefix_list_id):
    version = settled_version(prefix_list_id)
    entries = ec2("get-managed-prefix-list-entries", prefix_list_id, "--target-version", str(version))["Entries"]
    if entries:
        version = modify(prefix_list_id, version, "--remove-entries", *(f"Cidr={entry['Cidr']}" for entry in entries))
    print(f"허용 IP {len(entries)}개를 지웠습니다.")
    return version


def runner_ip():
    text = run("curl", "-4", "-fsS", "--retry", "3", "--max-time", "10", CHECK_IP_URL).strip()
    try:
        address = ipaddress.IPv4Address(text)
    except ValueError:
        sys.exit("러너의 공인 IPv4 주소를 읽지 못했습니다.")
    if not address.is_global:
        sys.exit("러너의 주소가 공인 IPv4가 아닙니다.")
    return address


def main(arguments):
    prefix_list_id = os.environ.get("PREFIX_LIST_ID", "")
    if arguments not in (["open"], ["close"]):
        sys.exit("사용법: deploy-ssh-access.py open|close")
    if not re.fullmatch(r"pl-[0-9a-f]+", prefix_list_id):
        sys.exit("PREFIX_LIST_ID가 접두사 목록 ID(pl-...)가 아닙니다.")
    version = clear(prefix_list_id)
    if arguments == ["open"]:
        modify(prefix_list_id, version, "--add-entries", f"Cidr={runner_ip()}/32,Description=github-actions-deploy")
        print("이 러너의 IP 하나에 22번을 열었습니다.")


if __name__ == "__main__":
    main(sys.argv[1:])
