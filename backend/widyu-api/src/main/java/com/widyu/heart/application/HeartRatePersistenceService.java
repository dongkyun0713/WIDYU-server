package com.widyu.heart.application;

import com.widyu.decision.DecisionRecord;
import com.widyu.decision.repository.DecisionRecordRepository;
import com.widyu.fcm.event.heart.dto.HeartRateEmergencyEvent;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.retry.RetryOnTransientLockFailure;
import com.widyu.goal.addressbookmark.application.GeocodingService;
import com.widyu.heart.HeartRateEmergency;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateResult;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.dto.request.HeartRateSingleRequest;
import io.micrometer.core.annotation.Timed;
import io.micrometer.core.instrument.MeterRegistry;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.heart.repository.HeartRateLatestResultWriter;
import com.widyu.location.SeniorLocation;
import com.widyu.location.realtime.repository.SeniorLocationRepository;
import com.widyu.member.Member;
import com.widyu.member.repository.MemberRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class HeartRatePersistenceService {

    /** 앞 위급과 이보다 더 떨어지면 새 위급상황이다. 히스토리의 위급상황 구분과 같은 값이다. */
    private static final Duration EMERGENCY_SITUATION_GAP = Duration.ofMinutes(5);
    /** 최신 위치가 위급 시각과 이보다 더 떨어지면 위급 당시 위치로 보지 않는다. */
    private static final Duration EMERGENCY_LOCATION_MAX_SKEW = Duration.ofMinutes(5);
    private static final ZoneId HEART_RATE_ZONE = ZoneId.of("Asia/Seoul");

    private final HeartRateLatestResultWriter latestResultWriter;
    private final HeartRateEventRepository heartRateEventRepository;
    private final HeartRateEmergencyRepository heartRateEmergencyRepository;
    private final MemberRepository memberRepository;
    private final DecisionRecordRepository decisionRecordRepository;
    private final HeartRateEmergencyNotificationService emergencyNotificationService;
    private final MeterRegistry meterRegistry;
    private final SeniorLocationRepository seniorLocationRepository;
    private final GeocodingService geocodingService;

    /**
     * 측정값 1건의 이벤트를 저장하고 최신값으로 쓸 결과를 돌려준다(LLD-0023). 락 충돌이면 새 트랜잭션으로 다시 시도한다(LLD-0076).
     * Redis 최신값은 여기서 쓰지 않는다. 호출자가 커밋 뒤 {@link #updateLatestResult}로 쓴다(LLD-0102).
     */
    @RetryOnTransientLockFailure
    @Transactional
    @Timed(value = "heart.persistence", extraTags = {"path", "single"})
    public HeartRateResult saveMeasurement(
            Long memberId,
            HeartRateSingleRequest request,
            HeartRateStatus status,
            boolean isEmergency
    ) {
        Member member = memberRepository.findById(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));

        heartRateEventRepository.save(
                // 단건 경로에는 정확도도 배치 원문도 없다.
                HeartRateEvent.of(member, request.heartRate(), request.measuredAt(), status, null, null));

        if (isEmergency) {
            heartRateEmergencyRepository.save(HeartRateEmergency.of(
                    member, request.heartRate(), request.measuredAt(), request.location()));
        }

        return HeartRateResult.of(memberId, status, request.heartRate(), request.measuredAt());
    }

    /**
     * 배치 샘플 1건을 저장한다(LLD-0047 5절 6단계). 저장이 판정에 앞서므로 상태가 {@code UNKNOWN}이어도
     * 그대로 저장한다. 위급 사건은 호출자가 커밋 뒤 {@link #notifyEmergency}로 연다.
     * 배치에는 주소가 없어 {@code location}은 null이다(ADR-0031 후속).
     *
     * <p>{@code decision}은 이 위급을 낳은 판정 기록이며 <b>여기서 같은 트랜잭션으로 저장한다</b>.
     * 판정 행을 먼저 따로 커밋하면 이어지는 심박 저장이 실패했을 때 심박 이벤트도 위급 알림도 없이
     * 판정만 남아, 「알림이 갔다고 적혔지만 아무것도 가지 않은」 자료가 생긴다. 판정이 없으면 null이다.
     *
     * <p>락 충돌이면 새 트랜잭션으로 다시 시도한다(LLD-0076). 알림은 커밋 뒤에 열므로 실패한 시도의 알림은 없다.
     */
    @RetryOnTransientLockFailure
    @Transactional
    @Timed(value = "heart.persistence", extraTags = {"path", "batch"})
    public void saveBatchSample(
            Member member,
            Integer heartRate,
            LocalDateTime measuredAt,
            HeartRateStatus status,
            boolean isEmergency,
            String accuracy,
            String batchId,
            DecisionRecord decision
    ) {
        if (decision != null) {
            // 롤백된 앞 시도가 decision에 id를 채워 둔다. 그대로 저장하면 Hibernate 6.6이 없는 행의 수정으로 보고
            // 예외를 던져 재시도가 실패한다. 시도마다 id 없는 사본을 저장한다(LLD-0239).
            decisionRecordRepository.save(decision.toBuilder().build());
        }

        heartRateEventRepository.save(
                HeartRateEvent.of(member, heartRate, measuredAt, status, accuracy, batchId));

        if (isEmergency) {
            heartRateEmergencyRepository.save(
                    HeartRateEmergency.of(member, heartRate, measuredAt, null));
        }
    }

    /**
     * 저장이 커밋된 위급으로 사건을 열고 보호자 최초 알림을 낸다. 단건, 배치 모두 심박 저장 트랜잭션이 끝난 뒤
     * 트랜잭션 없이 부른다(LLD-0160). 커밋 후 리스너로 열면 저장 트랜잭션의 커넥션을 돌려주기 전에 사건 트랜잭션이
     * 커넥션을 하나 더 잡아, 동시 위급이 풀을 넘으면 사건이 열리지 않고 ERROR 로그만 남았다.
     *
     * <p>{@code decision}은 이 위급을 낳은 판정 기록이다. 전송이 성공하면 그 행에 알림 도달 사실을 채운다
     * (LLD-0053 5.2). 판정 기록을 남기지 않는 단건 경로에서는 null이다.
     *
     * <p>실패는 이전 리스너처럼 호출자에게 전파하지 않는다. 심박은 이미 저장됐고, 던지면 단건은 DB 장애로 오인돼
     * 저하 경로로 가고 배치는 재전송이 반복된다.
     */
    public void notifyEmergency(Long memberId, DecisionRecord decision) {
        String decisionId = null;
        if (decision != null) {
            decisionId = decision.getDecisionId();
        }
        try {
            emergencyNotificationService.handleHeartRateEmergency(new HeartRateEmergencyEvent(memberId, decisionId));
        } catch (RuntimeException e) {
            log.error("심박 위급 사건 열기 실패, 심박 저장은 유지: memberId={}", memberId, e);
        }
    }

    /**
     * 저장이 커밋된 측정으로 최신값(Redis)을 갱신한다. 저장된 값보다 늦은 측정일 때만 덮어쓴다(LLD-0090).
     *
     * <p>단건·배치 모두 심박 저장 트랜잭션이 끝난 뒤 트랜잭션 없이 부른다. 최신값은 이력에서 다시 만들 수 있는
     * 조회용 사본이라 Redis가 실패해도 WARN과 메트릭만 남기고 예외를 내지 않는다(LLD-0102). 던지면 단건은 DB 장애로
     * 오인돼 저하 경로로 가고, 배치는 인덱스 행을 못 만들어 재전송이 반복된다. 심박 값·측정 시각은 로그에 남기지 않는다(#639).
     */
    public void updateLatestResult(
            Long memberId, HeartRateStatus status, Integer heartRate, LocalDateTime measuredAt) {
        try {
            latestResultWriter.saveIfNewer(HeartRateResult.of(memberId, status, heartRate, measuredAt));
        } catch (RuntimeException e) {
            meterRegistry.counter("heart.latest.write.failed").increment();
            log.warn("최신 심박 갱신 실패, 저장·알림은 유지: memberId={}, type={}",
                    memberId, e.getClass().getSimpleName());
        }
    }

    /**
     * 위급상황의 첫 감지이고 주소가 비어 있으면, 어르신 최신 위치를 카카오로 주소로 바꿔 그 행에 남긴다(#1287).
     *
     * <p>위치 원본은 더 저장하지 않고(ADR-0045) 최신 위치는 Redis에 5분만 남아, 히스토리를 조회할 때는 위급 당시
     * 위치를 찾을 수 없다. 그래서 위급을 저장한 직후 채운다. 히스토리는 위급상황마다 첫 감지 행만 보이므로 그 행에만
     * 채워, 카카오 호출은 위급상황마다 한 번이다. 최신 위치가 위급 시각과 5분 넘게 떨어지면(늦게 온 재전송 배치 등)
     * 그때 위치가 아니므로 비운다.
     *
     * <p>단건, 배치 모두 저장이 커밋되고 위급 알림과 최신값 갱신을 마친 뒤 트랜잭션 없이 부른다. 최신값보다 먼저 부르면
     * 카카오를 기다리는 동안 상태 조회가 이전 값을 돌려준다. 카카오를 기다리는 동안 DB 커넥션을
     * 잡지 않는다. 실패는 던지지 않는다. 심박과 알림은 이미 처리됐고 주소는 비어도 된다. 좌표는 로그에 남기지 않는다.
     */
    public void fillEmergencyAddress(Long memberId, LocalDateTime measuredAt) {
        try {
            if (heartRateEmergencyRepository.existsByMemberIdAndMeasuredAtGreaterThanEqualAndMeasuredAtLessThan(
                    memberId, measuredAt.minus(EMERGENCY_SITUATION_GAP), measuredAt)) {
                return;
            }
            HeartRateEmergency emergency =
                    heartRateEmergencyRepository.findByMemberIdAndMeasuredAt(memberId, measuredAt).orElse(null);
            if (emergency == null || emergency.getLocation() != null) {
                return;
            }
            SeniorLocation location = seniorLocationRepository.findBySeniorId(memberId).orElse(null);
            if (location == null || !takenNear(location, measuredAt)) {
                return;
            }
            geocodingService.findAddress(location.getLatitude(), location.getLongitude()).ifPresent(address -> {
                emergency.assignLocation(address);
                heartRateEmergencyRepository.save(emergency);
            });
        } catch (RuntimeException e) {
            meterRegistry.counter("heart.emergency.address.failed").increment();
            log.warn("위급 주소 채우기 실패, 주소 없이 둔다: memberId={}, type={}",
                    memberId, e.getClass().getSimpleName());
        }
    }

    private static boolean takenNear(SeniorLocation location, LocalDateTime measuredAt) {
        // 위급 시각은 워치가 잰 기기 시각이라 위치도 앱이 잰 기기 시각과 비교한다. 순서 시각(min(기기, 수신))을 쓰면
        // 기기 시계가 앞선 만큼 두 시각이 어긋난다.
        LocalDateTime takenAt = location.getUpdatedAt();
        Long takenAtMs = location.displayMeasuredAtMs();
        if (takenAtMs != null) {
            takenAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(takenAtMs), HEART_RATE_ZONE);
        }
        if (takenAt == null) {
            return false;
        }
        return Duration.between(takenAt, measuredAt).abs().compareTo(EMERGENCY_LOCATION_MAX_SKEW) <= 0;
    }
}
