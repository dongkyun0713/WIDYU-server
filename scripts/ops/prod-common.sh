# prod-*.sh가 함께 쓰는 함수. 직접 실행하지 않는다.

# 접속 명령은 WIDYU_PROD_SSH로 바꾼다. 공백으로 나눠 읽으므로 공백이 든 경로는 쓸 수 없다.
# 조회문은 원격 명령줄에 넣지 않고 표준 입력으로 넘긴다. 그래야 따옴표와 $가 원격 셸에서 바뀌지 않는다.
prod_ssh() (
  set -f
  if [ -n "${WIDYU_PROD_SSH:-}" ]; then
    $WIDYU_PROD_SSH "$@"
  else
    ssh -F "$HOME/widyu-prod-env/ssh_config" widyu-prod "$@"
  fi
)

# 앞에 붙은 주석 블록을 사용법으로 보여 준다.
usage() {
  sed -n '2,/^[^#]/s/^# \{0,1\}//p' "$0" >&2
  exit 2
}

# 5m, 1h, 7d 같은 기간을 초로 바꾼다. 형식이 틀리면 실패한다.
to_seconds() {
  local number="${1%?}" unit
  case "$number" in '' | 0* | *[!0-9]* | ???????*) return 1 ;; esac
  case "$1" in
    *s) unit=1 ;;
    *m) unit=60 ;;
    *h) unit=3600 ;;
    *d) unit=86400 ;;
    *) return 1 ;;
  esac
  echo $((number * unit))
}
