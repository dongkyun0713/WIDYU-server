#!/usr/bin/env python3
"""Validate resolved Compose without printing credentials."""
import ipaddress
import json
import re
import subprocess
import sys

# 값이 없으면 application*.yml 기본값을 쓰는 조정값(LLD-0227 12절)
TUNING = ("DB_POOL_MAX_SIZE", "WS_HEART_THREADS", "WS_LOCATION_THREADS", "WS_SENSOR_THREADS",
          "WS_OUTBOUND_THREADS")
JWT_SECRETS = ("JWT_ACCESS_TOKEN_SECRET", "JWT_REFRESH_TOKEN_SECRET", "JWT_TEMPORARY_TOKEN_SECRET")


def validate_formats(environment):
    """앱이 기동 중에 거절하는 형식과, 단위를 잘못 넣은 만료 시간을 막는다. 오류 문구에 값을 넣지 않는다."""
    # Java 기본 Base64 디코더가 32바이트로 푸는 모양은 본문 43자와 생략할 수 있는 = 하나뿐이다.
    # Python 디코더는 = 개수를 버전마다 다르게 판정하므로 쓰지 않는다.
    if not re.fullmatch(r"[A-Za-z0-9+/]{43}=?", environment["WIDYU_ENCRYPTION_AES_KEY"]):
        raise ValueError("WIDYU_ENCRYPTION_AES_KEY must be Base64 of exactly 32 bytes")
    for key in JWT_SECRETS:
        if len(environment[key].encode()) < 32:
            raise ValueError(f"{key} must be at least 32 bytes")
    if len({environment[key] for key in JWT_SECRETS}) != len(JWT_SECRETS):
        raise ValueError("JWT secrets must differ from each other: " + ", ".join(JWT_SECRETS))
    if int(environment["COOLSMS_VERIFICATION_CODE_LENGTH"]) != 6:
        raise ValueError("COOLSMS_VERIFICATION_CODE_LENGTH must be 6")
    # 액세스와 리프레시는 초, 임시 토큰만 밀리초로 읽는다(JwtProperties). #841에서 단위를 맞추면 함께 고친다.
    if int(environment["JWT_ACCESS_TOKEN_EXPIRATION_TIME"]) > 86400:
        raise ValueError("JWT_ACCESS_TOKEN_EXPIRATION_TIME is in seconds and must not exceed 1 day")
    if int(environment["JWT_REFRESH_TOKEN_EXPIRATION_TIME"]) > 365 * 86400:
        raise ValueError("JWT_REFRESH_TOKEN_EXPIRATION_TIME is in seconds and must not exceed 1 year")
    if int(environment["JWT_TEMPORARY_TOKEN_EXPIRATION_TIME"]) < 60000:
        raise ValueError("JWT_TEMPORARY_TOKEN_EXPIRATION_TIME is in milliseconds and must be at least 1 minute")


def validate(config):
    api = config["services"]["widyu-api"]
    # config 출력은 컨테이너에 넘길 $ 하나를 $$로 적는다. 되돌려야 비밀값의 실제 길이를 잰다.
    environment = {key: value.replace("$$", "$") if isinstance(value, str) else value
                   for key, value in api["environment"].items()}
    required = (
        "MYSQL_HOST", "MYSQL_PORT", "MYSQL_USERNAME", "MYSQL_PASSWORD", "DB_NAME",
        "REDIS_PASSWORD", "JWT_ACCESS_TOKEN_SECRET", "JWT_REFRESH_TOKEN_SECRET",
        "JWT_TEMPORARY_TOKEN_SECRET", "JWT_ACCESS_TOKEN_EXPIRATION_TIME",
        "JWT_REFRESH_TOKEN_EXPIRATION_TIME", "JWT_TEMPORARY_TOKEN_EXPIRATION_TIME",
        "ADMIN_EMAIL", "ADMIN_PASSWORD", "PAYMENT_SECRET_KEY", "AWS_ACCESS_KEY",
        "AWS_SECRET_KEY", "AWS_REGION", "S3_BUCKET_NAME", "S3_BASE_URL",
        "COOLSMS_API_KEY", "COOLSMS_API_SECRET", "COOLSMS_PHONE",
        "COOLSMS_VERIFICATION_CODE_LENGTH", "COOLSMS_VERIFICATION_CODE_TTL",
        "FFMPEG_PATH", "FFPROBE_PATH", "MEDICINE_API_SERVICE_KEY",
        "JUSO_CONFM_KEY", "KAKAO_GEOCODING_API_KEY",
        "AUTH_PROXY_TRUSTEDCIDRS", "AUTH_LIMITS_SMSGLOBALDAY",
        "WIDYU_ENCRYPTION_AES_KEY",
        # 코드가 읽는 소셜 로그인 값만 요구한다. 읽지 않는 값은 LLD-0227 12절에 있다.
        "OAUTH_KAKAO_APP_ID", "OAUTH_KAKAO_ADMIN_KEY", "OAUTH_NAVER_CLIENT_ID",
        "OAUTH_NAVER_CLIENT_SECRET", "OAUTH_APPLE_IOS_CLIENT_ID", "OAUTH_APPLE_ANDROID_CLIENT_ID",
        "OAUTH_APPLE_TEAM_ID", "OAUTH_APPLE_KEY_ID", "OAUTH_APPLE_PRIVATE_KEY",
        "OAUTH_APPLE_REDIRECT_URI", "OAUTH_ANDROID_PACKAGE", "OAUTH_ANDROID_SCHEME_APPLE",
    )
    missing = [key for key in required if not str(environment.get(key) or "").strip()]
    if missing:
        raise ValueError("Missing production settings: " + ", ".join(missing))
    if environment.get("SPRING_PROFILES_ACTIVE") != "prod":
        raise ValueError("Production profile is required")
    if environment.get("SPRING_JPA_HIBERNATE_DDL_AUTO") != "validate":
        raise ValueError("Production schema validation is required")
    if environment.get("S3_MEDIA_PUBLIC_READ") != "false":
        raise ValueError("S3_MEDIA_PUBLIC_READ must be false because the production bucket is private")
    for key in (
        "MYSQL_PORT", "REDIS_PORT", "JWT_ACCESS_TOKEN_EXPIRATION_TIME",
        "JWT_REFRESH_TOKEN_EXPIRATION_TIME", "JWT_TEMPORARY_TOKEN_EXPIRATION_TIME",
        "COOLSMS_VERIFICATION_CODE_LENGTH", "COOLSMS_VERIFICATION_CODE_TTL",
        "AUTH_LIMITS_SMSGLOBALDAY", "OAUTH_KAKAO_APP_ID",
        *(key for key in TUNING if environment.get(key) is not None),
    ):
        raw_value = str(environment.get(key) or "")
        if not re.fullmatch(r"[0-9]+", raw_value):
            raise ValueError(f"{key} must be a positive integer")
        value = int(raw_value)
        if value <= 0:
            raise ValueError(f"{key} must be a positive integer")
        if value > 2147483647:
            raise ValueError(f"{key} exceeds the supported integer range")
        if key.endswith("PORT") and value > 65535:
            raise ValueError(f"{key} must be between 1 and 65535")
    validate_formats(environment)
    # Runtime permits an empty trust list and blocks SMS without a budget.
    # Production deployment requires both inputs to be explicitly configured.
    for cidr in str(environment["AUTH_PROXY_TRUSTEDCIDRS"]).split(","):
        parts = cidr.strip().split("/")
        try:
            if len(parts) != 2 or not re.fullmatch(r"[0-9]{1,3}", parts[1]) or "%" in parts[0]:
                raise ValueError("Invalid CIDR")
            ipaddress.ip_address(parts[0])
            ipaddress.ip_network(cidr.strip(), strict=False)
        except ValueError:
            raise ValueError("AUTH_PROXY_TRUSTEDCIDRS must contain valid IPv4/IPv6 CIDRs") from None
    # 비어 있으면 Compose가 임의의 호스트 포트를 연다. 배포 확인과 인증서 갱신이 80과 443을 쓴다.
    published = {port["target"]: str(port.get("published") or "") for port in config["services"]["nginx"]["ports"]}
    for key, target in (("NGINX_HTTP_PORT", 80), ("NGINX_HTTPS_PORT", 443)):
        if published.get(target) != str(target):
            raise ValueError(f"{key} must be {target}")
    if str(environment.get("AI_STAGE0_URL") or "").strip() and "widyu-stage0" not in config["services"]:
        raise ValueError("AI_STAGE0_URL requires STAGE0_IMAGE; without it the API keeps sending to a missing server")
    firebase = config.get("secrets", {}).get("firebase-service-account", {})
    if not str(firebase.get("file") or "").strip():
        raise ValueError("FIREBASE_CREDENTIALS_FILE is required")
    password = config["services"]["grafana"]["environment"].get("GF_SECURITY_ADMIN_PASSWORD", "")
    if not password.strip() or password.strip() == "admin":
        raise ValueError("GRAFANA_ADMIN_PASSWORD must be nonempty and not the default")
    # 주소가 틀리면 알림이 오류 없이 사라진다. 값은 비밀이라 출력하지 않는다(LLD-0234).
    webhook = config["services"]["grafana"]["environment"].get("DISCORD_WEBHOOK_URL") or ""
    if not re.fullmatch(r"https://(?:discord|discordapp)\.com/api/webhooks/[0-9]+/[A-Za-z0-9_-]+", webhook):
        raise ValueError("DISCORD_WEBHOOK_URL must be a Discord webhook URL")


if __name__ == "__main__":
    # STAGE0_IMAGE가 없으면 stage0 profile을 켠 설정은 통째로 거절되므로 profile 없이 다시 읽는다.
    for profile in (["--profile", "stage0"], []):
        result = subprocess.run(sys.argv[1:] + profile + ["config", "--format", "json"],
                                capture_output=True, text=True)
        if result.returncode == 0:
            break
    if result.returncode:
        sys.exit("Compose validation failed; check environment names and file paths locally.")
    try:
        validate(json.loads(result.stdout))
    except (ValueError, KeyError) as error:
        sys.exit(str(error))
