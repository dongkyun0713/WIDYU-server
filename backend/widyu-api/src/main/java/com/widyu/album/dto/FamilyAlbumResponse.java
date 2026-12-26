package com.widyu.album.dto;

import com.widyu.album.Album;
import com.widyu.album.MediaType;
import com.widyu.global.infrastructure.s3.StoredFileUrl;
import com.widyu.member.Member;

import java.time.LocalDateTime;
import java.util.List;

public record FamilyAlbumResponse(
        Long albumId,
        String content,
        @StoredFileUrl List<String> mediaUrls,
        @StoredFileUrl List<String> thumbnailUrls,
        List<MediaType> mediaTypes,
        Integer likeCount,
        Integer commentCount,
        Integer viewCount,
        LocalDateTime createdAt,
        AuthorInfo author,
        List<ViewerInfo> viewers,
        Long price,
        boolean isUnlocked
) {
    public static FamilyAlbumResponse from(Album album, List<Member> viewers, boolean isUnlocked) {
        Member member = album.getMember();

        // 잠금 전에는 원본 URL을 싣지 않고 대표 썸네일 하나만 준다(#813). 사진은 썸네일이 곧 원본이다
        List<String> urls = List.of();
        if (isUnlocked && album.getMediaUrls() != null) {
            urls = List.copyOf(album.getMediaUrls());
        }
        List<String> thumbnailUrls = album.getThumbnailUrls().stream().limit(1).toList();
        List<MediaType> mediaTypes = album.getMediaTypes().stream().limit(1).toList();
        if (isUnlocked) {
            thumbnailUrls = album.getThumbnailUrls();
            mediaTypes = album.getMediaTypes();
        }

        List<ViewerInfo> viewerInfos = viewers.stream()
                .map(ViewerInfo::from)
                .toList();

        return new FamilyAlbumResponse(
                album.getId(),
                album.getContent(),
                urls,
                thumbnailUrls,
                mediaTypes,
                album.getLikeCount(),
                album.getCommentCount(),
                album.getViewCount(),
                album.getCreatedAt(),
                AuthorInfo.from(member),
                viewerInfos,
                Album.UNLOCK_PRICE,
                isUnlocked
        );
    }

    public record AuthorInfo(
            Long memberId,
            String name,
            @StoredFileUrl String profileImage
    ) {
        public static AuthorInfo from(Member member) {
            return new AuthorInfo(
                    member.getId(),
                    member.getName(),
                    member.getProfileImage()
            );
        }
    }

    public record ViewerInfo(
            Long memberId,
            String name,
            @StoredFileUrl String profileImage
    ) {
        public static ViewerInfo from(Member member) {
            return new ViewerInfo(
                    member.getId(),
                    member.getName(),
                    member.getProfileImage()
            );
        }
    }
}
