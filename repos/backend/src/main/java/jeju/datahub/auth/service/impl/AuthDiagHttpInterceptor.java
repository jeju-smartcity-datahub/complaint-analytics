package jeju.datahub.auth.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.util.StreamUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 🔴 한시적 진단 로그 — 토큰 엔드포인트(코드 교환·토큰 교환·로그인 refresh)와 주고받은
 * <b>HTTP 요청·응답</b>을 남긴다. 스위치는 {@link AuthDiagLog} 와 같은 {@code app.auth.diag-log-enabled}
 * (env {@code AUTH_DIAG_LOG}) 이고, 꺼져 있으면 아무것도 하지 않고 통과시킨다.
 *
 * <p>🔴 <b>토큰·secret 원문은 남기지 않는다</b>(토큰 값은 어떤 레벨로도 남기지 않는다).
 * <ul>
 *   <li>토큰 파라미터·응답 필드({@link #TOKEN_KEYS}) → {@code {fp, len, claims}}(지문 + JWT claim)</li>
 *   <li>비밀 파라미터({@link #SECRET_KEYS}) → {@code ***(len=n)}</li>
 *   <li>{@code Authorization: Basic} → client_id 만, secret 은 길이만 · {@code Bearer} → 지문·claim</li>
 * </ul>
 * 그 밖의 파라미터({@code grant_type}·{@code audience}·{@code subject_token_type}·{@code redirect_uri} …)와
 * 응답 필드({@code token_type}·{@code expires_in}·{@code scope}·{@code error}·{@code error_description} …)는 그대로다.
 *
 * <p>응답 본문을 읽어 로그에 쓰므로 다시 읽을 수 있게 버퍼링한 응답으로 바꿔 돌려준다.
 */
public final class AuthDiagHttpInterceptor implements ClientHttpRequestInterceptor {

    private static final Logger log = LoggerFactory.getLogger(AuthDiagHttpInterceptor.class);

    private static final String TAG = AuthDiagLog.TAG;

    /** 비 JSON 응답 본문 절단 길이. */
    static final int RAW_BODY_MAX = 1000;

    /** 지문·claim 으로 바꾸는 키 (요청 form 파라미터 · 응답 JSON 필드 공통). */
    static final Set<String> TOKEN_KEYS =
            Set.of("subject_token", "actor_token", "refresh_token", "access_token", "id_token", "token");

    /** 길이만 남기는 키. */
    static final Set<String> SECRET_KEYS =
            Set.of("client_secret", "code", "code_verifier", "password", "client_assertion");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final BooleanSupplier on;
    private final String call;

    /**
     * @param on   진단 스위치 — 호출마다 읽는다(설정 갱신 반영)
     * @param call 로그 구분용 이름 (예: {@code token-endpoint})
     */
    public AuthDiagHttpInterceptor(BooleanSupplier on, String call) {
        this.on = on;
        this.call = call;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        if (!on.getAsBoolean()) {
            return execution.execute(request, body);
        }
        log.info(TAG + "http 요청 call={} {} {} authorization={} params={}",
                call, request.getMethod(), request.getURI(),
                authorization(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)),
                formParams(body));

        long started = System.nanoTime();
        ClientHttpResponse response;
        try {
            response = execution.execute(request, body);
        } catch (IOException | RuntimeException e) {
            log.info(TAG + "http 전송 실패 call={} elapsedMs={} cause={}",
                    call, elapsedMs(started), e.getClass().getSimpleName());
            throw e;
        }

        byte[] bytes;
        try (InputStream in = response.getBody()) {
            bytes = StreamUtils.copyToByteArray(in);
        } catch (IOException e) {
            bytes = new byte[0];
        }
        log.info(TAG + "http 응답 call={} status={} elapsedMs={} contentType={} body={}",
                call, response.getStatusCode().value(), elapsedMs(started),
                response.getHeaders().getContentType(), responseBody(bytes));
        return new BufferedResponse(response, bytes);
    }

    // ------------------------------------------------------------------ 마스킹

    /** {@code Authorization} 헤더 요약. 원문은 남기지 않는다. */
    static String authorization(String header) {
        if (header == null || header.isBlank()) {
            return "-";
        }
        if (header.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()),
                        StandardCharsets.UTF_8);
                int idx = decoded.indexOf(':');
                String id = idx < 0 ? decoded : decoded.substring(0, idx);
                int secretLen = idx < 0 ? 0
                        : URLDecoder.decode(decoded.substring(idx + 1), StandardCharsets.UTF_8).length();
                // RFC 6749 2.3.1 — id 는 form-urlencode 된 뒤 base64 된다
                return "Basic(client_id=" + URLDecoder.decode(id, StandardCharsets.UTF_8)
                        + ", client_secret=***(len=" + secretLen + "))";
            } catch (IllegalArgumentException e) {
                return "Basic(unparsable)";
            }
        }
        if (header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return "Bearer" + maskToken(header.substring(7).trim());
        }
        return "***(scheme=" + header.split(" ", 2)[0] + ")";
    }

    /** form-urlencoded 본문을 파라미터 맵으로 — 토큰·비밀은 마스킹한다. */
    static Map<String, Object> formParams(byte[] body) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (body == null || body.length == 0) {
            return out;
        }
        for (String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int idx = pair.indexOf('=');
            String k = URLDecoder.decode(idx < 0 ? pair : pair.substring(0, idx), StandardCharsets.UTF_8);
            String v = idx < 0 ? "" : URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            out.put(k, mask(k, v));
        }
        return out;
    }

    /** JSON 이면 필드 단위 마스킹, 아니면 절단한 원문. */
    static String responseBody(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "(empty)";
        }
        String raw = new String(bytes, StandardCharsets.UTF_8);
        try {
            Map<String, Object> map = JSON.readValue(raw, new TypeReference<LinkedHashMap<String, Object>>() { });
            map.replaceAll((k, v) -> v instanceof String s ? mask(k, s) : v);
            return map.toString();
        } catch (IOException | RuntimeException e) {
            // 🔴 JSON 이 아닌 본문은 토큰 위치를 알 수 없다 — 절단만 한다(HTML 오류 페이지 등)
            String flat = raw.replace('\r', ' ').replace('\n', ' ');
            return flat.length() <= RAW_BODY_MAX ? flat
                    : flat.substring(0, RAW_BODY_MAX) + "…(" + flat.length() + "자)";
        }
    }

    private static Object mask(String key, String value) {
        if (TOKEN_KEYS.contains(key)) {
            return maskToken(value);
        }
        if (SECRET_KEYS.contains(key)) {
            return "***(len=" + (value == null ? 0 : value.length()) + ")";
        }
        return value;
    }

    private static Map<String, Object> maskToken(String token) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fp", AuthDiagLog.fingerprint(token));
        m.put("len", token == null ? 0 : token.length());
        m.put("claims", AuthDiagLog.tokenClaims(token));
        return m;
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /** 이미 읽은 본문을 다시 내주는 응답 래퍼. */
    private static final class BufferedResponse implements ClientHttpResponse {

        private final ClientHttpResponse delegate;
        private final byte[] body;

        BufferedResponse(ClientHttpResponse delegate, byte[] body) {
            this.delegate = delegate;
            this.body = body;
        }

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
