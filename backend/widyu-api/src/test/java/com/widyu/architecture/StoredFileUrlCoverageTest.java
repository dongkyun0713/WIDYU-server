package com.widyu.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.widyu.global.infrastructure.s3.StoredFileUrl;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.RegexPatternTypeFilter;

/**
 * 프로필과 앨범 주소를 내보내는 새 필드가 {@link StoredFileUrl}을 빠뜨리면 운영에서 그 사진만 403이 된다(LLD-0232).
 * 실패하면 저장 주소를 담는 필드인지 보고, 맞으면 애너테이션을 붙이고 아니면 아래 목록에 이유와 함께 더한다.
 */
@DisplayName("저장 파일 주소의 서명 누락 검사")
class StoredFileUrlCoverageTest {

    private static final Pattern URL_FIELD =
            Pattern.compile("(?i).*(image|thumbnail|photo|video|picture|avatar|media|url)s?");

    /** 저장 주소처럼 보이지만 애너테이션을 붙이지 않는 필드. */
    private static final Set<String> NOT_ANNOTATED = Set.of(
            // 서비스가 S3ReadUrlSigner로 이미 서명한 복약 인증 사진(LLD-0194). 붙이면 두 번 서명된다.
            "GuardianHomeCardsResponse$MedicineInfo.latestProofImageUrl",
            "SeniorHomeCardsResponse$MedicineInfo.proofImageUrl",
            "GuardianGoalHomeResponse$ScheduleItem.proofImageUrl",
            "SeniorGoalHomeResponse$MedicineInfo.proofImageUrl",
            "SeniorGoalHomeResponse$ScheduleStatus.proofImageUrl",
            "MedicineScheduleDailyResponse$ScheduleItem.proofImageUrl",
            // 공공 약품 API가 준 외부 주소이고, 등록 요청이 보낸 값이 그대로 저장된다.
            "MedicineScheduleDetailResponse$MedicineItem.imageUrl",
            "MedicineSearchResponse$MedicineItem.itemImage",
            // 이미 서명 주소다.
            "AlbumUploadSessionResponse$FileUploadTarget.uploadUrl",
            "AlbumUploadSessionResponse$PartUploadUrl.uploadUrl",
            "RunExportResponse.downloadUrl",
            // 발송 대기 행과 전송기 사이의 내부 전달 값. 전송 본문(FcmMessageDto.Notification.image)에서 서명한다.
            "FcmSendDto.image");

    /** 저장 주소를 꺼내지만 JSON으로 내보내는 필드를 갖지 않는 파일. */
    private static final Set<String> REVIEWED_FILES = Set.of(
            // 푸시에 싣는다. 저장은 원래 주소로 하고 FcmMessageDto에서 서명한다.
            "AlbumNotificationListener.java", "HealthScheduleNotificationListener.java",
            "MedicineScheduleNotificationListener.java", "WalkNotificationListener.java",
            "SafeZoneNotificationListener.java", "IncidentService.java", "IncidentEscalation.java",
            "FcmSendDto.java",
            // DB 장애 중 긴급 알림 명단. Redis에 원래 주소로 두고 같은 전송기로 보낸다.
            "FamilyMembershipRepository.java",
            // 애너테이션이 붙은 응답 DTO에 넘긴다.
            "SeniorMyPageService.java", "LocationJudgeService.java", "LocationQueryService.java",
            // 객체를 지우거나 엔티티를 함께 읽는다.
            "MyPageProfileService.java", "MemberWithdrawService.java", "AlbumRepository.java");

    private static final Pattern STORED_URL_READ = Pattern.compile(
            "\\bget(ProfileImage|MediaUrls|ThumbnailUrls|Image)\\(\\)|\\.(profileImage|mediaUrls|thumbnailUrls)\\b(?!\\()");

    @Test
    @DisplayName("사진이나 영상 주소로 보이는 응답 필드는 서명 표시가 있거나 예외 목록에 있다")
    void 주소_필드는_서명_표시가_있거나_예외_목록에_있다() throws ClassNotFoundException {
        // given
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*\\.dto\\..*")));
        scanner.addExcludeFilter(new RegexPatternTypeFilter(
                Pattern.compile(".*\\.dto\\.(request|external)\\..*|.*Builder")));

        // when
        Set<String> unmarked = new TreeSet<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("com.widyu")) {
            Class<?> type = Class.forName(definition.getBeanClassName());
            for (Field field : type.getDeclaredFields()) {
                if (isUrlField(field) && !field.isAnnotationPresent(StoredFileUrl.class)) {
                    unmarked.add(type.getName().substring(type.getPackageName().length() + 1) + "." + field.getName());
                }
            }
        }

        // then
        assertThat(unmarked).containsExactlyInAnyOrderElementsOf(NOT_ANNOTATED);
    }

    @Test
    @DisplayName("저장 주소를 꺼내는 파일은 서명 표시를 쓰거나 검토한 목록에 있다")
    void 저장_주소를_꺼내는_파일은_서명_표시를_쓰거나_검토한_목록에_있다() throws IOException {
        // given
        Set<String> unreviewed = new TreeSet<>();

        // when
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (STORED_URL_READ.matcher(source).find() && !source.contains("@StoredFileUrl")) {
                    unreviewed.add(file.getFileName().toString());
                }
            }
        }

        // then
        assertThat(unreviewed).containsExactlyInAnyOrderElementsOf(REVIEWED_FILES);
    }

    private static boolean isUrlField(Field field) {
        if (Modifier.isStatic(field.getModifiers()) || !URL_FIELD.matcher(field.getName()).matches()) {
            return false;
        }
        return field.getGenericType().getTypeName().matches("java\\.lang\\.String|java\\.util\\..*<java\\.lang\\.String>");
    }
}
