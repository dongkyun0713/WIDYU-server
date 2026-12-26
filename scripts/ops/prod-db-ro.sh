#!/usr/bin/env bash
# 운영 DB를 조회 전용 계정으로 읽는다. 결과는 제목 줄 없이 탭으로 나뉜다.
#   prod-db-ro.sh '<SQL>'   SELECT, SHOW, EXPLAIN, DESCRIBE 한 문장만
# 쓰기를 막는 것은 DB 계정의 권한이다. 아래 검사는 실수로 보내는 것을 줄일 뿐이다.
[ -n "${BASH_VERSION:-}" ] || exec bash "$0" "$@"
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
. "$here/prod-common.sh"

[ "$#" -eq 1 ] || usage
sql="$1"
# 앞뒤 공백과 마지막 세미콜론을 뗀다.
sql="${sql#"${sql%%[![:space:]]*}"}"
sql="${sql%"${sql##*[![:space:]]}"}"
sql="${sql%;}"
word="$(printf '%s' "${sql%%[!A-Za-z]*}" | tr '[:lower:]' '[:upper:]')"
case "$word" in
  SELECT | SHOW | EXPLAIN | DESCRIBE) ;;
  *) echo "SELECT, SHOW, EXPLAIN, DESCRIBE로 시작하는 문장만 보냅니다." >&2; exit 2 ;;
esac
case "$sql" in
  *';'*) echo "한 번에 한 문장만 보냅니다. 문자열 안의 세미콜론은 CHAR(59)로 쓰세요." >&2; exit 2 ;;
esac

# --binary-mode: 표준 입력에 든 \! 와 source 같은 클라이언트 명령을 끈다. 접속 정보 파일이 출력되는 것을 막는다.
# max_execution_time은 SELECT에만 듣는다. 잠금 대기는 lock_wait_timeout이 끊는다.
# --log-driver none: 조회 결과가 서버의 컨테이너 로그 파일에 남지 않게 한다.
printf '%s;\n' "$sql" |
  prod_ssh "docker run --rm -i --network host --log-driver none -v /home/ec2-user/.widyu-db-ro.cnf:/ro.cnf:ro mysql:8.4 mysql --defaults-extra-file=/ro.cnf --default-character-set=utf8mb4 --binary-mode --init-command='SET SESSION transaction_read_only=ON, max_execution_time=30000, lock_wait_timeout=30' -N -B"
