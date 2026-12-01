package jeju.datahub.auth.service.impl;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.JWTParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 🔴 한시적 진단 로그 — 운영서버에서 {@code /userinfo}·{@code /revoke}·토큰 교환·Manager {@code /me}
 * 와 OIDC 콜백 단계(state 대조·코드 교환·id_token·sync)가 주고받는 값을 확인한 뒤
 * (토큰 엔드포인트 HTTP 원문은 {@link AuthDiagHttpInterceptor})
 * <b>걷어낸다</b>. 스위치 {@code app.auth.diag-log-enabled}(env {@code AUTH_DIAG_LOG}, 기본 false).
 *
 * <p>🔴 <b>토큰 원문은 남기지 않는다</b>("토큰 값은 어떤 레벨로도 남기지 않는다" — 한때 원문을 찍던
 * 예외는 걷었다). 토큰은 {@link #fingerprint 지문}과 대조용 claim 만 남긴다. 응답 본문(개인정보 포함)은
 * <b>스위치가 켜졌을 때만</b> 찍힌다. 확인이 끝나면 env 를 끄고, 이 클래스와 호출부를 지운다.
 *
 * <p>⚠️ {@link #fingerprint} 의 SHA-256 은 <b>세션 해시가 아니다</b> — {@code SesnIdHasher} 와 통합하지 않는다
 * (AuthController 의 PKCE {@code sha256()} 와 같은 취급). 원문을 주고받지 않고 Dtonic 과 대조하는 용도다:
 * {@code printf %s '<토큰>' | sha256sum | cut -c1-12}.
 */
public final class AuthDiagLog {

    private static final Logger log = LoggerFactory.getLogger(AuthDiagLog.class);

    static final String TAG = "[oidc-diag] ";

    /** 응답 본문 절단 길이. */
    static final int BODY_MAX = 300;

    /** 토큰 payload 에서 남기는 claim — 대조에 필요한 것만. */
    static final List<String> TOKEN_CLAIMS =
            List.of("iss", "sub", "aud", "azp", "exp", "iat", "scope", "sid");

    private AuthDiagLog() {
    }

    // ------------------------------------------------------------------ 로그

    /** {@code /userinfo} 호출 직전. 토큰은 원문이 아니라 지문·claim 만 — {@code on} 일 때만. */
    public static void userinfoRequest(boolean on, String path, String uri, String token) {
        if (!on) {
            return;
        }
        log.info(TAG + "userinfo 요청 path={} uri={} fp={} claims={}",
                path, uri, fingerprint(token), tokenClaims(token));
    }

    /** {@code /userinfo} 정상 응답. claims 에 개인정보가 섞인다 — {@code on} 일 때만. */
    public static void userinfoResponse(boolean on, String path, int status, long elapsedMs,
                                        Map<String, Object> claims) {
        if (!on) {
            return;
        }
        log.info(TAG + "userinfo 응답 path={} status={} elapsedMs={} claims={}", path, status, elapsedMs, claims);
    }

    /** {@code /userinfo} 실패. status 를 모르면(전송 오류) null. */
    public static void userinfoFailure(boolean on, String path, Integer status, long elapsedMs,
                                       String body, String cause) {
        if (!on) {
            return;
        }
        log.info(TAG + "userinfo 실패 path={} status={} elapsedMs={} body={} cause={}",
                path, status == null ? "-" : status, elapsedMs, truncate(body), cause);
    }

    /**
     * 토큰 교환 성공 직후 — 원재료(로그인 토큰)와 결과(교환 토큰)의 지문, 결과 토큰의 claim 을 남긴다.
     * 토큰 원문은 남기지 않는다 — {@code on} 일 때만.
     */
    public static void exchanged(boolean on, String audience, String subjectToken, String resultToken,
                                 long expiresInSec) {
        if (!on) {
            return;
        }
        log.info(TAG + "exchange 결과 audience={} expiresIn={}s subjectFp={} fp={} claims={}",
                audience, expiresInSec, fingerprint(subjectToken), fingerprint(resultToken),
                tokenClaims(resultToken));
    }

    /** Manager {@code /api/v1/auth/me} 호출 직전. 토큰은 지문·claim 만 — {@code on} 일 때만. */
    public static void meRequest(boolean on, String uri, String token) {
        if (!on) {
            return;
        }
        log.info(TAG + "me 요청 uri={} fp={} claims={}", uri, fingerprint(token), tokenClaims(token));
    }

    /** {@code /me} 정상 응답. 본문에 개인정보가 섞인다 — {@code on} 일 때만, {@link #BODY_MAX} 자 절단. */
    public static void meResponse(boolean on, long elapsedMs, Object body) {
        if (!on) {
            return;
        }
        // 키 목록·groups 는 절단하지 않는다 — 본문이 길어 300자에서 잘려도 "groups 가 오는가" 는 판정되게.
        Object keys = (body instanceof Map<?, ?> m) ? m.keySet() : "-";
        Object groups = (body instanceof Map<?, ?> m) ? (m.containsKey("groups") ? m.get("groups") : "(absent)") : "-";
        log.info(TAG + "me 응답 status=200 elapsedMs={} keys={} groups={} body={}",
                elapsedMs, keys, groups, truncate(String.valueOf(body)));
    }

    /** {@code /me} 실패. status 를 모르면(전송 오류) null. */
    public static void meFailure(boolean on, Integer status, long elapsedMs, String body, String cause) {
        if (!on) {
            return;
        }
        log.info(TAG + "me 실패 status={} elapsedMs={} body={} cause={}",
                status == null ? "-" : status, elapsedMs, truncate(body), cause);
    }

    // ------------------------------------------------------------------ 로그인 흐름 (OIDC 콜백)

    /** 인가 URL 발급. state·challenge 는 지문만 — {@code on} 일 때만. */
    public static void authorizeIssued(boolean on, String authorizationUri, String clientId, String redirectUri,
                                       String scope, String state, String challenge) {
        if (!on) {
            return;
        }
        log.info(TAG + "authorize-url 발급 uri={} client_id={} redirect_uri={} scope=[{}] stateFp={} "
                        + "stateLen={} codeChallengeFp={} method=S256",
                authorizationUri, clientId, redirectUri, scope, fingerprint(state),
                state == null ? 0 : state.length(), fingerprint(challenge));
    }

    /** 콜백 수신 — 검증 <b>전에</b> 찍어 실패 원인(state 불일치·만료·verifier 부재)을 가를 수 있게 한다. */
    public static void callbackReceived(boolean on, String code, String state, String sessionState,
                                        boolean verifierPresent, java.time.Instant issuedAt,
                                        java.util.Set<String> bodyKeys) {
        if (!on) {
            return;
        }
        String ageSec = issuedAt == null ? "-"
                : String.valueOf(java.time.Duration.between(issuedAt, java.time.Instant.now()).getSeconds());
        log.info(TAG + "callback 수신 bodyKeys={} codeFp={} codeLen={} stateFp={} sessionStateFp={} stateMatch={} "
                        + "verifier={} authzAgeSec={}",
                bodyKeys, fingerprint(code), code == null ? 0 : code.length(), fingerprint(state),
                fingerprint(sessionState), sessionState != null && sessionState.equals(state),
                verifierPresent ? "present" : "absent", ageSec);
    }

    /** 코드 교환 결과 요약 — access 는 지문·claim, refresh·id_token 은 유무와 지문만. */
    public static void codeExchanged(boolean on, String tokenType, Object scopes, java.time.Instant issuedAt,
                                     java.time.Instant expiresAt, String accessToken, String refreshToken,
                                     String idToken, java.util.Set<String> additionalKeys) {
        if (!on) {
            return;
        }
        String expiresIn = (issuedAt == null || expiresAt == null) ? "-"
                : java.time.Duration.between(issuedAt, expiresAt).getSeconds() + "s";
        log.info(TAG + "code 교환 결과 tokenType={} scope={} expiresIn={} accessFp={} accessClaims={} "
                        + "refresh={} refreshFp={} idToken={} idTokenFp={} additionalKeys={}",
                tokenType, scopes, expiresIn, fingerprint(accessToken), tokenClaims(accessToken),
                refreshToken == null ? "absent" : "present", fingerprint(refreshToken),
                idToken == null ? "absent" : "present", fingerprint(idToken), additionalKeys);
    }

    /** 검증된 id_token 의 claim 전체. 개인정보가 섞인다 — {@code on} 일 때만. */
    public static void idTokenClaims(boolean on, Map<String, Object> claims) {
        if (!on) {
            return;
        }
        log.info(TAG + "id_token claims={}", claims);
    }

    /** sync 에 넘기는 병합 claim(id_token + userinfo + type 주입). 개인정보가 섞인다 — {@code on} 일 때만. */
    public static void syncInput(boolean on, Map<String, Object> claims) {
        if (!on) {
            return;
        }
        log.info(TAG + "sync 입력 claims={}", claims);
    }

    /** 로그인 확정 결과 — 우리 DB 기준 사용자·롤과 교환 토큰 확보 여부. */
    public static void loginResult(boolean on, String userId, String authrtCd, boolean managerExchanged,
                                   boolean agentSaved) {
        if (!on) {
            return;
        }
        log.info(TAG + "login 결과 userId={} userAuthrtCd={} managerExchange={} agentToken={}",
                userId, authrtCd, managerExchanged ? "ok" : "failed", agentSaved ? "saved" : "not-saved");
    }

    // ------------------------------------------------------------------ 부품

    /** SHA-256(UTF-8) 앞 12 hex. null·빈 값은 {@code "-"}. */
    public static String fingerprint(String token) {
        if (token == null || token.isEmpty()) {
            return "-";
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 미지원", e);
        }
    }

    /**
     * JWT payload 의 {@link #TOKEN_CLAIMS} 만 뽑는다. 🔴 <b>서명 검증이 아니다</b> — 진단 전용.
     * JWT 가 아니면 {@code {opaque}}.
     */
    public static Map<String, Object> tokenClaims(String token) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (token == null || token.isEmpty()) {
            return out;
        }
        JWTClaimsSet set;
        try {
            set = JWTParser.parse(token).getJWTClaimsSet();
        } catch (ParseException | RuntimeException e) {
            out.put("opaque", true);
            return out;
        }
        for (String k : TOKEN_CLAIMS) {
            Object v = set.getClaim(k);
            if (v instanceof java.util.Date date) {
                v = date.toInstant().toString();
            }
            if (v != null) {
                out.put(k, v);
            }
        }
        return out;
    }

    /** 개행 제거 + {@link #BODY_MAX} 자 절단. null·빈 값은 {@code (empty)}. */
    public static String truncate(String body) {
        if (body == null || body.isBlank()) {
            return "(empty)";
        }
        String flat = body.replace('\r', ' ').replace('\n', ' ');
        return flat.length() <= BODY_MAX ? flat : flat.substring(0, BODY_MAX) + "…(" + flat.length() + "자)";
    }
}
