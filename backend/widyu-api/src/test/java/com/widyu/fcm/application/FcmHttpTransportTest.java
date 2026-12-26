package com.widyu.fcm.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.widyu.fcm.NotificationType;
import com.widyu.fcm.dto.FcmSendDto;
import com.widyu.global.config.StoredFileUrlJacksonConfig;
import com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import static org.assertj.core.api.Assertions.*;

class FcmHttpTransportTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("목록 알림을 전송하면 만료 시각 유무와 관계없이 목록 ID를 FCM data에 넣는다")
    void 목록_알림을_전송하면_목록_ID를_FCM_data에_넣는다(boolean hasExpiration) throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("새 게시물").content("새 소식이 있어요.")
                .notificationType(NotificationType.ALBUM_CREATED)
                .data(Map.of("eventId", "album-91", "notificationId", "outdated-id",
                        "deepLink", "/album/post?postId=91"))
                .build();
        Instant expiresAt = null;
        if (hasExpiration) {
            expiresAt = Instant.now().plusSeconds(300);
        }
        FcmDelivery delivery = new FcmDelivery(4072L, 1, "loopback-token", message, expiresAt, 8111L);
        try {
            // when
            assertThat(transport.send(delivery, () -> true).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/data/notificationId").isTextual()).isTrue();
            assertThat(body.at("/message/data/notificationId").asText()).isEqualTo("8111");
            assertThat(body.at("/message/data/notificationType").asText()).isEqualTo("ALBUM_CREATED");
            assertThat(body.at("/message/data/type").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/eventId").asText()).isEqualTo("album-91");
            assertThat(body.at("/message/data/deepLink").asText()).isEqualTo("/album/post?postId=91");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("프로필과 앨범을 비공개로 두면 저장한 원래 주소를 전송 직전에 서명 주소로 바꾼다")
    void 비공개_버킷이면_푸시_이미지를_서명_주소로_보낸다() throws Exception {
        // given
        String storedUrl = S3ReadUrlSignerFixture.BASE_URL + "/profile/a.jpg";
        ObjectMapper mapper = new ObjectMapper().registerModule(
                new StoredFileUrlJacksonConfig().storedFileUrlModule(S3ReadUrlSignerFixture.privateMediaSigner()));
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("새 게시물").image(storedUrl)
                .notificationType(NotificationType.ALBUM_CREATED).build();
        try {
            // when
            assertThat(transport.send("loopback-token", message).success()).isTrue();

            // then
            assertThat(bodies.getFirst().at("/message/notification/image").asText())
                    .startsWith(storedUrl + "?").contains("X-Amz-Expires=172800").contains("X-Amz-Signature=");
            assertThat(message.image()).isEqualTo(storedUrl);
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(value = NotificationType.class, names = {"SAFE_ZONE_EXITED", "SAFE_ZONE_ENTERED"})
    @DisplayName("안심구역 소식을 전송하면 기본 채널과 Android 보통 우선순위를 사용한다")
    void 안심구역_소식을_전송하면_기본_채널을_사용한다(NotificationType type) throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("안심구역 소식")
                .notificationType(type).seniorId(17L).eventId("zone-event-1").build();
        try {
            // when
            assertThat(transport.send("loopback-token", message).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/data/notificationType").asText()).isEqualTo(type.name());
            assertThat(body.at("/message/data/type").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/priority").isMissingNode()).isTrue();
            assertThat(body.at("/message/android/priority").asText()).isEqualTo("NORMAL");
            assertThat(body.at("/message/android/notification/channel_id").asText())
                    .isEqualTo("widyu_default_channel");
            assertThat(body.at("/message/apns/payload/aps/interruption-level").asText())
                    .isEqualTo("active");
            assertThat(body.at("/message/apns/headers/apns-priority").asText()).isEqualTo("10");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("본인확인 푸시를 전송하면 안전 채널과 시간 민감 표시를 포함한다")
    void 본인확인_푸시를_전송하면_안전_표시를_포함한다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("안전 확인").content("괜찮으세요?")
                .notificationType(NotificationType.SAFETY_SELF_CHECK)
                .data(Map.of("eventId", "inc-20261001-1"))
                .build();
        try {
            // when
            assertThat(transport.send("loopback-token", message).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/data/notificationType").asText()).isEqualTo("SAFETY_SELF_CHECK");
            assertThat(body.at("/message/data/type").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/priority").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/deepLink").asText()).isEmpty();
            assertThat(body.at("/message/data/notificationId").isMissingNode()).isTrue();
            assertThat(body.at("/message/android/priority").asText()).isEqualTo("HIGH");
            assertThat(body.at("/message/android/notification/channel_id").asText()).isEqualTo("widyu_safety_channel");
            assertThat(body.at("/message/apns/payload/aps/interruption-level").asText())
                    .isEqualTo("time-sensitive");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("안전 타입을 전송하면 Android 채널과 APNs 긴급 표시, 폰 도착 신호용 전송 건 ID를 포함한다")
    void 안전_타입을_전송하면_긴급_표시를_포함한다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("안전 알림").content("위치를 확인해주세요.")
                .notificationType(NotificationType.HEART_RATE_EMERGENCY)
                .data(Map.of("eventId", "event-1", "deepLink", "/location?seniorId=17",
                        "seniorId", "17")).build();
        FcmDelivery delivery = new FcmDelivery(4072L, 1, "loopback-token", message,
                Instant.now().plusSeconds(300), 8111L);
        try {
            // when
            assertThat(transport.send(delivery, () -> true).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/data/eventId").asText()).isEqualTo("event-1");
            assertThat(body.at("/message/data/notificationType").asText()).isEqualTo("HEART_RATE_EMERGENCY");
            assertThat(body.at("/message/data/type").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/priority").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/notificationId").asText()).isEqualTo("8111");
            assertThat(body.at("/message/data/deliveryId").asText()).isEqualTo("4072");
            assertThat(body.at("/message/apns/payload/aps/mutable-content").asInt()).isEqualTo(1);
            assertThat(body.at("/message/data/deepLink").asText()).isEqualTo("/location?seniorId=17");
            assertThat(body.at("/message/data/foregroundPresentation").isMissingNode()).isTrue();
            assertThat(body.at("/message/android/priority").asText()).isEqualTo("HIGH");
            assertThat(body.at("/message/android/notification/channel_id").asText()).isEqualTo("widyu_safety_channel");
            assertThat(body.at("/message/apns/headers/apns-priority").asText()).isEqualTo("10");
            assertThat(body.at("/message/apns/payload/aps/interruption-level").asText())
                    .isEqualTo("time-sensitive");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("일반 타입을 전송하면 일반 채널과 추가 data를 포함한다")
    void 일반_타입을_전송하면_일반_채널과_추가_data를_포함한다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("복약 일정 등록").content("내일부터 적용돼요.")
                .notificationType(NotificationType.MEDICATION_SCHEDULE_CREATED)
                .data(Map.of("eventId", "event-2", "type", "stale-type",
                        "revision", "42", "deliveryId", "stale-delivery",
                        "effectiveFromDate", "2026-10-02", "actorDisplayName", "보호자",
                        "deepLink", "/goal"))
                .build();
        FcmDelivery delivery = new FcmDelivery(4073L, 1, "loopback-token", message,
                Instant.now().plusSeconds(300));
        try {
            // when
            assertThat(transport.send(delivery, () -> true).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/data/notificationType").asText()).isEqualTo("MEDICATION_SCHEDULE_CREATED");
            assertThat(body.at("/message/data/type").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/priority").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/revision").asText()).isEqualTo("42");
            assertThat(body.at("/message/data/effectiveFromDate").asText()).isEqualTo("2026-10-02");
            assertThat(body.at("/message/data/actorDisplayName").asText()).isEqualTo("보호자");
            assertThat(body.at("/message/data/deliveryId").isMissingNode()).isTrue();
            assertThat(body.at("/message/apns/payload/aps/mutable-content").isMissingNode()).isTrue();
            assertThat(body.at("/message/android/priority").asText()).isEqualTo("NORMAL");
            assertThat(body.at("/message/android/notification/channel_id").asText()).isEqualTo("widyu_default_channel");
            assertThat(body.at("/message/apns/payload/aps/interruption-level").asText()).isEqualTo("active");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(value = NotificationType.class, names = {"WALK_DATA_SYNC", "MEDICATION_SCHEDULE_SYNC"})
    @DisplayName("무음 동기화를 전송하면 표시 설정 없이 Android HIGH와 APNs background 규격만 보낸다")
    void 무음_동기화를_전송하면_표시_설정_없이_보낸다(NotificationType type) throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().notificationType(type)
                .data(Map.of("eventId", "sync-event-1", "revision", "43")).build();
        try {
            // when
            assertThat(transport.send("loopback-token", message).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/notification").isMissingNode()).isTrue();
            assertThat(body.at("/message/data/notificationType").asText()).isEqualTo(type.name());
            assertThat(body.at("/message/data/revision").asText()).isEqualTo("43");
            assertThat(body.at("/message/data/notificationId").isMissingNode()).isTrue();
            assertThat(body.at("/message/android")).isEqualTo(mapper.readTree("{\"priority\":\"HIGH\"}"));
            assertThat(body.at("/message/apns")).isEqualTo(mapper.readTree("""
                    {"headers":{"apns-priority":"5","apns-push-type":"background"},
                     "payload":{"aps":{"content-available":1}}}"""));
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("긴급으로 깨우는 걸음 수 동기화를 outbox로 전송해도 폰 도착용 전송 건 ID를 싣지 않는다")
    void 긴급으로_깨우는_걸음_수_동기화를_전송해도_전송_건_ID를_싣지_않는다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().notificationType(NotificationType.WALK_DATA_SYNC)
                .data(Map.of("eventId", "sync-event-2")).build();
        FcmDelivery delivery = new FcmDelivery(4074L, 1, "loopback-token", message,
                Instant.now().plusSeconds(300), null);
        try {
            // when
            assertThat(transport.send(delivery, () -> true).success()).isTrue();

            // then
            // 사람에게 보이지 않는 데이터 신호라 도착을 재는 대상이 아니다(LLD-0181).
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/data/deliveryId").isMissingNode()).isTrue();
            assertThat(body.at("/message/apns/payload/aps/mutable-content").isMissingNode()).isTrue();
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(value = NotificationType.class,
            names = {"HEART_RATE_EMERGENCY", "MEDICATION_PROOF_MISSING", "ALBUM_CREATED", "WALK_GOAL_UNMET",
                    "POINT_EARNED"})
    @DisplayName("표시 알림을 전송하면 우선순위별 채널과 APNs 우선순위·소리를 규격대로 보낸다")
    void 표시_알림을_전송하면_우선순위별_채널과_소리를_보낸다(NotificationType type) throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().title("제목").content("본문").notificationType(type).build();
        Map<NotificationType, List<String>> expected = Map.of(
                NotificationType.HEART_RATE_EMERGENCY, List.of(
                        "{\"priority\":\"HIGH\",\"notification\":{\"channel_id\":\"widyu_safety_channel\"}}",
                        "{\"headers\":{\"apns-priority\":\"10\",\"apns-push-type\":\"alert\"},\"payload\":{\"aps\":"
                                + "{\"interruption-level\":\"time-sensitive\","
                                + "\"sound\":{\"critical\":1,\"name\":\"safety_alert.caf\",\"volume\":1.0},"
                                + "\"mutable-content\":1}}}"),
                NotificationType.MEDICATION_PROOF_MISSING, List.of(
                        "{\"priority\":\"HIGH\",\"notification\":{\"channel_id\":\"widyu_default_channel\"}}",
                        "{\"headers\":{\"apns-priority\":\"10\",\"apns-push-type\":\"alert\"},\"payload\":{\"aps\":"
                                + "{\"interruption-level\":\"time-sensitive\",\"sound\":\"default\"}}}"),
                NotificationType.ALBUM_CREATED, List.of(
                        "{\"priority\":\"NORMAL\",\"notification\":{\"channel_id\":\"widyu_default_channel\"}}",
                        "{\"headers\":{\"apns-priority\":\"10\",\"apns-push-type\":\"alert\"},\"payload\":{\"aps\":"
                                + "{\"interruption-level\":\"active\",\"sound\":\"default\"}}}"),
                NotificationType.WALK_GOAL_UNMET, List.of(
                        "{\"priority\":\"NORMAL\",\"notification\":{\"channel_id\":\"widyu_quiet_channel\"}}",
                        "{\"headers\":{\"apns-priority\":\"5\",\"apns-push-type\":\"alert\"},\"payload\":{\"aps\":"
                                + "{\"interruption-level\":\"passive\"}}}"),
                // 알림센터 전용 타입도 관리자 테스트 발송으로는 보낼 수 있어 우선순위 채널을 유지한다.
                NotificationType.POINT_EARNED, List.of(
                        "{\"priority\":\"NORMAL\",\"notification\":{\"channel_id\":\"widyu_quiet_channel\"}}",
                        "{\"headers\":{\"apns-priority\":\"5\",\"apns-push-type\":\"alert\"},\"payload\":{\"aps\":"
                                + "{\"interruption-level\":\"passive\"}}}"));
        try {
            // when
            assertThat(transport.send("loopback-token", message).success()).isTrue();

            // then
            JsonNode body = bodies.getFirst();
            assertThat(body.at("/message/notification/title").asText()).isEqualTo("제목");
            assertThat(body.at("/message/android")).isEqualTo(mapper.readTree(expected.get(type).get(0)));
            assertThat(body.at("/message/apns")).isEqualTo(mapper.readTree(expected.get(type).get(1)));
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("복약 10·20분 리마인더를 전송하면 INTERACTION 규격인 Android NORMAL과 APNs 10·기본 소리로 보낸다")
    void 복약_리마인더를_전송하면_INTERACTION_규격으로_보낸다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto reminder10 = FcmSendDto.builder().title("복약 확인").content("인증해주세요.")
                .notificationType(NotificationType.MEDICATION_REMINDER_10).build();
        FcmSendDto reminder20 = FcmSendDto.builder().title("복약 확인").content("인증해주세요.")
                .notificationType(NotificationType.MEDICATION_REMINDER_20).build();
        try {
            // when
            assertThat(transport.send("loopback-token", reminder10).success()).isTrue();
            assertThat(transport.send("loopback-token", reminder20).success()).isTrue();

            // then
            for (JsonNode body : bodies) {
                assertThat(body.at("/message/android/priority").asText()).isEqualTo("NORMAL");
                assertThat(body.at("/message/android/notification/channel_id").asText())
                        .isEqualTo("widyu_default_channel");
                assertThat(body.at("/message/apns/headers/apns-priority").asText()).isEqualTo("10");
                assertThat(body.at("/message/apns/payload/aps/interruption-level").asText()).isEqualTo("active");
                assertThat(body.at("/message/apns/payload/aps/sound").asText()).isEqualTo("default");
            }
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("FCM 응답을 받으면 실제 요청 본문에서 기기 토큰만 뺀 JSON을 결과에 담는다")
    void FCM_응답을_받으면_토큰을_뺀_요청_본문을_결과에_담는다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper,
                () -> "loopback-access-token", Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder().notificationType(NotificationType.WALK_DATA_SYNC).build();
        try {
            // when
            FcmTransport.Result result = transport.send("device-token-secret", message);

            // then
            JsonNode sent = bodies.getFirst();
            assertThat(sent.at("/message/token").asText()).isEqualTo("device-token-secret");
            ((ObjectNode) sent.get("message")).remove("token");
            assertThat(result.sentBody()).isEqualTo(sent);
            assertThat(result.sentBody().toString()).doesNotContain("device-token-secret", "loopback-access-token");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("배포 전 outbox의 type 키가 담긴 data를 전송하면 notificationType으로 옮겨 전달한다")
    void 배포_전_type_키가_담긴_data를_전송하면_notificationType으로_옮겨_전달한다() throws Exception {
        // given
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper, () -> "loopback-access-token",
                Duration.ofSeconds(2));
        FcmSendDto message = FcmSendDto.builder()
                .title("복약 알람 변경")
                .content("복약 알람 설정이 변경되었습니다.")
                .data(Map.of("type", "MEDICATION_SCHEDULE_CHANGED", "revision", "42"))
                .build();
        try {
            // when
            FcmTransport.Result result = transport.send("loopback-token", message);

            // then
            assertThat(result.success()).isTrue();
            assertThat(bodies).hasSize(1);
            assertThat(bodies.get(0).at("/message/data/notificationType").asText())
                    .isEqualTo("MEDICATION_SCHEDULE_CHANGED");
            assertThat(bodies.get(0).at("/message/data/type").isMissingNode()).isTrue();
            assertThat(bodies.get(0).at("/message/data/revision").asText()).isEqualTo("42");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("인증과 preflight 후 발송하면 잔여 TTL과 고정 notificationId를 플랫폼 payload에 전달한다")
    void 인증과_검증_대기를_차감한_TTL과_중복식별자를_전달한다() throws Exception {
        // given
        Instant start = Instant.parse("2026-09-14T00:00:00Z");
        MutableClock clock = new MutableClock(start);
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper, () -> {
            clock.advance(Duration.ofSeconds(30));
            return "loopback-access-token";
        }, Duration.ofSeconds(2), clock);
        FcmDelivery first = new FcmDelivery(608L, 1, "loopback-token", alarmChangedMessage(), start.plusSeconds(300));
        FcmDelivery retry = new FcmDelivery(608L, 2, "loopback-token", alarmChangedMessage(), first.expiresAt());
        try {
            // when
            assertThat(transport.send(first, () -> {
                clock.advance(Duration.ofSeconds(10));
                return true;
            }).success()).isTrue();
            clock.advance(Duration.ofSeconds(20));
            assertThat(transport.send(retry, () -> true).success()).isTrue();
            // then: 300 - OAuth 30 - preflight 10이며, 재시도는 최초 만료 시각과 ID를 유지한다.
            assertThat(bodies).hasSize(2);
            assertThat(bodies.get(0).at("/message/android/ttl").asText()).isEqualTo("260s");
            assertThat(bodies.get(1).at("/message/android/ttl").asText()).isEqualTo("210s");
            for (var body : bodies) {
                assertThat(body.at("/message/apns/headers/apns-expiration").asText())
                        .isEqualTo(Long.toString(first.expiresAt().getEpochSecond()));
                assertThat(body.at("/message/data/notificationId").isTextual()).isTrue();
                assertThat(body.at("/message/data/notificationId").asText()).isEqualTo("608");
                assertThat(body.at("/message/data/notificationType").asText()).isEqualTo("MEDICATION_SCHEDULE_CHANGED");
                assertThat(body.at("/message/data/type").isMissingNode()).isTrue();
                assertThat(body.at("/message/data/revision").asText()).isEqualTo("42");
                assertThat(body.at("/message/notification/title").asText()).isEqualTo("알림");
                assertThat(body.at("/message/token").asText()).isEqualTo("loopback-token");
            }
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("인증 또는 preflight 대기 중 만료되면 HTTP 요청을 보내지 않는다")
    void 인증_또는_검증_중_만료는_HTTP를_차단한다(boolean expireInPreflight) throws Exception {
        // given
        Instant start = Instant.parse("2026-09-14T00:00:00Z");
        MutableClock clock = new MutableClock(start);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = countingServer(requests);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), new ObjectMapper(), () -> {
            if (!expireInPreflight) {
                clock.advance(Duration.ofSeconds(1));
            }
            return "loopback-access-token";
        }, Duration.ofSeconds(2), clock);
        FcmDelivery delivery = new FcmDelivery(608L, 1, "loopback-token", message(), start.plusSeconds(1));
        try {
            // when
            FcmTransport.Result result = transport.send(delivery, () -> {
                if (expireInPreflight) {
                    clock.advance(Duration.ofSeconds(1));
                }
                return true;
            });
            // then
            assertThat(result.success()).isFalse();
            assertThat(result.retryable()).isFalse();
            assertThat(result.permanentToken()).isFalse();
            assertThat(result.detail()).isEqualTo("EXPIRED_BEFORE_SEND");
            assertThat(requests.get()).isZero();
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("잔여 TTL이 1초 미만이거나 28일을 넘으면 Android 보관 한도 안으로 내림한다")
    void 플랫폼_TTL의_초단위와_최대한도를_지킨다() throws Exception {
        // given
        Instant start = Instant.parse("2026-09-14T00:00:00Z");
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper, () -> "loopback-access-token",
                Duration.ofSeconds(2), Clock.fixed(start, ZoneOffset.UTC));
        try {
            // when
            assertThat(transport.send(new FcmDelivery(1L, 1, "token", message(), start.plusMillis(900)), () -> true)
                    .success()).isTrue();
            assertThat(transport.send(new FcmDelivery(2L, 1, "token", message(), start.plus(Duration.ofDays(30))), () -> true)
                    .success()).isTrue();
            // then
            assertThat(bodies.get(0).at("/message/android/ttl").asText()).isEqualTo("0s");
            assertThat(bodies.get(0).at("/message/apns/headers/apns-expiration").asText())
                    .isEqualTo(Long.toString(start.getEpochSecond()));
            assertThat(bodies.get(1).at("/message/android/ttl").asText()).isEqualTo("2419200s");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("푸시를 보내면 타입 유무와 관계없이 보내는 순간의 한국 시각을 data sentAt에 넣는다")
    void 푸시를_보내면_보낸_시각을_data에_넣는다() throws Exception {
        // given
        Instant start = Instant.parse("2026-11-25T03:04:05Z");
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> bodies = new CopyOnWriteArrayList<>();
        HttpServer server = payloadServer(mapper, bodies);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), mapper, () -> "loopback-access-token",
                Duration.ofSeconds(2), Clock.fixed(start, ZoneOffset.UTC));
        FcmSendDto typed = FcmSendDto.builder().title("새 게시물").content("새 소식이 있어요.")
                .notificationType(NotificationType.ALBUM_CREATED).data(Map.of("sentAt", "앱이 보낸 값")).build();
        FcmSendDto untyped = FcmSendDto.builder().title("응원").content("힘내세요.").build();
        try {
            // when
            assertThat(transport.send("token", typed, () -> true).success()).isTrue();
            assertThat(transport.send("token", untyped, () -> true).success()).isTrue();
            // then
            assertThat(bodies).extracting(body -> body.at("/message/data/sentAt").asText())
                    .containsExactly("2026-11-25T12:04:05", "2026-11-25T12:04:05");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("발송 직전 자격이 없으면 FCM 네트워크를 호출하지 않는다")
    void 발송_직전_자격_거부는_네트워크를_차단한다() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = countingServer(requests);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message(), () -> false);
            // then
            assertThat(result.success()).isFalse();
            assertThat(result.retryable()).isFalse();
            assertThat(result.permanentToken()).isFalse();
            assertThat(result.detail()).isEqualTo("PREFLIGHT");
            assertThat(requests.get()).isZero();
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("자격증명 갱신 중 자격이 변경되면 최신 자격으로 발송을 차단한다")
    void 자격증명_갱신_중_소유자_변경을_재확인한다() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        AtomicBoolean eligible = new AtomicBoolean(true);
        CountDownLatch refreshing = new CountDownLatch(1);
        CountDownLatch refreshed = new CountDownLatch(1);
        HttpServer server = countingServer(requests);
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), new ObjectMapper(), () -> {
            refreshing.countDown();
            try {
                if (!refreshed.await(2, TimeUnit.SECONDS)) {
                    throw new IOException("Test credential refresh deadline");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException(exception);
            }
            return "test-access-token";
        }, Duration.ofSeconds(3));
        var caller = Executors.newSingleThreadExecutor();
        try {
            // when
            var pending = caller.submit(() -> transport.send("test-token", message(), eligible::get));
            assertThat(refreshing.await(2, TimeUnit.SECONDS)).isTrue();
            eligible.set(false);
            refreshed.countDown();
            FcmTransport.Result result = pending.get(2, TimeUnit.SECONDS);
            // then
            assertThat(result.success()).isFalse();
            assertThat(result.retryable()).isFalse();
            assertThat(requests.get()).isZero();
        } finally {
            refreshed.countDown();
            caller.shutdownNow();
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("FCM이 200을 반환하면 HTTP 수락으로 판정한다")
    void 응답이_200이면_수락한다() throws Exception {
        // given
        HttpServer server = server(200, "{}", null, 0);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.success()).isTrue();
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503})
    @DisplayName("FCM이 일시 오류를 반환하면 Retry-After 이후 재시도한다")
    void 일시_오류는_제공자_지연을_유지한다(int status) throws Exception {
        // given
        HttpServer server = server(status, "{}", "120", 0);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.retryable()).isTrue();
            assertThat(result.permanentToken()).isFalse();
            assertThat(result.retryAfter()).isEqualTo(Duration.ofSeconds(120));
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNREGISTERED", "SENDER_ID_MISMATCH"})
    @DisplayName("FCM이 토큰 영구 오류를 반환하면 해당 토큰 무효화를 요청한다")
    void 명시적_토큰_오류만_무효화한다(String code) throws Exception {
        // given
        String body = "{\"error\":{\"details\":[{\"@type\":\"type.googleapis.com/google.firebase.fcm.v1.FcmError\",\"errorCode\":\"" + code + "\"}]}}";
        HttpServer server = server(400, body, null, 0);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.permanentToken()).isTrue();
            assertThat(result.retryable()).isFalse();
            assertThat(result.detail()).isEqualTo("HTTP_400 " + code);
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("일반 400 오류를 반환하면 토큰을 무효화하지 않는다")
    void 일반_요청_오류는_토큰을_유지한다() throws Exception {
        // given
        HttpServer server = server(400, "{\"error\":{\"message\":\"UNREGISTERED\",\"status\":\"INVALID_ARGUMENT\"}}", null, 0);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.permanentToken()).isFalse();
            assertThat(result.retryable()).isFalse();
            assertThat(result.success()).isFalse();
            assertThat(result.detail()).isEqualTo("HTTP_400 INVALID_ARGUMENT");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("FCM이 거부하면 HTTP 상태와 FCM·APNs 오류 코드만 상세로 남기고 오류 메시지 원문은 버린다")
    void FCM_거부_상세에_상태와_오류_코드만_남긴다() throws Exception {
        // given
        String body = "{\"error\":{\"code\":401,\"message\":\"Auth error for token test-token\","
                + "\"status\":\"UNAUTHENTICATED\",\"details\":["
                + "{\"@type\":\"type.googleapis.com/google.firebase.fcm.v1.FcmError\",\"errorCode\":\"THIRD_PARTY_AUTH_ERROR\"},"
                + "{\"@type\":\"type.googleapis.com/google.firebase.fcm.v1.ApnsError\",\"statusCode\":403,"
                + "\"reason\":\"InvalidProviderToken\"}]}}";
        HttpServer server = server(401, body, null, 0);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.retryable()).isFalse();
            assertThat(result.permanentToken()).isFalse();
            assertThat(result.detail())
                    .isEqualTo("HTTP_401 UNAUTHENTICATED THIRD_PARTY_AUTH_ERROR InvalidProviderToken")
                    .doesNotContain("test-token", "Auth error");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("FCM 거부 응답 본문이 JSON이 아니면 HTTP 상태만 상세로 남긴다")
    void 깨진_거부_응답은_HTTP_상태만_남긴다() throws Exception {
        // given
        HttpServer server = server(403, "<html>forbidden test-token</html>", null, 0);
        FcmHttpTransport transport = transport(server, Duration.ofSeconds(2));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.permanentToken()).isFalse();
            assertThat(result.detail()).isEqualTo("HTTP_403");
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("응답 본문이 지연되면 총 시간제한 안에 재시도를 반환한다")
    void 느린_응답_본문은_시간제한으로_종료한다() throws Exception {
        // given
        HttpServer server = server(200, "{}", null, 800);
        FcmHttpTransport transport = transport(server, Duration.ofMillis(150));
        try {
            // when
            long start = System.nanoTime();
            FcmTransport.Result result = transport.send("test-token", message());
            // then
            assertThat(result.retryable()).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(700));
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("자격증명 갱신이 지연되면 시간제한 이후 FCM을 호출하지 않는다")
    void 느린_자격증명은_뒤늦은_발송을_막는다() throws Exception {
        // given
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { requests.incrementAndGet(); exchange.close(); });
        server.start();
        FcmHttpTransport transport = new FcmHttpTransport(endpoint(server), new ObjectMapper(), () -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
                // 취소를 무시하는 자격 증명 구현을 흉내 낸다.
            }
            return "test-access-token";
        }, Duration.ofMillis(80));
        try {
            // when
            FcmTransport.Result result = transport.send("test-token", message());
            Thread.sleep(150);
            // then
            assertThat(result.retryable()).isTrue();
            assertThat(requests.get()).isZero();
        } finally {
            transport.close();
            server.stop(0);
        }
    }

    @Test
    @DisplayName("DB 트랜잭션 안에서 호출하면 네트워크 전에 예외가 발생한다")
    void 트랜잭션_내_외부_호출을_차단한다() {
        // given
        AtomicInteger credentials = new AtomicInteger();
        FcmHttpTransport transport = new FcmHttpTransport(URI.create("http://127.0.0.1:1"), new ObjectMapper(), () -> {
            credentials.incrementAndGet();
            return "test";
        }, Duration.ofSeconds(1));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            // when / then
            assertThatThrownBy(() -> transport.send("test-token", message())).isInstanceOf(IllegalStateException.class);
            assertThat(credentials.get()).isZero();
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            transport.close();
        }
    }

    private static FcmSendDto message() {
        return FcmSendDto.builder().title("알림").content("본문").build();
    }

    private static FcmSendDto alarmChangedMessage() {
        return FcmSendDto.builder().title("알림").content("본문")
                .data(Map.of("notificationType", "MEDICATION_SCHEDULE_CHANGED", "revision", "42"))
                .build();
    }

    private static HttpServer payloadServer(ObjectMapper mapper, List<JsonNode> bodies)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            bodies.add(mapper.readTree(exchange.getRequestBody()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        private MutableClock(Instant start) { this.now = new AtomicReference<>(start); }
        private void advance(Duration duration) { now.updateAndGet(value -> value.plus(duration)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    private static HttpServer countingServer(AtomicInteger requests) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static FcmHttpTransport transport(HttpServer server, Duration timeout) {
        return new FcmHttpTransport(endpoint(server), new ObjectMapper(), () -> "test-access-token", timeout);
    }

    private static URI endpoint(HttpServer server) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    private static HttpServer server(int status, String body, String retryAfter, long bodyDelay) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try {
                Thread.sleep(bodyDelay);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }
}
