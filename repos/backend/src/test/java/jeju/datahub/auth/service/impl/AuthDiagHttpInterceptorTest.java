package jeju.datahub.auth.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link AuthDiagHttpInterceptor} 마스킹 단위 테스트 — 🔴 토큰·secret 원문이 로그 문자열에 남지 않는지 본다.
 */
class AuthDiagHttpInterceptorTest {

    private static final String SUBJECT = "login-access-token-value";
    private static final String SECRET = "s3cr:et/+=&";

    @Test
    @DisplayName("form 파라미터 — 토큰은 지문, secret·code 는 길이만, 나머지는 그대로")
    void formParamsMasksTokensAndSecrets() {
        String form = "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Atoken-exchange"
                + "&subject_token=" + SUBJECT
                + "&subject_token_type=urn%3Aietf%3Aparams%3Aoauth%3Atoken-type%3Aaccess_token"
                + "&audience=dhub2-agent&code=abc123&code_verifier=verifier-xyz";

        Map<String, Object> params = AuthDiagHttpInterceptor.formParams(form.getBytes(StandardCharsets.UTF_8));
        String logged = params.toString();

        assertThat(params.get("grant_type")).isEqualTo("urn:ietf:params:oauth:grant-type:token-exchange");
        assertThat(params.get("audience")).isEqualTo("dhub2-agent");
        assertThat(params.get("code")).isEqualTo("***(len=6)");
        assertThat(logged).contains(AuthDiagLog.fingerprint(SUBJECT))
                .doesNotContain(SUBJECT).doesNotContain("abc123").doesNotContain("verifier-xyz");
    }

    @Test
    @DisplayName("Basic 헤더 — client_id 만 남고 secret 은 길이만")
    void basicHeaderKeepsOnlyClientId() {
        String header = "Basic " + Base64.getEncoder()
                .encodeToString(("test-client-id:" + SECRET).getBytes(StandardCharsets.UTF_8));

        String out = AuthDiagHttpInterceptor.authorization(header);

        assertThat(out).isEqualTo("Basic(client_id=test-client-id, client_secret=***(len=" + SECRET.length() + "))");
    }

    @Test
    @DisplayName("JSON 응답 — access/refresh/id_token 은 지문, 나머지 필드는 그대로")
    void responseBodyMasksTokenFields() {
        String json = "{\"access_token\":\"agent-access\",\"refresh_token\":\"rt-value\",\"id_token\":\"idt\","
                + "\"token_type\":\"Bearer\",\"expires_in\":600,\"issued_token_type\":\"urn:x\"}";

        String out = AuthDiagHttpInterceptor.responseBody(json.getBytes(StandardCharsets.UTF_8));

        assertThat(out).contains("token_type=Bearer").contains("expires_in=600").contains("issued_token_type=urn:x")
                .contains(AuthDiagLog.fingerprint("agent-access"))
                .doesNotContain("agent-access,").doesNotContain("rt-value").doesNotContain("=idt");
    }

    @Test
    @DisplayName("오류 응답 — error·error_description 이 그대로 남는다")
    void errorBodyKept() {
        String json = "{\"error\":\"invalid_grant\",\"error_description\":\"Token is not active\"}";

        assertThat(AuthDiagHttpInterceptor.responseBody(json.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("{error=invalid_grant, error_description=Token is not active}");
    }
}
