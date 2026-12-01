package jeju.datahub.agent.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import jakarta.servlet.http.HttpSession;
import jeju.datahub.agent.service.AgentApiException;
import jeju.datahub.agent.service.AgentApiException.Code;
import jeju.datahub.agent.service.AgentApiException.FailureKind;
import jeju.datahub.agent.service.AgentProperties;
import jeju.datahub.agent.service.AgentTokenStore;
import jeju.datahub.agent.service.AgentToolCallPendingException;
import jeju.datahub.agent.service.AiMessageVO;

/**
 * {@link AgentChatSender} 단위 테스트 — 판정표를 케이스로 고정한다.
 *
 * <p>토큰 저장소·클라이언트는 목이다(HTTP 계약은 {@code AgentChatClientTest}·{@code AgentChatTransportTest} 가 진다).
 * 대기·시계는 가짜 — 대기 요청은 기록하고 시계만 그만큼 앞으로 민다(실제로 자지 않는다).
 */
class AgentChatSenderTest {

    private static final String SID = "portal-sender-test";
    private static final String QUESTION = "제주시 주차 민원 추이는?";

    /** 대기만큼 시계를 민다. */
    private static final class FakeTime extends Clock {
        Instant now = Instant.parse("2026-11-24T05:00:00Z");
        final List<Duration> sleeps = new ArrayList<>();
        boolean interrupt;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }

        boolean sleep(Duration d) {
            sleeps.add(d);
            now = now.plus(d);
            return !interrupt;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    private final AgentTokenStore store = mock(AgentTokenStore.class);
    private final AgentApiClient client = mock(AgentApiClient.class);
    private final AgentProperties props = new AgentProperties();
    private final FakeTime time = new FakeTime();
    private final HttpSession session = new MockHttpSession();
    private AgentChatSender sender;

    /** 전송 결과 큐 — 원소는 값을 돌려주거나 예외를 던진다. 호출마다 하나씩 꺼낸다. */
    private final Deque<Supplier<AiMessageVO>> sends = new ArrayDeque<>();
    private final List<String> sentTokens = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        sender = new AgentChatSender(store, client, props);
        sender.sleeper = time::sleep;
        sender.clock = time;
        when(store.canRefresh()).thenReturn(true);
        when(store.withTokenOnce(any(), any())).thenAnswer(inv ->
                ((Function<String, Object>) inv.getArgument(1)).apply("tok"));
        when(store.withToken(any(), any())).thenAnswer(inv ->
                ((Function<String, Object>) inv.getArgument(1)).apply("tok"));
        when(store.refreshAfterUnauthorized(any(), anyString())).thenReturn("tok2");
    }

    private Function<String, AiMessageVO> call() {
        return t -> {
            sentTokens.add(t);
            return sends.removeFirst().get();
        };
    }

    private void thenSend(AiMessageVO vo) {
        sends.add(() -> vo);
    }

    private void thenFail(Code code, FailureKind kind, Duration took) {
        sends.add(() -> {
            time.advance(took);
            throw new AgentApiException(code, kind);
        });
    }

    private void thenProgress(ChatProgress.Verdict... verdicts) {
        var stub = when(client.checkChatProgress(anyString(), eq(SID), any()));
        for (ChatProgress.Verdict v : verdicts) {
            ChatProgress p = v == ChatProgress.Verdict.ANSWERED
                    ? new ChatProgress(v, answer("회수된 답"), List.of(), List.of())
                    : v == ChatProgress.Verdict.TOOL_PENDING
                    ? new ChatProgress(v, null, List.of("call_1"), List.of("reports_generate"))
                    : ChatProgress.of(v);
            stub = stub.thenReturn(p);
        }
    }

    private static AiMessageVO answer(String content) {
        AiMessageVO vo = new AiMessageVO();
        vo.setRole("assistant");
        vo.setContent(content);
        return vo;
    }

    private AiMessageVO send() {
        return sender.send(session, SID, QUESTION, call());
    }

    private static final Duration FAST = Duration.ofMillis(300);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(120);

    // ------------------------------------------------------------------ 확인 경로 (5xx · 읽기 타임아웃)

    @Test
    @DisplayName("1. 5xx → 확인 ANSWERED: 재전송 없이 회수한 답을 돌려준다")
    void serverErrorThenAnswered() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        thenProgress(ChatProgress.Verdict.ANSWERED);

        AiMessageVO vo = send();

        assertThat(vo.getContent()).isEqualTo("회수된 답");
        assertThat(sentTokens).hasSize(1);
        assertThat(time.sleeps).isEmpty();
    }

    @Test
    @DisplayName("2. 읽기 타임아웃 → PENDING ×4 → ANSWERED: 전송 1 · 확인 5 · 5초 대기 4")
    void readTimeoutPollsUntilAnswered() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.READ_TIMEOUT, READ_TIMEOUT);
        thenProgress(ChatProgress.Verdict.PENDING, ChatProgress.Verdict.PENDING, ChatProgress.Verdict.PENDING,
                ChatProgress.Verdict.PENDING, ChatProgress.Verdict.ANSWERED);

        AiMessageVO vo = send();

        assertThat(vo.getContent()).isEqualTo("회수된 답");
        assertThat(sentTokens).hasSize(1);
        verify(client, times(5)).checkChatProgress(anyString(), eq(SID), any());
        assertThat(time.sleeps).hasSize(4).allMatch(d -> d.equals(Duration.ofSeconds(5)));
    }

    @Test
    @DisplayName("3. 읽기 타임아웃 → 상한(240s)까지 PENDING → 504 AGENT_ANSWER_PENDING · 재전송 없음")
    void readTimeoutPendingUntilBudget() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.READ_TIMEOUT, READ_TIMEOUT);
        when(client.checkChatProgress(anyString(), eq(SID), any()))
                .thenReturn(ChatProgress.of(ChatProgress.Verdict.PENDING));

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_ANSWER_PENDING);
        assertThat(((AgentApiException) thrown).httpStatus()).isEqualTo(504);
        // 새 대화면 프론트가 세션 ID 를 모른다 — 응답 본문에 실을 값이다.
        assertThat(((AgentApiException) thrown).getSessionId()).isEqualTo(SID);
        assertThat(sentTokens).hasSize(1);
        // 🔴 상한을 넘겨 확인하지 않는다 — 마지막 확인 시점 + 다음 확인 창(5s + 32s)이 240s 안이어야 했다
        assertThat(Duration.between(Instant.parse("2026-11-24T05:00:00Z"), time.now))
                .isLessThanOrEqualTo(Duration.ofSeconds(240));
    }

    @Test
    @DisplayName("4. 5xx → NOT_RECEIVED → 2초 뒤 재전송 → 성공: 전송 2")
    void serverErrorNotReceivedResends() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        thenSend(answer("두 번째 답"));
        thenProgress(ChatProgress.Verdict.NOT_RECEIVED);

        AiMessageVO vo = send();

        assertThat(vo.getContent()).isEqualTo("두 번째 답");
        assertThat(sentTokens).hasSize(2);
        assertThat(time.sleeps).containsExactly(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("5. 5xx → 상세 조회 실패 → 504 · 재전송하지 않는다(판정 불가 = 안전 쪽)")
    void checkFailureDoesNotResend() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        when(client.checkChatProgress(anyString(), eq(SID), any()))
                .thenThrow(new AgentApiException(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX));

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_ANSWER_PENDING);
        assertThat(sentTokens).hasSize(1);
    }

    @Test
    @DisplayName("6. 5xx → TOOL_PENDING → AgentToolCallPendingException(기존 자동 거절 흐름으로)")
    void toolPendingRaisesPendingException() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        thenProgress(ChatProgress.Verdict.TOOL_PENDING);

        Throwable thrown = catchThrowable(this::send);

        assertThat(thrown).isInstanceOf(AgentToolCallPendingException.class);
        assertThat(((AgentToolCallPendingException) thrown).getToolCallIds()).containsExactly("call_1");
        assertThat(sentTokens).hasSize(1);
    }

    @Test
    @DisplayName("7. 확인이 AGENT_NO_ANSWER(필터가 본문을 다 지움)면 그대로 던진다")
    void noAnswerFromCheckPropagates() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        when(client.checkChatProgress(anyString(), eq(SID), any()))
                .thenThrow(new AgentApiException(Code.AGENT_NO_ANSWER));

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_NO_ANSWER);
    }

    // ------------------------------------------------------------------ 바로 재전송 (401 · 연결 실패)

    @Test
    @DisplayName("8. 401 → 2초 뒤 갱신 → 확인 없이 재전송 → 성공: 전송 2 · 갱신 1 · 확인 0")
    void unauthorizedRefreshesAndResends() {
        thenFail(Code.AGENT_UNAUTHORIZED, FailureKind.OTHER, FAST);
        thenSend(answer("갱신 뒤 답"));

        AiMessageVO vo = send();

        assertThat(vo.getContent()).isEqualTo("갱신 뒤 답");
        assertThat(sentTokens).hasSize(2);
        verify(store, times(1)).refreshAfterUnauthorized(session, "tok");
        verify(client, never()).checkChatProgress(anyString(), anyString(), any());
        assertThat(time.sleeps).containsExactly(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("9. 연결 실패 ×3 → 재전송 2회 뒤 그대로 502 · 확인 0")
    void connectFailuresExhaustRetries() {
        for (int i = 0; i < 3; i++) {
            thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.CONNECT, FAST);
        }

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_UPSTREAM_ERROR);
        assertThat(sentTokens).hasSize(3);
        assertThat(time.sleeps).hasSize(2);
        verify(client, never()).checkChatProgress(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("10. 합산 예산 — 401 → 연결 실패 → 401: 전송 3 후 401 그대로")
    void mixedReasonsShareBudget() {
        thenFail(Code.AGENT_UNAUTHORIZED, FailureKind.OTHER, FAST);
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.CONNECT, FAST);
        thenFail(Code.AGENT_UNAUTHORIZED, FailureKind.OTHER, FAST);

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_UNAUTHORIZED);
        assertThat(sentTokens).hasSize(3);
    }

    @Test
    @DisplayName("11. 401 + 갱신 수단 없음 → 재시도하지 않는다(종전 동작)")
    void unauthorizedWithoutRefresherNotRetried() {
        when(store.canRefresh()).thenReturn(false);
        thenFail(Code.AGENT_UNAUTHORIZED, FailureKind.OTHER, FAST);

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_UNAUTHORIZED);
        assertThat(sentTokens).hasSize(1);
    }

    @Test
    @DisplayName("12. 401 뒤 갱신 실패(503) → 재시도 중단")
    void refreshFailureStops() {
        thenFail(Code.AGENT_UNAUTHORIZED, FailureKind.OTHER, FAST);
        when(store.refreshAfterUnauthorized(any(), anyString()))
                .thenThrow(new AgentApiException(Code.AGENT_TOKEN_UNAVAILABLE));

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_TOKEN_UNAVAILABLE);
        assertThat(sentTokens).hasSize(1);
    }

    // ------------------------------------------------------------------ 재시도 대상 아님 · 예산 · 인터럽트

    @Test
    @DisplayName("13. AGENT_NO_ANSWER · AGENT_BAD_REQUEST · 파싱 실패(OTHER) → 전송 1 · 확인 0")
    void nonRetryableFailures() {
        for (AgentApiException e : List.of(new AgentApiException(Code.AGENT_NO_ANSWER),
                new AgentApiException(Code.AGENT_BAD_REQUEST),
                new AgentApiException(Code.AGENT_UPSTREAM_ERROR, FailureKind.OTHER))) {
            sends.clear();
            sentTokens.clear();
            sends.add(() -> { throw e; });

            Throwable thrown = catchThrowable(this::send);

            assertThat(thrown).isSameAs(e);
            assertThat(sentTokens).hasSize(1);
        }
        verify(client, never()).checkChatProgress(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("14. 첫 호출이 120s 읽기 타임아웃 + NOT_RECEIVED → 남은 시간이 한 번의 전송 한도보다 작아 재전송하지 않는다")
    void budgetBlocksSlowResend() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.READ_TIMEOUT, READ_TIMEOUT);
        thenProgress(ChatProgress.Verdict.NOT_RECEIVED);

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_UPSTREAM_ERROR);
        assertThat(sentTokens).hasSize(1);
    }

    @Test
    @DisplayName("15. 대기 중 인터럽트 → 재시도 중단")
    void interruptStops() {
        time.interrupt = true;
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.CONNECT, FAST);

        Throwable thrown = catchThrowable(this::send);

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_UPSTREAM_ERROR);
        assertThat(sentTokens).hasSize(1);
    }

    @Test
    @DisplayName("16. max-retries=0 → 종전 withToken 으로 돌아간다(되돌림 스위치)")
    void zeroRetriesFallsBackToWithToken() {
        props.getChatRetry().setMaxRetries(0);
        thenSend(answer("종전 경로"));

        AiMessageVO vo = send();

        assertThat(vo.getContent()).isEqualTo("종전 경로");
        verify(store, times(1)).withToken(any(), any());
        verify(store, never()).withTokenOnce(any(), any());
    }

    @Test
    @DisplayName("17. 도구 거절 경로도 같은 판정 — 5xx → ANSWERED 면 회수한 답")
    void rejectUsesSameJudgement() {
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        thenProgress(ChatProgress.Verdict.ANSWERED);

        AiMessageVO vo = sender.reject(session, SID, List.of("call_1"), null, call());

        assertThat(vo.getContent()).isEqualTo("회수된 답");
        assertThat(sentTokens).hasSize(1);
    }

    @Test
    @DisplayName("18. 도구 거절은 질문의 시작 시각을 이어 쓴다 — 230s 전에 시작했으면 PENDING 재확인 없이 바로 504")
    void rejectSharesDeadlineWithQuestion() {
        Instant questionStarted = time.now.minus(Duration.ofSeconds(230));
        thenFail(Code.AGENT_UPSTREAM_ERROR, FailureKind.UPSTREAM_5XX, FAST);
        thenProgress(ChatProgress.Verdict.PENDING);

        Throwable thrown = catchThrowable(
                () -> sender.reject(session, SID, List.of("call_1"), questionStarted, call()));

        assertThat(((AgentApiException) thrown).getCode()).isEqualTo(Code.AGENT_ANSWER_PENDING);
        assertThat(time.sleeps).isEmpty();
        verify(client, times(1)).checkChatProgress(anyString(), eq(SID), any());
    }
}
