package jeju.datahub.agent.service.impl;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpSession;
import jeju.datahub.agent.service.AgentApiException;
import jeju.datahub.agent.service.AgentApiException.Code;
import jeju.datahub.agent.service.AgentApiException.FailureKind;
import jeju.datahub.agent.service.AgentProperties;
import jeju.datahub.agent.service.AgentTokenStore;
import jeju.datahub.agent.service.AgentToolCallPendingException;
import jeju.datahub.agent.service.AiMessageVO;
import jeju.datahub.agent.service.RetryPolicy;
import jeju.datahub.agent.service.Sleeper;

/**
 * AI 챗 전송의 <b>확인 후 재시도</b>. 질문 전송과 도구 거절이 모두 이 한 곳을 지난다.
 *
 * <h2>판정표</h2>
 * <table>
 *   <tr><th>실패</th><th>처리</th></tr>
 *   <tr><td>401 (갱신 수단 있음)</td><td>2s 뒤 갱신 → 확인 없이 재전송 — 401 은 처리 전 거절이다(실측: 질문 미저장)</td></tr>
 *   <tr><td>연결 실패·연결 타임아웃</td><td>2s 뒤 재전송 — 요청이 나가지 않았다</td></tr>
 *   <tr><td>5xx · 읽기 타임아웃</td><td>세션 상세로 확인 → 답 있음: 그 답 · 승인 대기: 자동 거절 흐름 · 준비 중: 5s 간격 재확인
 *       (상한까지) · 안 닿음: 2s 뒤 재전송 · 확인 불가: 504 {@code AGENT_ANSWER_PENDING}</td></tr>
 *   <tr><td>그 밖</td><td>그대로 던진다</td></tr>
 * </table>
 *
 * <ul>
 *   <li>🔴 <b>재전송은 합산 {@code max-retries}(기본 2)회</b>다 — 사유가 섞여도 총합이다.</li>
 *   <li>🔴 <b>전체 상한 {@code total-budget-ms}(240s)</b> — 재전송은 남은 시간이 한 번의 전송 한도
 *       ({@code chat-timeout-ms} + connect + 대기)보다 클 때만, 재확인은 상세 한도 + 간격보다 클 때만 한다.
 *       그래서 첫 호출이 120s 읽기 타임아웃이면 재전송 없이 확인만 한다.</li>
 *   <li>🔴 전송에 {@link AgentTokenStore#withToken} 을 쓰지 않는다({@code withTokenOnce}) — 401 재시도가 두 겹이 된다.
 *       확인 조회는 {@code withToken} 이다(GET 이라 401 1회 재시도가 안전하다).</li>
 *   <li>🔴 대기는 세션 뮤텍스 밖이다(잠금은 갱신 왕복 동안만 {@code AgentTokenStore} 안에서 잡힌다).</li>
 *   <li>{@code max-retries=0} 이면 종전 동작({@code withToken} — 401 1회 재시도만)으로 돌아간다(되돌림 스위치).</li>
 * </ul>
 */
@Component
public class AgentChatSender {

    // 레포 관례 — @Slf4j 가 아니라 LoggerFactory 로 선언한다
    private static final Logger log = LoggerFactory.getLogger(AgentChatSender.class);

    private final AgentTokenStore tokenStore;
    private final AgentApiClient client;
    private final AgentProperties props;

    /** 🔴 테스트 시임(package-private) — 실제로 자지 않게 갈아끼운다. */
    Sleeper sleeper = Sleeper.THREAD;
    /** 🔴 테스트 시임(package-private) — 상한 판정용 시계. */
    Clock clock = Clock.systemUTC();

    public AgentChatSender(AgentTokenStore tokenStore, AgentApiClient client, AgentProperties props) {
        this.tokenStore = tokenStore;
        this.client = client;
        this.props = props;
    }

    private enum Reason { UNAUTHORIZED, CONNECT, CHECK, NONE }

    /**
     * 질문 전송.
     *
     * @param call 토큰을 받아 실제로 한 번 보내는 함수(컨트롤러가 진단 로그와 함께 넘긴다)
     * @throws AgentToolCallPendingException 답 없이 도구 승인 대기만 왔다 — 컨트롤러가 {@link #reject} 로 넘긴다
     */
    public AiMessageVO send(HttpSession session, String sessionId, String message,
                            Function<String, AiMessageVO> call) {
        return send(session, sessionId, message, null, call);
    }

    /**
     * @param startedAt 요청 시작 시각 — 전체 상한의 기준. 🔴 같은 요청의 도구 거절에도 <b>같은 값</b>을 넘긴다
     *                  (따로 잡으면 질문 240s + 거절 240s 로 프론트 245s 를 넘는다). null 이면 지금.
     */
    public AiMessageVO send(HttpSession session, String sessionId, String message, Instant startedAt,
                            Function<String, AiMessageVO> call) {
        Instant start = startedAt == null ? clock.instant() : startedAt;
        return run(session, sessionId, ChatProgress.Anchor.question(message, start), start, call);
    }

    /**
     * 도구 거절 — 재전송 횟수는 질문과 <b>별도</b>지만, 🔴 시간 상한은 <b>같은 요청의 {@code startedAt} 기준</b>이다.
     * 🔴 질문 람다와 합치지 않는다(질문이 다시 나간다).
     */
    public AiMessageVO reject(HttpSession session, String sessionId, List<String> toolCallIds, Instant startedAt,
                              Function<String, AiMessageVO> call) {
        Instant start = startedAt == null ? clock.instant() : startedAt;
        return run(session, sessionId, ChatProgress.Anchor.toolReject(toolCallIds), start, call);
    }

    /** 시작 시각 — 컨트롤러가 질문·거절에 같은 값을 넘기려고 쓴다(테스트 시계와 맞추기 위해 여기서 읽는다). */
    public Instant now() {
        return clock.instant();
    }

    private AiMessageVO run(HttpSession session, String sessionId, ChatProgress.Anchor anchor, Instant startedAt,
                            Function<String, AiMessageVO> call) {
        AgentProperties.ChatRetry cfg = props.getChatRetry();
        RetryPolicy policy = cfg.policy();
        if (policy.maxRetries() == 0) {
            return tokenStore.withToken(session, call);   // 되돌림 스위치 — 종전 동작
        }
        Instant deadline = startedAt.plusMillis(cfg.getTotalBudgetMs());
        Duration sendWindow = Duration.ofMillis(props.getChatTimeoutMs() + props.getConnectTimeoutMs())
                .plus(policy.delay());

        int resends = 0;
        while (true) {
            AtomicReference<String> used = new AtomicReference<>();
            try {
                return tokenStore.withTokenOnce(session, t -> {
                    used.set(t);
                    return call.apply(t);
                });
            } catch (AgentApiException e) {
                Reason reason = reasonOf(e);
                if (reason == Reason.NONE) {
                    throw e;
                }
                if (reason == Reason.CHECK) {
                    AiMessageVO answer = verify(session, sessionId, anchor, deadline, cfg);
                    if (answer != null) {
                        return answer;
                    }
                    // null = NOT_RECEIVED — 업스트림에 안 닿았다 → 아래 재전송 판단으로
                }
                if (resends >= policy.maxRetries()) {
                    log.warn("[agent-api] chat retry exhausted sid={} resends={} reason={}", sessionId, resends, reason);
                    throw e;
                }
                if (remaining(deadline).compareTo(sendWindow) < 0) {
                    log.warn("[agent-api] chat retry skipped (budget) sid={} reason={} remainingMs={}",
                            sessionId, reason, remaining(deadline).toMillis());
                    throw e;
                }
                resends++;
                log.warn("[agent-api] chat retry sid={} resend={}/{} reason={}", sessionId, resends,
                        policy.maxRetries(), reason);
                if (!sleeper.sleep(policy.delay())) {
                    throw e;
                }
                if (reason == Reason.UNAUTHORIZED) {
                    tokenStore.refreshAfterUnauthorized(session, used.get());   // 실패 = 503, 재시도 중단
                }
            }
        }
    }

    private Reason reasonOf(AgentApiException e) {
        if (e.getCode() == Code.AGENT_UNAUTHORIZED) {
            return tokenStore.canRefresh() ? Reason.UNAUTHORIZED : Reason.NONE;
        }
        if (e.getCode() != Code.AGENT_UPSTREAM_ERROR) {
            return Reason.NONE;
        }
        FailureKind kind = e.getFailureKind();
        if (kind == FailureKind.CONNECT) {
            return Reason.CONNECT;
        }
        if (kind == FailureKind.UPSTREAM_5XX || kind == FailureKind.READ_TIMEOUT) {
            return Reason.CHECK;
        }
        return Reason.NONE;
    }

    /**
     * 세션 상세로 확인한다.
     *
     * @return 답이 있으면 그 답, 안 닿았으면 {@code null}(재전송 판단으로)
     * @throws AgentToolCallPendingException 도구 승인 대기
     * @throws AgentApiException             504 {@code AGENT_ANSWER_PENDING}(준비 중인 채 상한 · 확인 불가) · {@code AGENT_NO_ANSWER}
     */
    private AiMessageVO verify(HttpSession session, String sessionId, ChatProgress.Anchor anchor,
                               Instant deadline, AgentProperties.ChatRetry cfg) {
        Duration poll = Duration.ofMillis(cfg.getPendingPollIntervalMs());
        Duration checkWindow = Duration.ofMillis(props.getDetailReadTimeoutMs() + props.getConnectTimeoutMs());
        int checks = 0;
        while (true) {
            ChatProgress p = check(session, sessionId, anchor);
            checks++;
            log.warn("[agent-api] chat check sid={} check={} verdict={}", sessionId, checks,
                    p == null ? "UNKNOWN" : p.verdict());
            if (p == null) {
                throw AgentApiException.answerPending(sessionId);   // 확인 불가 — 안전 쪽: 다시 보내지 않는다
            }
            switch (p.verdict()) {
                case ANSWERED:
                    return p.answer();
                case TOOL_PENDING:
                    throw new AgentToolCallPendingException(p.toolCallIds(), p.toolNames());
                case NOT_RECEIVED:
                    return null;
                case PENDING:
                default:
                    break;
            }
            if (remaining(deadline).compareTo(poll.plus(checkWindow)) < 0 || !sleeper.sleep(poll)) {
                throw AgentApiException.answerPending(sessionId);
            }
        }
    }

    /** @return 판정. 확인 자체가 실패하면 {@code null}. 🔴 {@code AGENT_NO_ANSWER} 는 확정 판정이라 그대로 던진다. */
    private ChatProgress check(HttpSession session, String sessionId, ChatProgress.Anchor anchor) {
        try {
            return tokenStore.withToken(session, t -> client.checkChatProgress(t, sessionId, anchor));
        } catch (AgentApiException e) {
            if (e.getCode() == Code.AGENT_NO_ANSWER) {
                throw e;
            }
            log.warn("[agent-api] chat check failed sid={} code={}", sessionId, e.getCode());
            return null;
        }
    }

    private Duration remaining(Instant deadline) {
        Duration d = Duration.between(clock.instant(), deadline);
        return d.isNegative() ? Duration.ZERO : d;
    }
}
