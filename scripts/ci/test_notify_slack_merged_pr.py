"""서버 변경 슬랙 알림 스크립트를 전송 없이(DRY_RUN) 확인한다(#1220, #1224, #1228, #1238)."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import unittest
from unittest import mock
import urllib.error

SCRIPT = Path(__file__).resolve().parent / "notify-slack-merged-pr.py"
_spec = importlib.util.spec_from_file_location("notify_slack", SCRIPT)
notify_slack = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(notify_slack)

BODY = """## 바꾼 이유
알림 목록 카테고리 칩이 탭과 맞지 않고, 사진 없는 어르신 알림 아이콘이 비었습니다.
<!-- 리뷰용 메모 -->

## 서버 변경
- 알림 목록 `category`를 저장 카테고리 대신 탭 값으로 보냅니다.
- 알림마다 아이콘 종류 `icon`을 새로 싣습니다. 기준은 [LLD-0117](https://github.com/x/y/blob/develop/docs/lld/a.md)에 있습니다.

## 앱 대응
**위듀케어: 수정 필요**
- `category`를 변경된 탭 값 기준으로 처리
- `icon` 필드에 따라 아이콘 표시

**위듀: 수정 불필요**

## API 변경 상세
**① 알림 목록 조회**
`GET /api/v1/fcm` · 응답 `content[]`

**`category`** · 값 변경
변경 전: `ALBUM_UPLOAD`
변경 후: `ALBUM`

## 변경 동작
- 이 절은 보내지 않습니다.

## 관련 문서와 이슈
- Closes #1158

<details><summary>상세</summary>숨김</details>

🤖 Generated with [Claude Code](https://claude.com/claude-code)
"""
NO_APP_WORK = "## 바꾼 이유\n알림이 쌓였습니다.\n\n## 서버 변경\n홈 진입 알림을 끕니다.\n\n## 앱 대응\n앱 대응 없음."


def run(**env):
    base = {"PATH": os.environ["PATH"], "DRY_RUN": "1", "PR_NUMBER": "1186", "PR_TITLE": "알림 목록 <카테고리> 변경",
            "PR_AUTHOR": "dongkyun0713", "PR_BODY": BODY}
    return subprocess.run(["python3", "-I", str(SCRIPT)], env={**base, **env}, capture_output=True, text=True, check=True)


def payload_of(**env):
    return json.loads(run(**env).stdout)


def markdown_of(**env):
    return payload_of(**env)["blocks"][-1]["text"]


def printed(function, *args):
    out = io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
        function(*args)
    return out.getvalue()


class SendRuleTest(unittest.TestCase):
    def test_only_prs_with_app_work_are_sent(self):
        self.assertIn("skipped for #1186: no app work", run(PR_BODY=NO_APP_WORK).stdout)
        self.assertIn("no app work", run(PR_BODY="## 서버 변경\n요약만 있습니다.").stdout)
        self.assertIn("no app work", run(PR_BODY="## 앱 대응\n**위듀: 수정 불필요**\n\n**위듀케어: 수정 불필요**").stdout)
        self.assertEqual(payload_of()["blocks"][-1]["type"], "markdown")

    def test_action_apps_follow_status_marks(self):
        apps = notify_slack.action_apps
        self.assertEqual(apps({"PR_BODY": BODY}), ["위듀케어"])
        self.assertEqual(apps({"PR_BODY": "## 앱 대응\n**위듀: 확인 필요**\n\n**위듀케어: 수정 불필요**"}), ["위듀"])
        self.assertEqual(apps({"PR_BODY": NO_APP_WORK}), [])
        self.assertEqual(apps({"PR_BODY": "## 앱 영향\n- 새 필드를 표시합니다."}), ["위듀", "위듀케어"])  # 예전 형식

    def test_deploy_sends_only_prs_with_app_work(self):
        prs = [{"number": n, "title": f"PR {n}", "user": {"login": "dev"}, "body": body}
               for n, body in ((1, BODY), (2, NO_APP_WORK))]
        out = printed(lambda: [notify_slack.notify(notify_slack.pr_env(pr), {"DRY_RUN": "1"}) for pr in prs])
        self.assertEqual(sum(1 for line in out.splitlines() if line.startswith("{")), 1)
        self.assertIn("skipped for #2: no app work", out)

    def test_missing_webhook_skips_without_failing(self):
        self.assertIn("SLACK_SERVER_CHANGES_WEBHOOK_URL is not set", run(DRY_RUN="0").stdout)


class DetailedApiTest(unittest.TestCase):
    """API 변경 상세는 앱 쪽 Claude에게 붙여 넣을 수 있게 길고 자세하다. JSON 예시가 잘리거나 쪼개지면 안 된다."""

    EXAMPLE = ("**① 알림 목록 조회**\n`GET /api/v1/fcm` · 응답 `content[]`\n\n"
               "**`icon`** · 신규 필드\n- 타입: `string`, 항상 포함(null 아님)\n- 앱 처리: 값에 맞는 내장 아이콘을 띄운다\n\n"
               "응답 예시\n```json\n{\n  \"category\": \"ALBUM\",\n\n  \"icon\": \"PROFILE\"\n}\n```")

    def test_code_example_with_blank_lines_stays_one_piece(self):
        body = f"## 서버 변경\n바꿉니다.\n\n## 앱 대응\n**위듀케어: 수정 필요**\n- 표시\n\n## API 변경 상세\n{self.EXAMPLE}"
        md = markdown_of(PR_BODY=body)
        self.assertIn("```json\n{\n  \"category\": \"ALBUM\",\n\n  \"icon\": \"PROFILE\"\n}\n```", md)
        self.assertIn("- 타입: `string`, 항상 포함(null 아님)", md)

    def test_cut_never_splits_a_code_example(self):
        items = "\n\n".join(self.EXAMPLE.replace("①", chr(0x2460 + i)) + "\n\n" + "설명 " * 300 for i in range(12))
        body = f"## 서버 변경\n바꿉니다.\n\n## 앱 대응\n**위듀: 확인 필요**\n- 확인\n\n## API 변경 상세\n{items}"
        md = markdown_of(PR_BODY=body)
        self.assertEqual(md.count("```") % 2, 0)
        self.assertIn("개가 더 바뀌었습니다. 길어서 생략했습니다.", md)
        self.assertLess(len(md), 12000)  # 슬랙 markdown 블록 한도


class MessageTest(unittest.TestCase):
    def test_sections_are_reason_server_and_app_with_app_name_in_order(self):
        md = markdown_of()
        order = [md.index(part) for part in ("**알림 목록 <카테고리> 변경**", "## 바꾼 이유", "## 서버 변경",
                                             "**API 변경**", "## 앱 대응 - 위듀케어", "_작성: dongkyun0713")]
        self.assertEqual(order, sorted(order))
        self.assertIn("## 바꾼 이유\n\n알림 목록 카테고리 칩이 탭과 맞지 않고", md)
        self.assertIn("## 서버 변경\n\n- 알림 목록 `category`를 저장 카테고리 대신 탭 값으로 보냅니다.", md)
        self.assertIn("변경 전: `ALBUM_UPLOAD`\n변경 후: `ALBUM`", md)

    def test_app_section_shows_only_apps_that_need_work_without_status_line(self):
        md = markdown_of()
        self.assertIn("## 앱 대응 - 위듀케어\n\n- `category`를 변경된 탭 값 기준으로 처리\n- `icon` 필드에 따라 아이콘 표시", md)
        self.assertNotIn("## 앱 대응 - 위듀\n", md)
        self.assertNotIn("수정 불필요", md)
        self.assertNotIn("**위듀케어: 수정 필요**", md)  # 앱 이름은 제목으로 옮겼다

    def test_both_apps_and_check_needed_get_their_own_sections(self):
        body = ("## 서버 변경\n권한을 바꿉니다.\n\n## 앱 대응\n**위듀: 확인 필요**\n- 403 토스트 확인\n\n"
                "추가 설명 문단입니다.\n\n**위듀케어: 수정 필요**\n- 버튼 숨김")
        md = markdown_of(PR_BODY=body)
        self.assertIn("## 앱 대응 - 위듀 (확인 필요)\n\n- 403 토스트 확인\n\n추가 설명 문단입니다.", md)
        self.assertIn("## 앱 대응 - 위듀케어\n\n- 버튼 숨김", md)
        self.assertNotIn("## 바꾼 이유", md)  # 절이 없으면 빼고 보낸다

    def test_legacy_pr_uses_summary_as_server_change_and_table_as_list(self):
        body = "## 한눈에 보기\n요약입니다.\n\n## 앱 영향\n| 필드 | 변경 |\n| --- | --- |\n| `icon` | 새 필드 |"
        md = markdown_of(PR_BODY=body)
        self.assertIn("## 서버 변경\n\n요약입니다.", md)
        self.assertIn("## 앱 대응\n\n- `icon` / 새 필드", md)
        self.assertNotIn("| ---", md)

    def test_no_icons_pr_link_or_hidden_sections(self):
        md = markdown_of()
        for icon in ("🛠", "🖥", "📱", "🔧", "📋"):
            self.assertNotIn(icon, md)
        for hidden in ("pull/1186", "#1186", "이 절은 보내지 않습니다", "리뷰용 메모", "Closes #1158", "숨김", "Generated with"):
            self.assertNotIn(hidden, md)
        self.assertIn("[LLD-0117](https://github.com/x/y/blob/develop/docs/lld/a.md)", md)

    def test_text_fallback_has_same_sections(self):
        text = payload_of()["text"]
        order = [text.index(part) for part in ("*서버 변경 알림*", "*알림 목록 &lt;카테고리&gt; 변경*", "*바꾼 이유*",
                                               "*서버 변경*", "*앱 대응 - 위듀케어*\n• `category`")]
        self.assertEqual(order, sorted(order))
        self.assertNotIn("수정 불필요", text)

    def test_long_api_detail_is_cut_between_apis(self):
        items = "\n\n".join(f"**{chr(0x2460 + i)} API {i}**\n`GET /api/v1/x{i}`\n\n**`f{i}`** · 신규 필드\n" + "설명 " * 300
                            for i in range(10))
        md = markdown_of(PR_BODY=f"## 서버 변경\n요약입니다.\n\n## 앱 대응\n**위듀: 확인 필요**\n\n## API 변경 상세\n{items}")
        last_kept = max(i for i in range(10) if f"**{chr(0x2460 + i)} API {i}**" in md)
        self.assertIn(f"**`f{last_kept}`** · 신규 필드", md)  # 담은 항목은 내용까지 온전하다
        self.assertIn(f"_API {9 - last_kept}개가 더 바뀌었습니다. 길어서 생략했습니다._", md)

    def test_long_reason_is_cut_at_sentence_boundary(self):
        reason = "첫 문장입니다. " + "길게 이어지는 설명입니다. " * 40
        md = markdown_of(PR_BODY=f"## 바꾼 이유\n{reason}\n\n## 서버 변경\n바꿉니다.\n\n## 앱 대응\n**위듀: 수정 필요**\n- 할 일")
        line = md.split("## 바꾼 이유\n\n")[1].split("\n")[0]
        self.assertTrue(line.startswith("첫 문장입니다.") and line.endswith("다."), line)
        self.assertLessEqual(len(line), 400)


class MentionTest(unittest.TestCase):
    def test_mentions_use_slack_user_and_group_ids_and_are_optional(self):
        env = {"SLACK_MENTION_WIDYU_CARE": "U123, S456", "SLACK_MENTION_WIDYU": "U123"}
        self.assertEqual(notify_slack.mention_of(["위듀케어", "위듀"], env), "<@U123> <!subteam^S456>")
        self.assertEqual(notify_slack.mention_of(["위듀케어"], {}), "")
        self.assertEqual(len(payload_of()["blocks"]), 1)  # 멘션 변수가 없으면 멘션 블록도 없다

    def test_mention_is_a_separate_block_outside_markdown(self):
        payload = payload_of(SLACK_MENTION_WIDYU_CARE="U999")
        self.assertEqual(payload["blocks"][0],
                         {"type": "section", "text": {"type": "mrkdwn", "text": "<@U999> 앱 수정이 필요합니다"}})
        self.assertNotIn("<@", payload["blocks"][1]["text"])


class SendTest(unittest.TestCase):
    def test_rejected_blocks_are_resent_as_text_but_server_errors_are_not(self):
        payload = {"text": "t", "blocks": [{"type": "markdown", "text": "m"}]}
        rejected = urllib.error.HTTPError("https://hooks", 400, "invalid_blocks", None, None)
        with mock.patch.object(notify_slack, "post", side_effect=[rejected, 200]) as post:
            printed(notify_slack.send, payload, "https://hooks")
        self.assertEqual(post.call_count, 2)
        self.assertEqual(post.call_args_list[1].args[0].get("blocks"), None)
        self.assertEqual(post.call_args_list[1].args[0]["text"], "t")
        down = urllib.error.HTTPError("https://hooks", 503, "unavailable", None, None)
        with mock.patch.object(notify_slack, "post", side_effect=[down]) as post:
            printed(notify_slack.send, payload, "https://hooks")
        self.assertEqual(post.call_count, 1)


PAGE_ID = "2f3a9c1e5b7d4e8fa0b1c2d3e4f5a6b7"
PAGE_URL = f"https://app.notion.com/p/{PAGE_ID}"


class NotionTest(unittest.TestCase):
    """노션 요청 링크만 붙인다. 노션 담당자 멘션은 Orca 봇이 이 링크를 보고 스레드에 단다."""

    def test_reference_reads_url_markdown_link_or_bare_id(self):
        ref = notify_slack.notion_reference
        self.assertEqual(ref(f"- 노션 요청: {PAGE_URL}"), {"url": PAGE_URL, "page_id": PAGE_ID})
        slug = "https://www.notion.so/team/req-2f3a9c1e5b7d4e8fa0b1c2d3e4f5a6b7?pvs=4"
        self.assertEqual(ref(f"노션 요청: [칩 요청]({slug})"), {"url": slug, "page_id": PAGE_ID})
        self.assertEqual(ref("노션 요청: `2f3a9c1e-5b7d-4e8f-a0b1-c2d3e4f5a6b7`"),
                         {"url": f"https://www.notion.so/{PAGE_ID}", "page_id": PAGE_ID})
        self.assertIsNone(ref("요청 없음"))
        self.assertIsNone(ref(f"<!-- 노션 요청: {PAGE_URL} -->"))  # 주석은 무시

    def test_notion_link_is_added_to_reason(self):
        body = BODY + f"\n\n## 관련 문서와 이슈\n- 노션 요청: {PAGE_URL}\n"
        md = markdown_of(PR_BODY=body)
        self.assertIn("## 바꾼 이유\n\n알림 목록 카테고리 칩이 탭과 맞지 않고, 사진 없는 어르신 알림 아이콘이 비었습니다.\n\n"
                      f"노션 요청: [노션 요청]({PAGE_URL})", md)
        text = payload_of(PR_BODY=body)["text"]
        self.assertIn(f"노션 요청: <{PAGE_URL}|노션 요청>", text)

    def test_reason_section_is_created_from_notion_link_alone(self):
        body = f"## 서버 변경\n바꿉니다.\n\n## 앱 대응\n**위듀: 수정 필요**\n- 할 일\n\n## 관련 문서와 이슈\n- 노션 요청: {PAGE_URL}"
        md = markdown_of(PR_BODY=body)
        self.assertIn(f"## 바꾼 이유\n\n노션 요청: [노션 요청]({PAGE_URL})\n\n## 서버 변경", md)

    def test_no_notion_line_without_request(self):
        self.assertNotIn("노션 요청", markdown_of())


class DeployScopeTest(unittest.TestCase):
    def pr(self, number, merge_sha, merged_at="2026-12-01T07:00:00Z"):
        return {"number": number, "merge_commit_sha": merge_sha, "merged_at": merged_at, "title": f"t{number}",
                "user": {"login": "dev"}, "body": "b"}

    def test_only_prs_merged_by_deployed_commits_in_merge_order(self):
        prs = [self.pr(3, "c3", "2026-12-01T07:30:00Z"), self.pr(2, "c2", "2026-12-01T07:10:00Z"),
               self.pr(1, "old", "2026-11-30T00:00:00Z"), {**self.pr(4, "c4"), "merged_at": None}]
        picked = notify_slack.prs_in_deploy(["c2", "x", "c3", "c4"], prs)
        self.assertEqual([pr["number"] for pr in picked], [2, 3])  # 이전 배포분(1), 머지 안 한 PR(4)은 빠진다

    def test_rest_pr_maps_to_single_pr_fields(self):
        values = notify_slack.pr_env(self.pr(7, "c7"))
        self.assertEqual((values["PR_NUMBER"], values["PR_AUTHOR"], values["PR_TITLE"]), ("7", "dev", "t7"))


if __name__ == "__main__":
    unittest.main()
