"""개발 서버에 배포된 서버 PR 중 앱 수정이 필요한 것만 팀 슬랙 채널에 알린다(#1220, #1224, #1228, #1238).

AI로 PR이 많아(많은 날 하루 20건 넘게) 모든 변경을 알리면 아무도 읽지 않는다. 그래서 「앱 대응」에
수정 필요 또는 확인 필요가 있는 PR만, 배포가 끝나면 PR별로 보내고 해당 앱 담당자를 멘션한다.
그 밖의 PR(앱 대응 없음, 서버 내부 변경)은 보내지 않는다.

메시지: 슬랙 markdown 블록으로 PR 제목 아래 「바꾼 이유」, 「서버 변경」(API 변경 상세 포함),
「앱 대응 - 위듀」, 「앱 대응 - 위듀케어」를 보낸다. 앱 대응은 수정 필요, 확인 필요인 앱만 앱 이름을 붙여 나눈다.
PR 링크와 번호, 아이콘은 쓰지 않는다.
노션 요청(#1241): PR 본문의 「노션 요청: <주소>」를 「바꾼 이유」에 링크로 붙인다(노션 페이지는 초대된 사람만 열 수 있다).
노션 담당자 멘션은 이 스크립트가 아니라 Orca 봇(widyu-slack-bot)이 이 메시지의 노션 링크를 열어 담당자를 찾고 스레드에 단다.
「바꾼 이유」, 「서버 변경」이 없는 예전 PR은 「한눈에 보기」를 서버 변경으로 쓴다.
webhook이 블록을 거절하면 같은 내용을 텍스트로 다시 보낸다.

배포 모드(DEPLOY_HEAD_SHA): 직전 성공 배포 커밋부터 이번 배포 커밋까지 머지된 PR을 찾는다(배포 취소로 한 배포에 여러 PR이 들 수 있다).
  입력: DEPLOY_HEAD_SHA, GITHUB_REPOSITORY, GITHUB_TOKEN, DEPLOY_WORKFLOW(기본 deploy-dev.yml),
        SLACK_MENTION_WIDYU, SLACK_MENTION_WIDYU_CARE(선택, 슬랙 사용자 ID U… 또는 그룹 ID S…, 쉼표 구분)
단일 PR 모드(미리보기, 테스트): PR_NUMBER, PR_TITLE, PR_AUTHOR, PR_BODY.
DRY_RUN=1이면 보내지 않고 슬랙 JSON만 출력한다. 알림 실패가 워크플로를 실패시키지 않도록 항상 0으로 끝낸다.
PR 본문은 신뢰할 수 없는 입력이다. 셸에 끼워 넣지 않는다.
"""
import json
import os
import re
import sys
import urllib.error
import urllib.request

REASON_KEYS = ("바꾼 이유",)
SERVER_KEYS = ("서버 변경",)
# 「바꾼 이유」, 「서버 변경」 절이 생기기 전 PR의 요약 절
SUMMARY_KEYS = ("한눈에 보기",)
# 「앱 대응」이 현재 템플릿이다. 예전 PR의 「앱 영향」, 「클라이언트 영향」, 「프론트」 제목도 받는다.
APP_KEYS = ("앱 대응", "앱 영향", "클라이언트 영향", "프론트")
API_KEYS = ("API 변경 상세",)
# 앱 할 일이 없다는 템플릿 문장. 이 문장으로 시작하면 앱 대응이 없다.
NO_APP_WORK = ("앱 대응 없음", "앱 변경은 필요 없습니다")
# API 변경 상세는 앱 쪽 Claude에게 그대로 붙여 넣어 구현할 수 있게 자세히 쓴다(필드 타입, 값, 앱 처리, 에러, 예시).
# 슬랙 markdown 블록 한도(메시지당 12,000자) 안에 들도록 절별로 나눈다.
SUMMARY_LIMIT = 400
SERVER_LIMIT = 1200
APP_LIMIT = 2000
API_LIMIT = 6000

HEADING = re.compile(r"^#{1,6}\s+(.*?)\s*$")
COMMENT = re.compile(r"<!--.*?-->", re.S)
DETAILS = re.compile(r"<details>.*?</details>", re.S | re.I)
LINK = re.compile(r"\[([^\]]+)\]\((https?://[^)\s]+)\)")
BOLD = re.compile(r"\*\*(.+?)\*\*")
SIGNATURE = re.compile(r"^🤖 Generated with .*$", re.M)
TABLE_SEPARATOR = re.compile(r"^\|[\s:|-]+\|$")
BULLET = re.compile(r"^(\s*)[-*]\s+")
# 슬랙 서식으로 바꾼 뒤(**① → *①)에도 맞게 별표 개수를 묻지 않는다.
API_ITEM = re.compile(r"^\**[①-⑳]")
SENTENCE_END = re.compile(r"(?<=[다요])\.(?=\s|$)")
# 「앱 대응」의 앱별 상태 표기(pr 스킬 템플릿). 위듀케어를 먼저 맞춰 위듀와 헷갈리지 않게 한다.
APP_STATUS = re.compile(r"(위듀케어|위듀)\s*:\s*(수정 필요|확인 필요|수정 불필요)")
ACTION_STATUSES = {"수정 필요", "확인 필요"}
MENTION_VARS = {"위듀": "SLACK_MENTION_WIDYU", "위듀케어": "SLACK_MENTION_WIDYU_CARE"}
# PR 본문의 「노션 요청: <주소>」(#1241). 페이지는 초대된 사람만 열 수 있어 공개 저장소에 주소를 써도 된다는 사용자 결정(2026-12-02).
# 주소 대신 32자리 페이지 ID만 써도 된다.
NOTION_REQUEST = re.compile(r"노션 요청\s*:\s*(.+)")
NOTION_ID = re.compile(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|[0-9a-fA-F]{32}")


def clean(body):
    text = DETAILS.sub("", COMMENT.sub("", body or "")).replace("\r\n", "\n")
    return SIGNATURE.sub("", text)


def section(body, keys):
    """제목에 keys 중 하나가 든 첫 절의 본문. 없으면 빈 문자열."""
    collected = None
    for line in clean(body).split("\n"):
        heading = HEADING.match(line)
        if heading and collected is not None:
            break
        if heading and any(key in heading.group(1) for key in keys):
            collected = []
            continue
        if collected is not None:
            collected.append(line)
    if collected is None:
        return ""
    return "\n".join(collected).strip()


def first_paragraph(body):
    for paragraph in clean(body).split("\n\n"):
        text = paragraph.strip()
        if text and not HEADING.match(text.split("\n")[0]):
            return text
    return ""


def action_apps(env):
    """앱 수정이 필요한 앱 목록. 상태 표기 없이 할 일만 적은 예전 형식은 두 앱 모두 확인이 필요한 것으로 본다."""
    app = section(env.get("PR_BODY", ""), APP_KEYS)
    if not app or app.startswith(NO_APP_WORK):
        return []
    statuses = APP_STATUS.findall(app)
    if not statuses:
        return ["위듀", "위듀케어"]
    return list(dict.fromkeys(name for name, status in statuses if status in ACTION_STATUSES))


def app_sections(app):
    """「앱 대응」을 앱별 (앱 이름, 상태, 할 일)로 나누고 수정 불필요인 앱은 뺀다.
    상태 줄(**위듀케어: 수정 필요**) 다음부터 다음 상태 줄 전까지가 그 앱의 할 일이다.
    상태 표기가 없는 예전 형식은 (None, None, 전체)로 돌려준다."""
    found = []
    for paragraph in app.split("\n\n"):
        first, _, rest = paragraph.partition("\n")
        match = APP_STATUS.search(first)
        if match:
            found.append([match.group(1), match.group(2), rest.strip()])
            continue
        if found:
            found[-1][2] = (found[-1][2] + "\n\n" + paragraph).strip()
            continue
        found.append([None, None, paragraph.strip()])
    return [tuple(item) for item in found if item[1] is None or item[1] in ACTION_STATUSES]


def mention_of(apps, env):
    """앱별 담당자 슬랙 ID를 멘션 문법으로 바꾼다. 변수가 없으면 빈 문자열(멘션 없이 보낸다)."""
    return slack_tags([slack_id for name in apps for slack_id in env.get(MENTION_VARS[name], "").split(",")])


def escape(text):
    return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def tables_to_lines(text):
    """슬랙은 마크다운 표를 그리지 못한다. 예전 PR의 표는 머리행과 구분행을 버리고 각 행을 한 줄로 바꾼다."""
    lines = text.split("\n")
    result = []
    for index, line in enumerate(lines):
        stripped = line.strip()
        if not stripped.startswith("|"):
            result.append(line)
            continue
        if TABLE_SEPARATOR.match(stripped):
            continue
        following = ""
        if index + 1 < len(lines):
            following = lines[index + 1].strip()
        if TABLE_SEPARATOR.match(following):
            continue
        cells = [cell.strip() for cell in stripped.strip("|").split("|") if cell.strip()]
        result.append("- " + " / ".join(cells))
    return "\n".join(result)


def bullet(match):
    if match.group(1):
        return "      ◦ "
    return "• "


def to_slack(text):
    """GitHub 마크다운을 슬랙 mrkdwn으로 바꾼다: 표 → 줄, 목록 → •, 굵게 → *, 링크 → <url|text>."""
    text = escape(tables_to_lines(text))
    text = "\n".join(BULLET.sub(bullet, line) for line in text.split("\n"))
    text = LINK.sub(lambda m: f"<{m.group(2)}|{m.group(1)}>", text)
    return BOLD.sub(r"*\1*", text)


def by_sentences(text, limit):
    """limit을 넘으면 문장 경계에서 자른다. 문장을 찾지 못하면 글자 수로 자르고 …를 붙인다."""
    if len(text) <= limit:
        return text
    ends = [match.end() for match in SENTENCE_END.finditer(text) if match.end() <= limit]
    if ends:
        return text[: ends[-1]]
    return text[: limit - 1].rstrip() + "…"


def is_item(paragraph):
    return bool(API_ITEM.match(paragraph.lstrip()))


def items_of(text):
    """문단을 API 항목으로 묶는다. ①, ② … 로 시작하는 문단부터 다음 항목 전까지가 한 항목이다.
    코드 블록(``` 예시) 안의 빈 줄에서는 나누지 않는다."""
    items = []
    for paragraph in text.split("\n\n"):
        if items and items[-1].count("```") % 2 == 1:
            items[-1] += "\n\n" + paragraph
            continue
        if items and is_item(items[-1]) and not is_item(paragraph):
            items[-1] += "\n\n" + paragraph
            continue
        items.append(paragraph)
    return items


def by_items(text, limit):
    """API 상세는 항목 단위로 담고, 넘치면 남은 API 수만 알린다. 항목 중간에서 자르지 않는다."""
    if len(text) <= limit:
        return text
    items = items_of(text)
    kept = []
    used = 0
    for index, item in enumerate(items):
        if used + len(item) > limit and kept:
            remaining = sum(1 for rest in items[index:] if is_item(rest))
            note = "_나머지 상세는 길어서 생략했습니다._"
            if remaining:
                note = f"_API {remaining}개가 더 바뀌었습니다. 길어서 생략했습니다._"
            kept.append(note)
            break
        kept.append(item)
        used += len(item) + 2
    return "\n\n".join(kept)


def notion_reference(body):
    """「노션 요청: <주소 또는 페이지 ID>」에서 링크와 페이지 ID를 읽는다. 마크다운 링크도 받는다. 없으면 None."""
    match = NOTION_REQUEST.search(clean(body))
    if not match:
        return None
    value = match.group(1).strip()
    link = LINK.search(value)
    if link:
        value = link.group(2)
    value = value.strip("<>` ").split()[0]
    ids = NOTION_ID.findall(value)
    page_id = None
    if ids:
        page_id = ids[-1].replace("-", "")
    if value.startswith("https://"):
        return {"url": value, "page_id": page_id}
    if page_id:
        return {"url": f"https://www.notion.so/{page_id}", "page_id": page_id}
    return None


def slack_tags(slack_ids):
    tags = []
    for slack_id in slack_ids:
        slack_id = slack_id.strip()
        if slack_id.startswith("S"):
            tags.append(f"<!subteam^{slack_id}>")
        elif slack_id:
            tags.append(f"<@{slack_id}>")
    return " ".join(dict.fromkeys(tags))


def sections_of(env):
    """메시지 절 (제목, 마크다운 본문) 목록: 바꾼 이유(노션 요청 링크 포함), 서버 변경(API 변경 포함), 앱 대응 - 앱 이름."""
    body = env.get("PR_BODY", "")
    sections = []
    reason = by_sentences(tables_to_lines(section(body, REASON_KEYS)), SUMMARY_LIMIT)
    notion = notion_reference(body)
    if notion:
        # 노션 담당자 멘션은 Orca 봇이 이 링크를 보고 스레드 답글로 붙인다(#1241).
        reason = (reason + "\n\n" + f"노션 요청: [노션 요청]({notion['url']})").strip()
    if reason:
        sections.append(("바꾼 이유", reason))
    server = section(body, SERVER_KEYS) or section(body, SUMMARY_KEYS) or first_paragraph(body)
    server = by_sentences(tables_to_lines(server or "PR 본문에 서버 변경 설명이 없습니다."), SERVER_LIMIT)
    api = section(body, API_KEYS)
    if api:
        server += "\n\n**API 변경**\n\n" + by_items(tables_to_lines(api), API_LIMIT)
    sections.append(("서버 변경", server))
    for name, status, todo in app_sections(section(body, APP_KEYS)):
        heading = "앱 대응"
        if name:
            heading += f" - {name}"
        if status == "확인 필요":
            heading += " (확인 필요)"
        sections.append((heading, by_items(tables_to_lines(todo), APP_LIMIT) or "할 일 설명이 없습니다."))
    return sections


def footer(env):
    return f"_작성: {env.get('PR_AUTHOR', '')} · 개발 서버 배포 완료_"


def markdown_message(env):
    """슬랙 markdown 블록에 넣을 일반 마크다운. 절마다 ## 제목을 쓴다."""
    lines = [f"**{env.get('PR_TITLE', '')}**"]
    for heading, text in sections_of(env):
        lines += [f"## {heading}", text]
    lines.append(footer(env))
    return "\n\n".join(lines)


def text_message(env, mentions):
    """markdown 블록을 못 쓸 때 보내는 슬랙 mrkdwn 텍스트. 알림 미리보기 문구로도 쓰인다."""
    header = "*서버 변경 알림*"
    if mentions:
        header += f"\n{mentions} 앱 수정이 필요합니다"
    lines = [header, f"*{escape(env.get('PR_TITLE', ''))}*"]
    for heading, text in sections_of(env):
        lines.append(f"*{heading}*\n{to_slack(text)}")
    lines.append(footer(env))
    return "\n\n".join(lines)


def build_payload(env, mentions=""):
    """text는 알림 미리보기와 대체 표시, blocks는 본문. 멘션은 markdown 블록 밖에 둔다."""
    blocks = []
    if mentions:
        blocks.append({"type": "section", "text": {"type": "mrkdwn", "text": f"{mentions} 앱 수정이 필요합니다"}})
    blocks.append({"type": "markdown", "text": markdown_message(env)})
    return {"text": text_message(env, mentions), "blocks": blocks, "unfurl_links": False, "unfurl_media": False}


def pr_env(pr):
    """GitHub REST의 PR 객체를 단일 PR 모드와 같은 키로 바꾼다."""
    return {
        "PR_NUMBER": str(pr["number"]),
        "PR_TITLE": pr.get("title") or "",
        "PR_AUTHOR": (pr.get("user") or {}).get("login", ""),
        "PR_BODY": pr.get("body") or "",
    }


def prs_in_deploy(commit_shas, prs):
    """이번 배포 범위의 커밋으로 머지된 PR을 머지 순서대로 고른다."""
    shas = set(commit_shas)
    merged = [pr for pr in prs if pr.get("merged_at") and pr.get("merge_commit_sha") in shas]
    return sorted(merged, key=lambda pr: pr["merged_at"])


def github(path, token):
    request = urllib.request.Request(f"https://api.github.com{path}", headers={
        "Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.loads(response.read())


def deployed_prs(env):
    """직전 성공 배포부터 이번 배포까지 develop에 머지된 PR. 직전 배포를 못 찾으면 이번 커밋의 PR만 본다."""
    repo, token, head = env["GITHUB_REPOSITORY"], env["GITHUB_TOKEN"], env["DEPLOY_HEAD_SHA"]
    workflow = env.get("DEPLOY_WORKFLOW", "deploy-dev.yml")
    runs = github(f"/repos/{repo}/actions/workflows/{workflow}/runs?branch=develop&event=push"
                  f"&status=success&per_page=10", token)["workflow_runs"]
    previous = next((run["head_sha"] for run in runs if run["head_sha"] != head), None)
    commit_shas = [head]
    if previous:
        compare = github(f"/repos/{repo}/compare/{previous}...{head}", token)
        commit_shas = [commit["sha"] for commit in compare.get("commits", [])] or [head]
    prs = github(f"/repos/{repo}/pulls?state=closed&base=develop&sort=updated&direction=desc&per_page=50", token)
    return prs_in_deploy(commit_shas, prs)


def post(payload, webhook):
    request = urllib.request.Request(webhook, data=json.dumps(payload).encode(), method="POST",
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as response:
        return response.status


def send(payload, webhook):
    """블록(markdown)으로 보내고, webhook이 블록을 거절하면(4xx) 같은 내용을 텍스트로 다시 보낸다."""
    try:
        print(f"Slack notification sent: HTTP {post(payload, webhook)}")
        return
    except urllib.error.HTTPError as error:
        if not (400 <= error.code < 500 and payload.get("blocks")):
            print(f"Slack notification failed: HTTP {error.code}", file=sys.stderr)
            return
        print(f"Slack rejected blocks (HTTP {error.code}), retrying as text", file=sys.stderr)
    except Exception as error:  # 알림 실패는 배포 결과와 무관하다. URL은 출력하지 않는다.
        print(f"Slack notification failed: {type(error).__name__}", file=sys.stderr)
        return
    text_only = {key: value for key, value in payload.items() if key != "blocks"}
    try:
        print(f"Slack notification sent as text: HTTP {post(text_only, webhook)}")
    except Exception as error:
        print(f"Slack notification failed: {type(error).__name__}", file=sys.stderr)


def notify(pr_values, env):
    """앱 수정이 필요한 PR이면 보낸다. 아니면 건너뛴다."""
    apps = action_apps(pr_values)
    if not apps:
        print(f"Slack notification skipped for #{pr_values.get('PR_NUMBER')}: no app work")
        return
    payload = build_payload(pr_values, mention_of(apps, env))
    if env.get("DRY_RUN") == "1":
        print(json.dumps(payload, ensure_ascii=False))
        return
    webhook = env.get("SLACK_SERVER_CHANGES_WEBHOOK_URL", "")
    if not webhook:
        print("Slack notification skipped: SLACK_SERVER_CHANGES_WEBHOOK_URL is not set")
        return
    send(payload, webhook)


def main():
    env = os.environ
    if not env.get("DEPLOY_HEAD_SHA"):
        notify(env, env)
        return
    try:
        prs = deployed_prs(env)
    except Exception as error:  # GitHub API 실패는 배포 결과와 무관하다.
        print(f"Slack notification skipped: could not list deployed PRs ({type(error).__name__})", file=sys.stderr)
        return
    print(f"Deployed PRs: {[pr['number'] for pr in prs]}")
    for pr in prs:
        notify(pr_env(pr), env)


if __name__ == "__main__":
    main()
