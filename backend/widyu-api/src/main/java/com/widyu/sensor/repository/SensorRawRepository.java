package com.widyu.sensor.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/** 임시 보관 원문({@code sensor_batch_raw})과 묶음 객체({@code sensor_object})의 SQL(LLD-0228). */
@Repository
@RequiredArgsConstructor
public class SensorRawRepository {

    private final NamedParameterJdbcTemplate jdbc;

    /** 묶음의 원문이 든 객체와 그 안의 시작 위치. */
    public record RawLocation(String objectKey, int offset) {}

    /** 아직 어느 객체에도 배정되지 않은 임시 보관 묶음. 한 객체에는 회원, 스트림, 회차가 같은 묶음만 넣는다. */
    public record UnassignedRaw(long sensorBatchId, long memberId, String stream, String runId, int byteSize) {}

    /** 목록에는 있지만 아직 다 올리지 않은 묶음 객체. */
    public record PendingObject(long id, long memberId, String objectKey) {}

    /** 객체에 배정된 묶음 하나의 원문. 임시 보관에 없으면 {@code payload}가 null이다. */
    public record AssignedRaw(long sensorBatchId, int offset, int byteSize, String payloadSha256, byte[] payload) {}

    /** 인덱스 행과 같은 트랜잭션에서 부른다. */
    public void stage(long sensorBatchId, byte[] payload) {
        jdbc.update("INSERT INTO sensor_batch_raw (sensor_batch_id, payload) VALUES (:id, :payload)",
                Map.of("id", sensorBatchId, "payload", payload));
    }

    /** 저장된 순서로 고른다. 원문은 읽지 않는다. */
    public List<UnassignedRaw> findUnassigned(int limit) {
        return jdbc.query("SELECT b.sensor_batch_id, b.member_id, b.stream, b.run_id, b.byte_size"
                        + " FROM sensor_batch_raw r JOIN sensor_batch b ON b.sensor_batch_id = r.sensor_batch_id"
                        + " WHERE b.sensor_object_id IS NULL ORDER BY r.sensor_batch_id LIMIT :limit",
                Map.of("limit", limit),
                (rs, rowNum) -> new UnassignedRaw(
                        rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getInt(5)));
    }

    /**
     * 회원 행을 쓰기 잠금해 탈퇴 삭제(LLD-0187)와 줄 세운다. 탈퇴 삭제가 지울 객체 키를 읽은 뒤에 새 객체가 생기면 그 객체가
     * 삭제에서 빠진다.
     */
    public void lockMember(long memberId) {
        jdbc.queryForList("SELECT id FROM member WHERE id = :memberId FOR UPDATE", Map.of("memberId", memberId),
                Long.class);
    }

    public long createObject(long memberId, String objectKey, LocalDateTime now) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update("INSERT INTO sensor_object (created_at, updated_at, member_id, object_key)"
                        + " VALUES (:now, :now, :memberId, :objectKey)",
                new MapSqlParameterSource().addValue("now", now).addValue("memberId", memberId)
                        .addValue("objectKey", objectKey),
                key, new String[] {"sensor_object_id"});
        return key.getKey().longValue();
    }

    /** 묶음들을 객체에 배정하고 이어 붙일 위치를 적는다. 이미 배정됐거나 사라진 묶음은 바꾸지 않아 반환 수가 적다. */
    public int assign(long objectId, List<UnassignedRaw> batches) {
        StringBuilder offsets = new StringBuilder();
        int offset = 0;
        for (UnassignedRaw batch : batches) {
            // 둘 다 숫자라 문장에 바로 쓴다. 문장 하나로 보내 왕복을 줄인다.
            offsets.append(" WHEN ").append(batch.sensorBatchId()).append(" THEN ").append(offset);
            offset += batch.byteSize();
        }
        return jdbc.update("UPDATE sensor_batch SET sensor_object_id = :objectId,"
                        + " object_offset = CASE sensor_batch_id" + offsets + " END"
                        + " WHERE sensor_batch_id IN (:ids) AND sensor_object_id IS NULL",
                Map.of("objectId", objectId, "ids", batches.stream().map(UnassignedRaw::sensorBatchId).toList()));
    }

    public List<PendingObject> findPendingObjects() {
        return jdbc.query("SELECT sensor_object_id, member_id, object_key FROM sensor_object"
                        + " WHERE uploaded_at_ms IS NULL ORDER BY sensor_object_id",
                (rs, rowNum) -> new PendingObject(rs.getLong(1), rs.getLong(2), rs.getString(3)));
    }

    public List<AssignedRaw> findAssigned(long objectId) {
        return jdbc.query("SELECT b.sensor_batch_id, b.object_offset, b.byte_size, b.payload_sha256, r.payload"
                        + " FROM sensor_batch b LEFT JOIN sensor_batch_raw r ON r.sensor_batch_id = b.sensor_batch_id"
                        + " WHERE b.sensor_object_id = :objectId ORDER BY b.object_offset",
                Map.of("objectId", objectId),
                (rs, rowNum) -> new AssignedRaw(
                        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getBytes(5)));
    }

    /** 객체를 다 올렸다고 적는다. 그 사이 삭제 작업이 객체 행을 지웠으면 0이다. */
    public int markUploaded(long objectId, long uploadedAtMs, LocalDateTime now) {
        return jdbc.update("UPDATE sensor_object SET uploaded_at_ms = :uploadedAtMs, updated_at = :now"
                        + " WHERE sensor_object_id = :objectId",
                Map.of("uploadedAtMs", uploadedAtMs, "now", now, "objectId", objectId));
    }

    public void deleteStaged(List<Long> sensorBatchIds) {
        jdbc.update("DELETE FROM sensor_batch_raw WHERE sensor_batch_id IN (:ids)", Map.of("ids", sensorBatchIds));
    }

    public boolean objectExists(long objectId) {
        return !jdbc.queryForList("SELECT sensor_object_id FROM sensor_object WHERE sensor_object_id = :objectId",
                Map.of("objectId", objectId), Long.class).isEmpty();
    }

    public void deleteObject(long objectId) {
        jdbc.update("DELETE FROM sensor_object WHERE sensor_object_id = :objectId", Map.of("objectId", objectId));
    }

    public long countStaged() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM sensor_batch_raw", Map.of(), Long.class);
    }

    /** 가장 먼저 저장된 임시 보관 묶음의 저장 시각. 임시 보관이 비었으면 비어 있다. */
    public Optional<Long> findOldestStagedAtMs() {
        return jdbc.queryForList("SELECT b.persisted_at_ms FROM sensor_batch_raw r"
                        + " JOIN sensor_batch b ON b.sensor_batch_id = r.sensor_batch_id"
                        + " ORDER BY r.sensor_batch_id LIMIT 1", Map.of(), Long.class)
                .stream().findFirst();
    }

    /** 아직 임시 보관 중인 묶음의 원문. 없는 묶음은 결과에 없다. */
    public Map<Long, byte[]> findStagedPayloads(Collection<Long> sensorBatchIds) {
        Map<Long, byte[]> payloads = new HashMap<>();
        if (sensorBatchIds.isEmpty()) {
            return payloads;
        }
        RowCallbackHandler collect = rs -> payloads.put(rs.getLong(1), rs.getBytes(2));
        jdbc.query("SELECT sensor_batch_id, payload FROM sensor_batch_raw WHERE sensor_batch_id IN (:ids)",
                Map.of("ids", sensorBatchIds), collect);
        return payloads;
    }

    /** 묶음 객체 안의 위치. 객체에 배정되지 않은 묶음은 결과에 없다. */
    public Map<Long, RawLocation> findLocations(Collection<Long> sensorBatchIds) {
        Map<Long, RawLocation> locations = new HashMap<>();
        if (sensorBatchIds.isEmpty()) {
            return locations;
        }
        RowCallbackHandler collect =
                rs -> locations.put(rs.getLong(1), new RawLocation(rs.getString(2), rs.getInt(3)));
        jdbc.query("SELECT b.sensor_batch_id, o.object_key, b.object_offset FROM sensor_batch b"
                        + " JOIN sensor_object o ON o.sensor_object_id = b.sensor_object_id"
                        + " WHERE b.sensor_batch_id IN (:ids)",
                Map.of("ids", sensorBatchIds), collect);
        return locations;
    }
}
