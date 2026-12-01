package jeju.datahub.agent.service.impl;

import java.time.Instant;
import java.util.List;

import jeju.datahub.agent.service.AiMessageVO;

/**
 * 전송이 5xx·읽기 타임아웃으로 끝났을 때 세션 상세로 본 "업스트림이 어디까지 했나" 판정.
 *
 * <p>판정표는 {@code AgentChatSender} 의 "판정표" 와 같다.
 * 🔴 "답변 있음" 은 <b>기준 메시지 뒤 마지막 메시지가 {@code content} 가 있고 {@code tool_calls} 가 없는 assistant</b>
 * 일 때만이다 — 처리 중에도 {@code content=""} + {@code tool_calls}(하위 Agent 위임) assistant 가 이미 생긴다
 * (2026-11-24 실측).
 *
 * @param verdict     판정
 * @param answer      {@code ANSWERED} 일 때만 — 상세 조회와 같은 변환(필터 → 보고서 추출 → 거절 문구)을 거친 답변
 * @param toolCallIds {@code TOOL_PENDING} 일 때만 — 승인 대기 중인 호출 ID
 * @param toolNames   {@code TOOL_PENDING} 일 때만 — 로그용 도구 이름
 */
public record ChatProgress(Verdict verdict, AiMessageVO answer, List<String> toolCallIds, List<String> toolNames) {

    public enum Verdict {
        /** 답이 이미 있다 — 다시 보내지 않고 그 답을 돌려준다. */
        ANSWERED,
        /** 도구 승인 대기 — 기존 자동 거절 흐름으로 넘긴다. */
        TOOL_PENDING,
        /** 받았고 처리 중이다 — 다시 보내지 않고 기다렸다 다시 본다. */
        PENDING,
        /** 업스트림에 안 닿았다(세션 404 · 기준 메시지 없음) — 다시 보내도 된다. */
        NOT_RECEIVED
    }

    static ChatProgress of(Verdict verdict) {
        return new ChatProgress(verdict, null, List.of(), List.of());
    }

    /**
     * 판정의 기준 메시지 — "내가 보낸 것" 을 세션에서 찾는 단서.
     *
     * <ul>
     *   <li>질문 전송: <b>마지막 user 메시지</b>의 {@code content} 가 같고 {@code created_at} 이
     *       {@code sentAfter − 60s} 이후면 내 질문이다(user 메시지에는 ID 가 없다 · 업스트림 시계 차 여유).
     *       ⚠️ 같은 내용을 60초 안에 연달아 보내면 앞 것을 내 것으로 볼 수 있다(알고 받아들인 한계).</li>
     *   <li>도구 거절: {@code tool_calls} 에 그 ID 가 있는 assistant — 거절({@code role=tool})은 상세에 남지 않는다.
     *       {@code pending_approval} 이 아직 그 ID 를 가리키면 거절이 닿지 않은 것이다.</li>
     * </ul>
     */
    public record Anchor(String userContent, Instant sentAfter, List<String> toolCallIds) {

        public static Anchor question(String content, Instant sentAfter) {
            return new Anchor(content, sentAfter, List.of());
        }

        public static Anchor toolReject(List<String> toolCallIds) {
            return new Anchor(null, null, List.copyOf(toolCallIds));
        }

        boolean isToolReject() {
            return userContent == null;
        }
    }
}
