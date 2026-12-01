package jeju.datahub.agent.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import jeju.datahub.agent.service.AgentApiException;
import jeju.datahub.agent.service.AgentApiException.Code;
import jeju.datahub.agent.service.AgentProperties;
import jeju.datahub.agent.service.AgentResponseFilter;
import jeju.datahub.agent.service.impl.ChatProgress.Anchor;
import jeju.datahub.agent.service.impl.ChatProgress.Verdict;
import jeju.datahub.agent.service.impl.filter.MinimaxResponseFilter;

/**
 * {@link AgentApiClient#checkChatProgress} — 세션 상세 <b>원문</b>으로 본 판정.
 *
 * <p>응답 모양은 2026-11-24 dev 실측을 그대로 옮겼다 — 처리 중에도
 * {@code content=""} + {@code tool_calls}(하위 Agent 위임) assistant 가 이미 있고, 최종 답변과 같은 {@code completion_id} 다.
 */
class AgentChatProgressTest {

    private static final String BASE_URL = "https://agent.example.test";
    private static final String AGENT_ID = "agent.0edd4421";
    private static final String TOKEN = "test-access-token";
    private static final String SID = "portal-6ec53ee2";
    private static final String DETAIL_URL = BASE_URL + "/v1/sessions/" + SID;
    private static final String QUESTION = "제주 공영주차장 운영 개선 방안을 설명해줘";
    private static final Instant SENT = Instant.parse("2026-11-24T04:59:13Z");

    private static final Map<String, AgentResponseFilter> FILTERS =
            Map.of("minimaxResponseFilter", new MinimaxResponseFilter());

    private record Fixture(AgentApiClient client, MockRestServiceServer server) {}

    private static Fixture fixture() {
        AgentProperties p = new AgentProperties();
        p.setBaseUrl(BASE_URL);
        p.setAgentId(AGENT_ID);
        p.setModel("minimax");
        RestClient.Builder b = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        return new Fixture(new AgentApiClient(b.build(), p, FILTERS), server);
    }

    private static final String USER = """
            {"role":"user","content":"%s","created_at":"2026-11-24T04:59:13.928182+00:00"}""".formatted(QUESTION);
    private static final String DELEGATE = """
            {"role":"assistant","content":"","completion_id":"chatcmpl-2192a6a1d8ac",
             "created_at":"2026-11-24T04:59:15.114504+00:00",
             "tool_calls":[{"id":"call_d1","type":"function","function":{"name":"delegate_to_mvp-policy-agent","arguments":"{}"}}]}""";
    private static final String FINAL = """
            {"role":"assistant","content":"10가지 방안을 설명합니다.","completion_id":"chatcmpl-2192a6a1d8ac",
             "created_at":"2026-11-24T04:59:42.150730+00:00"}""";

    private static String detail(String pendingApproval, String... messages) {
        return "{\"session_id\":\"" + SID + "\",\"state\":{},\"pending_approval\":" + pendingApproval
                + ",\"messages\":[" + String.join(",", messages) + "]}";
    }

    private ChatProgress check(String body, Anchor anchor) {
        Fixture f = fixture();
        f.server().expect(requestTo(DETAIL_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Agent-Id", AGENT_ID))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        ChatProgress p = f.client().checkChatProgress(TOKEN, SID, anchor);
        f.server().verify();
        return p;
    }

    private static Anchor question() {
        return Anchor.question(QUESTION, SENT);
    }

    @Test
    @DisplayName("처리 중(실측) — [user, assistant(tool_calls 위임)] → PENDING (답변 완료로 오판하지 않는다)")
    void delegatingAssistantIsPending() {
        assertThat(check(detail("null", USER, DELEGATE), question()).verdict()).isEqualTo(Verdict.PENDING);
    }

    @Test
    @DisplayName("완료(실측) — [user, assistant(위임), assistant(본문)] → ANSWERED · msgId = completion_id")
    void finalAnswerIsAnswered() {
        ChatProgress p = check(detail("null", USER, DELEGATE, FINAL), question());

        assertThat(p.verdict()).isEqualTo(Verdict.ANSWERED);
        assertThat(p.answer().getRole()).isEqualTo("assistant");
        assertThat(p.answer().getContent()).isEqualTo("10가지 방안을 설명합니다.");
        assertThat(p.answer().getMsgId()).isEqualTo("chatcmpl-2192a6a1d8ac");
    }

    @Test
    @DisplayName("질문만 저장 — [user] → PENDING")
    void onlyUserIsPending() {
        assertThat(check(detail("null", USER), question()).verdict()).isEqualTo(Verdict.PENDING);
    }

    @Test
    @DisplayName("세션 404(실측 Session not found.) → NOT_RECEIVED")
    void missingSessionIsNotReceived() {
        Fixture f = fixture();
        f.server().expect(requestTo(DETAIL_URL)).andRespond(withStatus(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_JSON).body("{\"detail\":\"Session not found.\"}"));

        assertThat(f.client().checkChatProgress(TOKEN, SID, question()).verdict()).isEqualTo(Verdict.NOT_RECEIVED);
    }

    @Test
    @DisplayName("이어쓰기 — 마지막 user 가 다른 내용(지난 턴) → NOT_RECEIVED")
    void lastUserDifferentIsNotReceived() {
        String old = "{\"role\":\"user\",\"content\":\"지난 질문\",\"created_at\":\"2026-11-24T04:50:00+00:00\"}";
        String oldAnswer = "{\"role\":\"assistant\",\"content\":\"지난 답\",\"completion_id\":\"chatcmpl-old\"}";

        assertThat(check(detail("null", old, oldAnswer), question()).verdict()).isEqualTo(Verdict.NOT_RECEIVED);
    }

    @Test
    @DisplayName("같은 내용이지만 보낸 시각 60초 이전 → 옛 질문 → NOT_RECEIVED")
    void sameContentButOldIsNotReceived() {
        String old = USER.replace("2026-11-24T04:59:13.928182+00:00", "2026-11-24T04:57:00+00:00");

        assertThat(check(detail("null", old, FINAL), question()).verdict()).isEqualTo(Verdict.NOT_RECEIVED);
    }

    @Test
    @DisplayName("승인 대기 — 마지막 assistant 의 tool_call 을 pending_approval 이 가리킨다 → TOOL_PENDING")
    void approvalWaitIsToolPending() {
        String ask = """
                {"role":"assistant","content":"","completion_id":"chatcmpl-x",
                 "tool_calls":[{"id":"call_540","function":{"name":"reports_generate_from_conversation"}}]}""";
        ChatProgress p = check(detail("{\"tool_call_id\":\"call_540\",\"actor\":\"reports_generate_from_conversation\"}",
                USER, ask), question());

        assertThat(p.verdict()).isEqualTo(Verdict.TOOL_PENDING);
        assertThat(p.toolCallIds()).containsExactly("call_540");
        assertThat(p.toolNames()).containsExactly("reports_generate_from_conversation");
    }

    @Test
    @DisplayName("필터가 본문을 다 지운 답 → AGENT_NO_ANSWER")
    void filteredEmptyAnswerIsNoAnswer() {
        String thinkOnly = "{\"role\":\"assistant\",\"content\":\"<think>추론</think>\",\"completion_id\":\"chatcmpl-t\"}";
        Fixture f = fixture();
        f.server().expect(requestTo(DETAIL_URL))
                .andRespond(withSuccess(detail("null", USER, thinkOnly), MediaType.APPLICATION_JSON));

        AgentApiException ex = catchThrowableOfType(AgentApiException.class,
                () -> f.client().checkChatProgress(TOKEN, SID, question()));

        assertThat(ex.getCode()).isEqualTo(Code.AGENT_NO_ANSWER);
    }

    @Test
    @DisplayName("도구 거절 기준 — pending_approval 이 아직 그 ID → NOT_RECEIVED(거절이 안 닿았다)")
    void rejectNotLanded() {
        String ask = "{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"call_540\",\"function\":{\"name\":\"r\"}}]}";

        assertThat(check(detail("{\"tool_call_id\":\"call_540\"}", USER, ask), Anchor.toolReject(List.of("call_540")))
                .verdict()).isEqualTo(Verdict.NOT_RECEIVED);
    }

    @Test
    @DisplayName("도구 거절 기준 — 승인 대기가 풀리고 뒤에 본문 답 → ANSWERED")
    void rejectAnswered() {
        String ask = "{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[{\"id\":\"call_540\",\"function\":{\"name\":\"r\"}}]}";
        String reply = "{\"role\":\"assistant\",\"content\":\"지금은 실행할 수 없습니다.\",\"completion_id\":\"chatcmpl-r\"}";

        ChatProgress p = check(detail("null", USER, ask, reply), Anchor.toolReject(List.of("call_540")));

        assertThat(p.verdict()).isEqualTo(Verdict.ANSWERED);
        assertThat(p.answer().getMsgId()).isEqualTo("chatcmpl-r");
    }
}
