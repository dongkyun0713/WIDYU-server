package com.widyu.admin.dto.response;

import com.widyu.global.infrastructure.s3.StoredFileUrl;
import com.widyu.member.Member;
import io.swagger.v3.oas.annotations.media.Schema;

/** 관리자 어르신 목록 한 줄. 센터 중계 서버로 나가므로 전화번호를 싣지 않는다(LLD-0214). */
public record AdminSeniorResponse(
        @Schema(description = "어르신 회원 ID", example = "12")
        Long memberId,
        @Schema(description = "이름", example = "김복순")
        String name,
        @Schema(description = "프로필 이미지 주소, 없으면 null")
        @StoredFileUrl String profileImage
) {
    public static AdminSeniorResponse from(Member member) {
        return new AdminSeniorResponse(member.getId(), member.getName(), member.getProfileImage());
    }
}
