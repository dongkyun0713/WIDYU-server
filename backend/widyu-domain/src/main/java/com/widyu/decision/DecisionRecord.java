package com.widyu.decision;

import com.widyu.global.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 판정의 입력 근거와 결과(LLD-0051 4절, LLD-0053 4절).
 *
 * <p>낙상과 심박이 같은 표를 쓴다. 심박 행만 {@code hr_*}·{@code reason}을 채우고 낙상 행은 비운다.
 * 낙상 행만 {@code fall_*}를 채운다(LLD-0221 4.2).
 * 판정 사유와 그때의 심박 값은 <b>이 행에만</b> 둔다. 어떤 로그 레벨에도, 어떤 응답 DTO에도 싣지 않는다
 * (ADR-0035 결정 2, 정책 1.5.5·1.5.11).
 */
@Entity
@Getter
@Table(
    name = "decision_record",
    uniqueConstraints = @UniqueConstraint(name = "uk_decision_record_decision_id", columnNames = "decision_id"),
    indexes = {
        @Index(name = "idx_decision_record_run_time", columnList = "run_id, decision_at_ms"),
        @Index(name = "idx_decision_record_member_time", columnList = "member_id, decision_at_ms"),
        @Index(name = "idx_decision_record_trigger_batch", columnList = "trigger_batch_id")
    }
)
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DecisionRecord extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "decision_record_id")
    private Long id;

    @Column(name = "decision_id", nullable = false, length = 40)
    private String decisionId;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    @Column(name = "run_id", length = 64)
    private String runId;

    @Column(name = "stream_ids_used", nullable = false, columnDefinition = "TEXT")
    private String streamIdsUsed;

    @Column(name = "decision_at_ms", nullable = false)
    private Long decisionAtMs;

    @Column(name = "decision_output", nullable = false, length = 32)
    private String decisionOutput;

    @Column(name = "decider_id", nullable = false, length = 64)
    private String deciderId;

    @Column(name = "decider_version", nullable = false, length = 64)
    private String deciderVersion;

    @Column(name = "input_cutoff_ms", nullable = false)
    private Long inputCutoffMs;

    @Column(name = "feature_support_end_ms", nullable = false)
    private Long featureSupportEndMs;

    @Column(name = "model_available_at_server_max_ms", nullable = false)
    private Long modelAvailableAtServerMaxMs;

    @Column(name = "window_start_ms", nullable = false)
    private Long windowStartMs;

    @Column(name = "window_end_ms", nullable = false)
    private Long windowEndMs;

    @Column(name = "alert_id", length = 40)
    private String alertId;

    @Column(name = "alert_at_ms")
    private Long alertAtMs;

    @Column(name = "severity", length = 20)
    private String severity;

    @Column(name = "trigger_path", length = 40)
    private String triggerPath;

    @Column(name = "alert_delivered", nullable = false)
    private Boolean alertDelivered;

    /** 보호자 폰 중 처음으로 알림 도착을 알려 온 서버 시각. 신호가 없으면 null(도착 미확인)이다(LLD-0181). */
    @Column(name = "alert_device_received_at_ms")
    private Long alertDeviceReceivedAtMs;

    @Column(name = "trigger_batch_id", nullable = false, length = 26)
    private String triggerBatchId;

    @Column(name = "hr_bpm")
    private Integer hrBpm;

    @Column(name = "hr_measured_at_ms")
    private Long hrMeasuredAtMs;

    @Column(name = "hr_accuracy", length = 12)
    private String hrAccuracy;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    /** 낙상 판정한 사건의 가장 센 1초 칸 시작. 기다린 시간은 {@code input_cutoff_ms - fall_peak_ms}다(LLD-0221 4.2). 심박 행은 null. */
    @Column(name = "fall_peak_ms")
    private Long fallPeakMs;

    /** 낙상 판정을 부를 때 충격 뒤 10초 가속이 저장돼 있었는지. 심박 행은 null. */
    @Column(name = "fall_post_ready")
    private Boolean fallPostReady;

    @Builder(toBuilder = true)
    private DecisionRecord(
            String decisionId, Long memberId, String runId, String streamIdsUsed, Long decisionAtMs,
            String decisionOutput, String deciderId, String deciderVersion, Long inputCutoffMs,
            Long featureSupportEndMs, Long modelAvailableAtServerMaxMs, Long windowStartMs, Long windowEndMs,
            String severity, String triggerPath, String triggerBatchId,
            Integer hrBpm, Long hrMeasuredAtMs, String hrAccuracy, String reason,
            Long fallPeakMs, Boolean fallPostReady) {
        this.decisionId = decisionId;
        this.memberId = memberId;
        this.runId = runId;
        this.streamIdsUsed = streamIdsUsed;
        this.decisionAtMs = decisionAtMs;
        this.decisionOutput = decisionOutput;
        this.deciderId = deciderId;
        this.deciderVersion = deciderVersion;
        this.inputCutoffMs = inputCutoffMs;
        this.featureSupportEndMs = featureSupportEndMs;
        this.modelAvailableAtServerMaxMs = modelAvailableAtServerMaxMs;
        this.windowStartMs = windowStartMs;
        this.windowEndMs = windowEndMs;
        this.severity = severity;
        this.triggerPath = triggerPath;
        this.alertDelivered = false;
        this.triggerBatchId = triggerBatchId;
        this.hrBpm = hrBpm;
        this.hrMeasuredAtMs = hrMeasuredAtMs;
        this.hrAccuracy = hrAccuracy;
        this.reason = reason;
        this.fallPeakMs = fallPeakMs;
        this.fallPostReady = fallPostReady;
    }

    /**
     * 보호자 알림이 실제로 나갔다는 사실을 남긴다(ADR-0035 결정 3).
     *
     * <p>보호자가 여럿이면 전송 성공도 여럿이지만 「언제 알림이 갔는가」는 첫 성공 하나다.
     * 그래서 식별자와 시각은 비어 있을 때만 채우고 도달 여부만 거듭 참으로 둔다.
     *
     * <p><b>outbox 완료 경로는 이 메서드를 쓰지 않는다.</b> 보호자별 완료 트랜잭션이 동시에 돌면
     * 읽고 나서 쓰는 사이에 서로를 덮으므로, 그쪽은 조건을 UPDATE 문에 넣은
     * {@code DecisionRecordRepository.markDeliveredIfFirst}로 간다. 이 메서드는 단일 트랜잭션 안에서
     * 도달을 적는 경우와 도메인 규칙 자체를 검증하는 자리에 남겨 둔다.
     */
    public void markDelivered(String alertId, long alertAtMs) {
        this.alertDelivered = true;
        if (this.alertId != null) {
            return;
        }
        this.alertId = alertId;
        this.alertAtMs = alertAtMs;
    }
}
