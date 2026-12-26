package com.widyu.goal.home.dto.response;

import com.widyu.global.infrastructure.s3.StoredFileUrl;
import com.widyu.member.SeniorProfile;

public record FamilyMemberResponse(
        Long memberId,
        String name,
        @StoredFileUrl String profileImage
) {
    public static FamilyMemberResponse from(SeniorProfile seniorProfile) {
        return new FamilyMemberResponse(
                seniorProfile.getMember().getId(),
                seniorProfile.getMember().getName(),
                seniorProfile.getMember().getProfileImage()
        );
    }
}
