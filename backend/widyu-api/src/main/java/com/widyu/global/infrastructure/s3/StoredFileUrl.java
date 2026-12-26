package com.widyu.global.infrastructure.s3;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * DB에 저장한 버킷 주소를 그대로 담는 필드({@code String} 또는 {@code List<String>}). HTTP 응답, WebSocket 메시지, FCM 요청을
 * JSON으로 쓸 때 {@link S3ReadUrlSigner}를 거친 주소로 바뀐다. 객체 안의 값과 저장하는 값은 원래 주소다(LLD-0232).
 *
 * <p>사용자가 적은 문자열이나 이미 서명한 주소에는 붙이지 않는다. 사용자가 적은 버킷 주소까지 서명해 주게 된다.
 */
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
@Retention(RetentionPolicy.RUNTIME)
public @interface StoredFileUrl {
}
