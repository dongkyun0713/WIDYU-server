package com.widyu.heart.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

import com.widyu.decision.DecisionRecord;
import com.widyu.decision.repository.DecisionRecordRepository;
import com.widyu.fcm.event.heart.dto.HeartRateEmergencyEvent;
import com.widyu.heart.HeartRateEmergency;
import com.widyu.heart.HeartRateEvent;
import com.widyu.heart.HeartRateResult;
import com.widyu.heart.HeartRateStatus;
import com.widyu.heart.dto.request.HeartRateSingleRequest;
import com.widyu.heart.repository.HeartRateEmergencyRepository;
import com.widyu.heart.repository.HeartRateEventRepository;
import com.widyu.goal.addressbookmark.application.GeocodingService;
import com.widyu.heart.repository.HeartRateLatestResultWriter;
import com.widyu.location.SeniorLocation;
import com.widyu.location.realtime.repository.SeniorLocationRepository;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("HeartRatePersistenceService 단위 테스트")
class HeartRatePersistenceServiceTest {

    @Mock private HeartRateLatestResultWriter latestResultWriter;
    @Mock private HeartRateEventRepository heartRateEventRepository;
    @Mock private HeartRateEmergencyRepository heartRateEmergencyRepository;
    @Mock private MemberRepository memberRepository;
    @Mock private DecisionRecordRepository decisionRecordRepository;
    @Mock private HeartRateEmergencyNotificationService emergencyNotificationService;
    @Spy private MeterRegistry meterRegistry = new SimpleMeterRegistry();
    @Mock private SeniorLocationRepository seniorLocationRepository;
    @Mock private GeocodingService geocodingService;

    @InjectMocks
    private HeartRatePersistenceService heartRatePersistenceService;

    @Test
    @DisplayName("정상 단건 판정을 저장하면 Event만 저장하고 최신값은 저장 트랜잭션 안에서 쓰지 않는다")
    void 정상_단건_판정을_저장하면_Event만_저장하고_최신값은_쓰지_않는다() {
        // given
        Long memberId = 1L;
        LocalDateTime measuredAt = LocalDateTime.of(2026, 9, 8, 10, 0);
        HeartRateSingleRequest request = HeartRateSingleRequest.of(78, measuredAt, "서울시", "UNKNOWN");
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        given(memberRepository.findById(memberId)).willReturn(Optional.of(member));

        // when
        HeartRateResult result = heartRatePersistenceService.saveMeasurement(
                memberId,
                request,
                HeartRateStatus.NORMAL,
                false
        );

        // then
        assertThat(result.getMemberId()).isEqualTo(memberId);
        assertThat(result.getStatus()).isEqualTo(HeartRateStatus.NORMAL);
        assertThat(result.getHeartRate()).isEqualTo(78);
        assertThat(result.getMeasuredAt()).isEqualTo(measuredAt);
        // Redis 실패가 이 트랜잭션을 롤백시키지 않게 최신값은 호출자가 커밋 뒤에 쓴다(LLD-0102).
        then(latestResultWriter).shouldHaveNoInteractions();
        then(heartRateEventRepository).should().save(any(HeartRateEvent.class));
        then(heartRateEmergencyRepository).should(never()).save(any());
        then(emergencyNotificationService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("긴급 단건 판정을 저장하면 해당 심박수로 Emergency를 저장하고 사건은 열지 않는다")
    void 긴급_단건_판정을_저장하면_해당_심박수로_Emergency를_저장한다() {
        // given
        Long memberId = 1L;
        LocalDateTime measuredAt = LocalDateTime.of(2026, 9, 8, 10, 0);
        HeartRateSingleRequest request = HeartRateSingleRequest.of(180, measuredAt, "서울시", "UNKNOWN");
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        given(memberRepository.findById(memberId)).willReturn(Optional.of(member));
        ArgumentCaptor<HeartRateEmergency> emergencyCaptor = ArgumentCaptor.forClass(HeartRateEmergency.class);

        // when
        heartRatePersistenceService.saveMeasurement(
                memberId,
                request,
                HeartRateStatus.EMERGENCY,
                true
        );

        // then
        then(heartRateEmergencyRepository).should().save(emergencyCaptor.capture());
        HeartRateEmergency emergency = emergencyCaptor.getValue();
        assertThat(emergency.getHeartRate()).isEqualTo(180);
        assertThat(emergency.getMeasuredAt()).isEqualTo(measuredAt);
        assertThat(emergency.getLocation()).isEqualTo("서울시");
        // 사건은 이 트랜잭션이 커넥션을 돌려준 뒤 호출자가 연다(LLD-0160).
        then(emergencyNotificationService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("배치 위급 샘플을 저장하면 판정 행을 같은 트랜잭션에 저장하고 사건은 열지 않는다")
    void 배치_위급_샘플을_저장하면_판정_행을_같은_트랜잭션에_저장하고_사건은_열지_않는다() {
        // given
        Long memberId = 1L;
        LocalDateTime measuredAt = LocalDateTime.of(2026, 9, 8, 10, 0);
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(member, "id", memberId);
        DecisionRecord decision = alert();

        // when
        heartRatePersistenceService.saveBatchSample(
                member, 185, measuredAt, HeartRateStatus.EMERGENCY, true, "HIGH",
                "01j8zk3v9x2q4m7n8p1r5s6t7v", decision);

        // then
        // 판정 저장, 심박 이벤트, 위급이 이 @Transactional 메서드 하나 안에서 일어난다.
        // 어느 하나가 터지면 판정 행도 함께 롤백돼 「알림 없이 판정만 남는」 자료가 생기지 않는다.
        InOrder inOrder = inOrder(decisionRecordRepository, heartRateEventRepository, heartRateEmergencyRepository);
        // 재시도에 다시 쓸 수 있게 원본이 아니라 id 없는 사본을 저장한다(LLD-0239).
        inOrder.verify(decisionRecordRepository).save(argThat(saved -> saved != decision
                && saved.getDecisionId().equals(decision.getDecisionId())));
        inOrder.verify(heartRateEventRepository).save(any(HeartRateEvent.class));
        inOrder.verify(heartRateEmergencyRepository).save(any(HeartRateEmergency.class));
        then(emergencyNotificationService).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("판정 없는 배치 위급 샘플을 저장하면 판정을 저장하지 않는다")
    void 판정_없는_배치_위급_샘플을_저장하면_판정을_저장하지_않는다() {
        // given
        Long memberId = 1L;
        LocalDateTime measuredAt = LocalDateTime.of(2026, 9, 8, 10, 0);
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        ReflectionTestUtils.setField(member, "id", memberId);

        // when
        heartRatePersistenceService.saveBatchSample(
                member, 185, measuredAt, HeartRateStatus.EMERGENCY, true, "HIGH",
                "01j8zk3v9x2q4m7n8p1r5s6t7v", null);

        // then
        then(decisionRecordRepository).should(never()).save(any(DecisionRecord.class));
        then(heartRateEmergencyRepository).should().save(any(HeartRateEmergency.class));
    }

    @Test
    @DisplayName("배치 마지막 샘플로 최신값을 갱신하면 측정 시각 조건부 쓰기로 저장한다")
    void 배치_마지막_샘플로_최신값을_갱신하면_측정_시각_조건부_쓰기로_저장한다() {
        // given
        Long memberId = 1L;
        LocalDateTime measuredAt = LocalDateTime.of(2026, 9, 8, 10, 0);
        ArgumentCaptor<HeartRateResult> resultCaptor = ArgumentCaptor.forClass(HeartRateResult.class);

        // when
        heartRatePersistenceService.updateLatestResult(memberId, HeartRateStatus.NORMAL, 72, measuredAt);

        // then
        then(latestResultWriter).should().saveIfNewer(resultCaptor.capture());
        HeartRateResult saved = resultCaptor.getValue();
        assertThat(saved.getMemberId()).isEqualTo(memberId);
        assertThat(saved.getStatus()).isEqualTo(HeartRateStatus.NORMAL);
        assertThat(saved.getHeartRate()).isEqualTo(72);
        assertThat(saved.getMeasuredAt()).isEqualTo(measuredAt);
    }

    @Test
    @DisplayName("최신값 Redis 쓰기가 실패하면 예외를 내지 않고 실패 건수만 센다")
    void 최신값_Redis_쓰기가_실패하면_예외를_내지_않고_실패_건수만_센다() {
        // given
        given(latestResultWriter.saveIfNewer(any(HeartRateResult.class)))
                .willThrow(new RedisConnectionFailureException("redis down"));

        // when & then
        // 던지면 배치는 인덱스 행을 못 만들어 재전송이 반복되고, 단건은 DB 장애로 오인돼 저하 경로로 간다.
        assertThatCode(() -> heartRatePersistenceService.updateLatestResult(
                1L, HeartRateStatus.EMERGENCY, 185, LocalDateTime.of(2026, 9, 8, 10, 0)))
                .doesNotThrowAnyException();
        assertThat(meterRegistry.counter("heart.latest.write.failed").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("위급 사건을 열면 판정 식별자를 실어 사건 열기를 부른다")
    void 위급_사건을_열면_판정_식별자를_실어_사건_열기를_부른다() {
        // when
        heartRatePersistenceService.notifyEmergency(1L, alert());

        // then
        then(emergencyNotificationService).should().handleHeartRateEmergency(new HeartRateEmergencyEvent(1L, "dec-01"));
    }

    @Test
    @DisplayName("위급 사건 열기가 실패하면 예외를 내지 않는다")
    void 위급_사건_열기가_실패하면_예외를_내지_않는다() {
        // given
        willThrow(new IllegalStateException("incident down"))
                .given(emergencyNotificationService).handleHeartRateEmergency(any(HeartRateEmergencyEvent.class));

        // when & then
        // 심박은 이미 커밋됐다. 던지면 단건은 DB 장애로 오인돼 저하 경로로 가고, 배치는 재전송이 반복된다.
        assertThatCode(() -> heartRatePersistenceService.notifyEmergency(1L, null)).doesNotThrowAnyException();
        then(emergencyNotificationService).should().handleHeartRateEmergency(new HeartRateEmergencyEvent(1L, null));
    }

    private DecisionRecord alert() {
        return DecisionRecord.builder()
                .decisionId("dec-01")
                .memberId(1L)
                .streamIdsUsed("[\"01j8zk3v9x2q4m7n8p1r5s6t7v\"]")
                .decisionAtMs(1_760_000_000_400L)
                .decisionOutput("ALERT")
                .deciderId("widyu-ai-hr")
                .deciderVersion("ver7")
                .inputCutoffMs(1_760_000_000_300L)
                .featureSupportEndMs(1_760_000_000_123L)
                .modelAvailableAtServerMaxMs(1_760_000_000_300L)
                .windowStartMs(1_760_000_000_123L)
                .windowEndMs(1_760_000_000_123L)
                .severity("EMERGENCY")
                .triggerBatchId("01j8zk3v9x2q4m7n8p1r5s6t7v")
                .hrBpm(185)
                .hrMeasuredAtMs(1_760_000_000_123L)
                .hrAccuracy("HIGH")
                .reason("연속 3회 임계 초과")
                .build();
    }

    @Test
    @DisplayName("위급상황의 첫 감지이고 위급 시각 근처의 최신 위치가 있으면 주소로 바꿔 그 행에 남긴다")
    void 위급상황_첫_감지면_최신_위치를_주소로_바꿔_남긴다() {
        // given
        LocalDateTime measuredAt = LocalDateTime.of(2026, 12, 20, 10, 0);
        HeartRateEmergency emergency = givenFirstEmergency(measuredAt);
        given(seniorLocationRepository.findBySeniorId(1L))
                .willReturn(Optional.of(locationAt(measuredAt.minusMinutes(1))));
        given(geocodingService.findAddress(37.5, 127.0)).willReturn(Optional.of("서울 강남구 테헤란로 1"));

        // when
        heartRatePersistenceService.fillEmergencyAddress(1L, measuredAt);

        // then
        assertThat(emergency.getLocation()).isEqualTo("서울 강남구 테헤란로 1");
        then(heartRateEmergencyRepository).should().save(emergency);
    }

    @Test
    @DisplayName("5분 안에 앞 위급이 있으면 같은 위급상황이라 카카오를 부르지 않는다")
    void 같은_위급상황의_뒤_감지는_주소를_채우지_않는다() {
        // given
        LocalDateTime measuredAt = LocalDateTime.of(2026, 12, 20, 10, 0);
        given(heartRateEmergencyRepository.existsByMemberIdAndMeasuredAtGreaterThanEqualAndMeasuredAtLessThan(
                1L, measuredAt.minusMinutes(5), measuredAt)).willReturn(true);

        // when
        heartRatePersistenceService.fillEmergencyAddress(1L, measuredAt);

        // then
        then(geocodingService).should(never()).findAddress(anyDouble(), anyDouble());
    }

    @Test
    @DisplayName("최신 위치가 위급 시각과 5분 넘게 떨어지면 그때 위치가 아니라 주소를 비운다")
    void 위급_시각과_먼_위치는_쓰지_않는다() {
        // given
        LocalDateTime measuredAt = LocalDateTime.of(2026, 12, 20, 10, 0);
        HeartRateEmergency emergency = givenFirstEmergency(measuredAt);
        given(seniorLocationRepository.findBySeniorId(1L))
                .willReturn(Optional.of(locationAt(measuredAt.plusMinutes(5).plusSeconds(1))));

        // when
        heartRatePersistenceService.fillEmergencyAddress(1L, measuredAt);

        // then
        assertThat(emergency.getLocation()).isNull();
        then(geocodingService).should(never()).findAddress(anyDouble(), anyDouble());
    }

    @Test
    @DisplayName("카카오 호출이 실패해도 예외를 내지 않고 주소를 비운다")
    void 카카오_실패는_던지지_않는다() {
        // given
        LocalDateTime measuredAt = LocalDateTime.of(2026, 12, 20, 10, 0);
        HeartRateEmergency emergency = givenFirstEmergency(measuredAt);
        given(seniorLocationRepository.findBySeniorId(1L)).willReturn(Optional.of(locationAt(measuredAt)));
        given(geocodingService.findAddress(37.5, 127.0)).willThrow(new IllegalStateException("timeout"));

        // when & then
        assertThatCode(() -> heartRatePersistenceService.fillEmergencyAddress(1L, measuredAt))
                .doesNotThrowAnyException();
        assertThat(emergency.getLocation()).isNull();
        assertThat(meterRegistry.counter("heart.emergency.address.failed").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("위치 시각은 순서 시각이 아니라 앱이 잰 기기 시각으로 위급 시각과 비교한다")
    void 위치_시각은_기기_시각으로_비교한다() {
        // given: 기기 시계가 6분 앞서 순서 시각(min(기기, 수신))은 수신 시각이 됐다. 위급 시각도 같은 기기 시계다.
        LocalDateTime measuredAt = LocalDateTime.of(2026, 12, 20, 10, 6);
        HeartRateEmergency emergency = givenFirstEmergency(measuredAt);
        long deviceMs = measuredAt.atZone(ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli();
        long receivedMs = deviceMs - 6 * 60 * 1000;
        given(seniorLocationRepository.findBySeniorId(1L)).willReturn(Optional.of(
                SeniorLocation.of(1L, 37.5, 127.0, receivedMs, deviceMs, receivedMs)));
        given(geocodingService.findAddress(37.5, 127.0)).willReturn(Optional.of("서울 강남구 테헤란로 1"));

        // when
        heartRatePersistenceService.fillEmergencyAddress(1L, measuredAt);

        // then
        assertThat(emergency.getLocation()).isEqualTo("서울 강남구 테헤란로 1");
    }

    private HeartRateEmergency givenFirstEmergency(LocalDateTime measuredAt) {
        Member member = Member.createMember(MemberType.SENIOR, "시니어", "01012345678");
        HeartRateEmergency emergency = HeartRateEmergency.of(member, 180, measuredAt, null);
        given(heartRateEmergencyRepository.existsByMemberIdAndMeasuredAtGreaterThanEqualAndMeasuredAtLessThan(
                1L, measuredAt.minusMinutes(5), measuredAt)).willReturn(false);
        given(heartRateEmergencyRepository.findByMemberIdAndMeasuredAt(1L, measuredAt))
                .willReturn(Optional.of(emergency));
        return emergency;
    }

    private static SeniorLocation locationAt(LocalDateTime takenAt) {
        long takenAtMs = takenAt.atZone(ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli();
        return SeniorLocation.of(1L, 37.5, 127.0, takenAtMs);
    }
}
