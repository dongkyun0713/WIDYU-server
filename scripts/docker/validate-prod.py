#!/usr/bin/env python3
"""Validate resolved Compose without printing credentials."""
import ipaddress
import json
import re
import subprocess
import sys


def validate(config):
    api = config["services"]["widyu-api"]
    environment = api["environment"]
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
    )
    missing = [key for key in required if not str(environment.get(key) or "").strip()]
    if missing:
        raise ValueError("Missing production settings: " + ", ".join(missing))
    if environment.get("SPRING_PROFILES_ACTIVE") != "prod":
        raise ValueError("Production profile is required")
    if environment.get("SPRING_JPA_HIBERNATE_DDL_AUTO") != "validate":
        raise ValueError("Production schema validation is required")
    for key in (
        "MYSQL_PORT", "REDIS_PORT", "JWT_ACCESS_TOKEN_EXPIRATION_TIME",
        "JWT_REFRESH_TOKEN_EXPIRATION_TIME", "JWT_TEMPORARY_TOKEN_EXPIRATION_TIME",
        "COOLSMS_VERIFICATION_CODE_LENGTH", "COOLSMS_VERIFICATION_CODE_TTL",
        "AUTH_LIMITS_SMSGLOBALDAY",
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
    result = subprocess.run(sys.argv[1:] + ["config", "--format", "json"],
                            capture_output=True, text=True)
    if result.returncode:
        sys.exit("Compose validation failed; check environment names and file paths locally.")
    try:
        validate(json.loads(result.stdout))
    except (ValueError, KeyError) as error:
        sys.exit(str(error))
