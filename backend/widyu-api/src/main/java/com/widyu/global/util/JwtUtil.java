package com.widyu.global.util;

import static com.widyu.global.constant.SecurityConstant.TOKEN_PREFIX;
import static com.widyu.global.constant.SecurityConstant.TOKEN_ROLE_NAME;

import com.widyu.auth.TokenType;
import com.widyu.auth.dto.AccessTokenDto;
import com.widyu.auth.dto.RefreshTokenDto;
import com.widyu.auth.dto.SocialTemporaryTokenDto;
import com.widyu.auth.dto.TemporaryTokenDto;
import com.widyu.global.properties.JwtProperties;
import com.widyu.member.MemberRole;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Key;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class JwtUtil {

    private final JwtProperties jwtProperties;

    private static final String TOKEN_TYPE_KEY_NAME = "type";
    private static final String LOGIN_TYPE_KEY_NAME = "loginType";
    private static final String PROVIDER_KEY_NAME = "provider";
    private static final String OAUTH_ID_KEY_NAME = "oauthId";
    private static final String EMAIL_KEY_NAME = "email";
    private static final String HEADER_TYP = "typ";
    private static final String HEADER_ALG = "alg";
    private static final String HEADER_REG_DATE = "regDate";
    private static final String JWT_TYPE = "JWT";
    private static final String HS256_ALG = "HS256";

    public String generateAccessToken(Long memberId, MemberRole memberRole, String loginType) {
        TokenTimeInfo timeInfo = createTokenTimeInfo(jwtProperties.accessTokenExpirationMilliTime());
        return buildJwtToken(
                TokenType.ACCESS,
                memberId.toString(),
                Map.of(TOKEN_ROLE_NAME, memberRole.name(), LOGIN_TYPE_KEY_NAME, loginType),
                timeInfo,
                getAccessTokenKey()
        );
    }

    public AccessTokenDto generateAccessTokenDto(Long memberId, MemberRole memberRole, String loginType) {
        String tokenValue = generateAccessToken(memberId, memberRole, loginType);
        return AccessTokenDto.of(memberId, memberRole, loginType, tokenValue);
    }

    public String generateRefreshToken(Long memberId) {
        TokenTimeInfo timeInfo = createTokenTimeInfo(jwtProperties.refreshTokenExpirationMilliTime());
        return buildJwtToken(
                TokenType.REFRESH,
                memberId.toString(),
                Map.of(),
                timeInfo,
                getRefreshTokenKey()
        );
    }

    public String generateTemporaryToken(String temporaryMemberId) {
        TokenTimeInfo timeInfo = createTokenTimeInfo(jwtProperties.temporaryTokenExpirationTime());
        return buildJwtToken(
                TokenType.TEMPORARY,
                temporaryMemberId,
                Map.of(TOKEN_ROLE_NAME, MemberRole.TEMPORARY.name()),
                timeInfo,
                getTemporaryTokenKey()
        );
    }

    public String generateSocialTemporaryToken(Long memberId, String provider, String oauthId, String email) {
        TokenTimeInfo timeInfo = createTokenTimeInfo(jwtProperties.temporaryTokenExpirationTime());
        return buildJwtToken(
                TokenType.TEMPORARY,
                memberId.toString(),
                Map.of(
                        TOKEN_ROLE_NAME, MemberRole.USER.name(),
                        PROVIDER_KEY_NAME, provider,
                        OAUTH_ID_KEY_NAME, oauthId,
                        EMAIL_KEY_NAME, email
                ),
                timeInfo,
                getTemporaryTokenKey()
        );
    }

    public AccessTokenDto parseAccessToken(String token) throws ExpiredJwtException {
        try {
            Jws<Claims> claims = parseTokenClaims(token, getAccessTokenKey(), TokenType.ACCESS);
            Claims body = claims.getBody();

            return new AccessTokenDto(
                    Long.parseLong(body.getSubject()),
                    MemberRole.valueOf(body.get(TOKEN_ROLE_NAME, String.class)),
                    body.get(LOGIN_TYPE_KEY_NAME, String.class),
                    token
            );
        } catch (ExpiredJwtException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    public RefreshTokenDto parseRefreshToken(String token) throws ExpiredJwtException {
        try {
            Jws<Claims> claims = parseTokenClaims(token, getRefreshTokenKey(), TokenType.REFRESH);
            Claims body = claims.getBody();

            return new RefreshTokenDto(
                    Long.parseLong(body.getSubject()),
                    token,
                    jwtProperties.refreshTokenExpirationTime()
            );
        } catch (ExpiredJwtException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    public TemporaryTokenDto parseTemporaryToken(String token) throws ExpiredJwtException {
        try {
            Jws<Claims> claims = parseTokenClaims(token, getTemporaryTokenKey(), TokenType.TEMPORARY);
            Claims body = claims.getBody();

            return new TemporaryTokenDto(
                    body.getSubject(),
                    MemberRole.valueOf(body.get(TOKEN_ROLE_NAME, String.class)),
                    token,
                    jwtProperties.temporaryTokenExpirationTime()
            );
        } catch (ExpiredJwtException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    public SocialTemporaryTokenDto parseSocialTemporaryToken(String token) throws ExpiredJwtException {
        try {
            Jws<Claims> claims = parseTokenClaims(token, getTemporaryTokenKey(), TokenType.TEMPORARY);
            Claims body = claims.getBody();

            return new SocialTemporaryTokenDto(
                    Long.valueOf(body.getSubject()),
                    body.get(PROVIDER_KEY_NAME, String.class),
                    body.get(OAUTH_ID_KEY_NAME, String.class),
                    body.get(EMAIL_KEY_NAME, String.class)
            );
        } catch (ExpiredJwtException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    public RefreshTokenDto generateRefreshTokenDto(Long memberId) {
        Date issuedAt = new Date();
        Date expiredAt =
                new Date(issuedAt.getTime() + jwtProperties.refreshTokenExpirationMilliTime());
        String tokenValue = buildRefreshToken(memberId, issuedAt, expiredAt);
        return new RefreshTokenDto(
                memberId, tokenValue, jwtProperties.refreshTokenExpirationTime());
    }

    private String buildRefreshToken(Long memberId, Date issuedAt, Date expiredAt) {
        return Jwts.builder()
                .setHeader(createTokenHeader(TokenType.REFRESH))
                .setSubject(memberId.toString())
                .setIssuedAt(issuedAt)
                .setExpiration(expiredAt)
                .signWith(getRefreshTokenKey())
                .compact();
    }

    public static String extractTemporaryTokenFromHeader(HttpServletRequest request) {
        return extractTokenFromAuthorizationHeader(request);
    }

    public static String extractTokenFromAuthorizationHeader(HttpServletRequest request) {
        return Optional.ofNullable(request.getHeader(HttpHeaders.AUTHORIZATION))
                .filter(header -> header.startsWith(TOKEN_PREFIX))
                .map(header -> header.replace(TOKEN_PREFIX, ""))
                .orElse(null);
    }

    public long getRefreshTokenExpirationTime() {
        return jwtProperties.refreshTokenExpirationTime();
    }

    private String buildJwtToken(TokenType tokenType, String subject,
                                 Map<String, Object> claims, TokenTimeInfo timeInfo, Key signingKey) {
        var builder = Jwts.builder()
                .setHeader(createTokenHeader(tokenType))
                .setSubject(subject)
                .setIssuedAt(timeInfo.issuedAt())
                .setExpiration(timeInfo.expiredAt())
                .signWith(signingKey);

        claims.forEach(builder::claim);

        return builder.compact();
    }

    private TokenTimeInfo createTokenTimeInfo(long expirationMillis) {
        Date issuedAt = new Date();
        Date expiredAt = new Date(issuedAt.getTime() + expirationMillis);
        return new TokenTimeInfo(issuedAt, expiredAt);
    }

    private Map<String, Object> createTokenHeader(TokenType tokenType) {
        return Map.of(
                HEADER_TYP, JWT_TYPE,
                HEADER_ALG, HS256_ALG,
                HEADER_REG_DATE, System.currentTimeMillis(),
                TOKEN_TYPE_KEY_NAME, tokenType.getValue()
        );
    }

    // 서명 키만으로 종류를 가르면 비밀값을 같게 설정했을 때 다른 종류의 토큰이 통과한다.
    // 발급 때 서명된 헤더에 넣은 type으로 종류를 확인한다 (LLD-0148)
    private Jws<Claims> parseTokenClaims(String token, Key key, TokenType expectedType) {
        Jws<Claims> claims = Jwts.parser()
                .setSigningKey(key)
                .build()
                .parseClaimsJws(token);
        if (!expectedType.getValue().equals(claims.getHeader().get(TOKEN_TYPE_KEY_NAME))) {
            throw new JwtException("토큰 종류가 다릅니다.");
        }
        return claims;
    }

    private Key getAccessTokenKey() {
        return Keys.hmacShaKeyFor(jwtProperties.accessTokenSecret().getBytes());
    }

    private Key getRefreshTokenKey() {
        return Keys.hmacShaKeyFor(jwtProperties.refreshTokenSecret().getBytes());
    }

    private Key getTemporaryTokenKey() {
        return Keys.hmacShaKeyFor(jwtProperties.temporaryTokenSecret().getBytes());
    }

    private record TokenTimeInfo(Date issuedAt, Date expiredAt) {}
}
