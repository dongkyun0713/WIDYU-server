"""Prometheus와 Loki의 JSON 응답을 읽기 쉬운 줄로 바꾼다. prod-prom.sh와 prod-logs.sh가 부른다."""
import json
import re
import sys
from datetime import datetime, timedelta, timezone

KST = timezone(timedelta(hours=9))
JWT = re.compile(r"(?<![\w-])eyJ[\w-]+(?:\.[\w-]+)+", re.ASCII)
LONG = re.compile(r"[\w+/-]{40,}={0,2}", re.ASCII)
# /api/, /ws/가 든 소문자 경로는 길어도 남긴다. 40자 이상인 마디가 있으면 경로 안의 토큰일 수 있어 가린다.
PATH = re.compile(r"[a-z0-9-]{0,39}/(?:api|ws)(?:/[a-z0-9-]{0,39})+")


def mask(text):
    def replace(match):
        if PATH.fullmatch(match[0]):
            return match[0]
        return "[가림]"
    return LONG.sub(replace, JWT.sub("[가림]", text))


def clock(seconds):
    return datetime.fromtimestamp(float(seconds), KST).strftime("%m-%d %H:%M:%S")


def labels(metric):
    return " ".join(f"{key}={value}" for key, value in sorted(metric.items())) or "(라벨 없음)"


def lines(data, limit=None):
    kind, result = data["resultType"], data["result"]
    if not result:
        yield "결과 없음"
    elif kind == "streams":
        entries = sorted((int(at), stream["stream"].get("service", "-"), line)
                         for stream in result for at, line in stream["values"])
        for at, service, line in entries:
            yield f"{clock(at / 1e9)} {service} {line.rstrip()}"
        if len(entries) == limit:
            yield f"-- {limit}줄에서 잘랐습니다. 더 오래된 줄이 있을 수 있습니다(--limit)"
    elif kind == "vector":
        for item in result:
            yield f"{item['value'][1]}\t{labels(item['metric'])}"
    elif kind == "matrix":
        for item in result:
            yield labels(item["metric"])
            for at, value in item["values"]:
                yield f"  {clock(at)}  {value}"
    else:  # scalar, string
        yield result[1]


def main():
    body = sys.stdin.read()
    try:
        response = json.loads(body)
        data = response["data"]
    except (ValueError, KeyError, TypeError):
        # Loki는 조회문 오류를 JSON이 아닌 글로 준다.
        sys.exit("조회 실패: " + (mask(body.strip()) or "응답이 비어 있습니다"))
    limit = None
    if len(sys.argv) > 1:
        limit = int(sys.argv[1])
    for line in lines(data, limit):
        print(mask(line))


if __name__ == "__main__":
    main()
