package com.widyu.global.properties;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "cloud.aws")
public record S3Properties(
        Credentials credentials,
        Region region,
        S3 s3
) {
    public record Credentials(
            String accessKey,
            String secretKey
    ) {}
    
    public record Region(
            String statics
    ) {}
    
    public record S3(
            String bucketName,
            String baseUrl,
            /** 프로필과 앨범을 뺀 경로에 내려주는 서명 주소의 유효 시간(LLD-0194). */
            Duration privateReadUrlTtl,
            /** 버킷이 프로필과 앨범의 공개 읽기를 허용하는지. false면 서명 주소를 내려준다(LLD-0232). */
            boolean mediaPublicRead,
            /** 프로필과 앨범 서명 주소의 유효 시간(LLD-0232). */
            Duration mediaReadUrlTtl
    ) {}
}