package com.widyu.mypage.dto.response;

import com.widyu.global.infrastructure.s3.StoredFileUrl;

public record SeniorInfoResponse(
        Long memberId,
        @StoredFileUrl String profileImage,
        String name,
        Long points
) {
    public static SeniorInfoResponse of(Long memberId, String profileImage, String name, Long points) {
        return new SeniorInfoResponse(memberId, profileImage, name, points);
    }
}
