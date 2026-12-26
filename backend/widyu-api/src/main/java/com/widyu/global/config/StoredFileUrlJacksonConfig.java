package com.widyu.global.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.Module;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.introspect.Annotated;
import com.fasterxml.jackson.databind.introspect.NopAnnotationIntrospector;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.widyu.global.infrastructure.s3.S3ReadUrlSigner;
import com.widyu.global.infrastructure.s3.StoredFileUrl;
import java.io.IOException;
import java.util.Collection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@link StoredFileUrl} 필드를 JSON으로 쓸 때 읽을 수 있는 주소로 바꾼다(LLD-0232). Spring Boot가 이 모듈을 공용
 * {@code ObjectMapper}에 등록하고, HTTP 응답과 STOMP 메시지, FCM 전송이 모두 그 매퍼를 쓴다.
 */
@Configuration
public class StoredFileUrlJacksonConfig {

    @Bean
    public Module storedFileUrlModule(S3ReadUrlSigner signer) {
        JsonSerializer<Object> serializer = new StoredFileUrlSerializer(signer);
        return new SimpleModule("stored-file-url") {
            @Override
            public void setupModule(SetupContext context) {
                super.setupModule(context);
                context.insertAnnotationIntrospector(new NopAnnotationIntrospector() {
                    @Override
                    public Object findSerializer(Annotated annotated) {
                        if (annotated.hasAnnotation(StoredFileUrl.class)) {
                            return serializer;
                        }
                        return null;
                    }
                });
            }
        };
    }

    /** null 값은 Jackson이 이 직렬화기를 부르지 않고 null로 쓴다. 목록 안의 null은 여기서 null로 쓴다. */
    private static final class StoredFileUrlSerializer extends JsonSerializer<Object> {

        private final S3ReadUrlSigner signer;

        private StoredFileUrlSerializer(S3ReadUrlSigner signer) {
            this.signer = signer;
        }

        @Override
        public void serialize(Object value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            if (value instanceof Collection<?> urls) {
                generator.writeStartArray();
                for (Object url : urls) {
                    generator.writeString(signer.readableUrl((String) url));
                }
                generator.writeEndArray();
                return;
            }
            generator.writeString(signer.readableUrl((String) value));
        }
    }
}
