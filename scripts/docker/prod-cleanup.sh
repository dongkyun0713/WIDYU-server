#!/usr/bin/env bash
# 성공한 배포를 기록하고, 지금 배포와 직전 성공 배포를 뺀 이미지와 릴리스 폴더를 지운다(LLD-0234). 볼륨은 건드리지 않는다.
# prod-up.sh가 배포에 성공한 뒤 배포 잠금 안에서 부른다.
set -euo pipefail
: "${DOCKER_IMAGE_NAME:?Set DOCKER_IMAGE_NAME}"
: "${IMAGE_TAG:?Set IMAGE_TAG}"
release=$(cd "$(dirname "$0")/../.." && pwd -P)
releases=$(dirname "$release")
name_pattern='^[a-f0-9]{40}-[0-9]+-[0-9]+$'
if ! [[ "$(basename "$release")" =~ $name_pattern ]]; then
  echo "Not a release directory; skipping cleanup."
  exit 0
fi

# 실패한 배포는 여기까지 오지 않으므로 이 기록에는 되돌아갈 수 있는 배포만 남는다.
history="$releases/.successful"
basename "$release" >> "$history"
# 최근 것부터 커밋이 서로 다른 둘. 같은 커밋을 다시 배포해도 직전 커밋을 잃지 않는다.
keep=$(awk '{line[NR] = $0}
  END {for (i = NR; i > 0 && count < 2; i--) {sha = substr(line[i], 1, 40); if (!seen[sha]++) {print line[i]; count++}}}' "$history")
if [[ $(wc -l <<< "$keep") -lt 2 ]]; then
  echo "No previous successful release is recorded; nothing removed."
  exit 0
fi

# 컨테이너는 릴리스 폴더의 설정 파일을 직접 마운트한다. 쓰는 중인 폴더는 기록과 상관없이 남긴다.
containers=$(docker ps --all --quiet)
mounts=""
if [[ -n "$containers" ]]; then
  # shellcheck disable=SC2086
  mounts=$(docker inspect --format '{{range .Mounts}}{{println .Source}}{{end}}' $containers)
fi
for directory in "$releases"/*/; do
  directory=${directory%/}
  name=$(basename "$directory")
  [[ "$name" =~ $name_pattern ]] || continue
  if grep -qxF "$name" <<< "$keep" || grep -qF "$directory/" <<< "$mounts"; then continue; fi
  # 방금 올린 폴더는 다음 배포가 쓰려는 것일 수 있다.
  [[ -n $(find "$directory" -maxdepth 0 -mmin +60) ]] || continue
  rm -rf -- "$directory"
  echo "Removed release $name"
done

# 커밋 SHA 태그가 붙은 API 이미지만 고른다. 판정 서버 이미지는 서버가 다시 받을 수 없으므로 건드리지 않고,
# 이름 없는 이미지까지 지우는 docker image prune도 쓰지 않는다.
# 강제(-f)로 지우지 않으므로 컨테이너가 쓰는 이미지는 Docker가 거절한다.
tags=$(docker images "$DOCKER_IMAGE_NAME" --format '{{.Tag}}')
for tag in $tags; do
  [[ "$tag" =~ ^[a-f0-9]{40}$ && "$tag" != "$IMAGE_TAG" ]] || continue
  if grep -q "^$tag-" <<< "$keep"; then continue; fi
  docker rmi "$DOCKER_IMAGE_NAME:$tag" > /dev/null || echo "Could not remove image $tag" >&2
done
