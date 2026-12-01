package jeju.datahub.agent.service;

import java.time.Duration;

/**
 * 재시도 정책 — "최대 몇 번 더, 사이에 얼마나 쉬나" 두 값뿐인 불변 값이다.
 *
 * <p>🔴 <b>무엇을 재시도할지는 여기서 정하지 않는다</b> — 판정은 호출부(교환 클라이언트·챗 전송기)의 몫이다.
 * 이 값은 횟수·간격만 나른다.
 *
 * <p>{@code auth} 쪽({@code DhubTokenExchangeClient})도 이 타입을 쓴다 — 🔴 방향은 {@code auth → agent} 뿐이다
 * ({@code agent} 는 {@code auth} 를 import 하지 않는다).
 *
 * @param maxRetries 첫 시도 뒤 <b>추가</b> 시도 횟수. 0 이면 재시도 없음
 * @param delay      시도 사이 대기
 */
public record RetryPolicy(int maxRetries, Duration delay) {

    public RetryPolicy {
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries 는 0 이상이어야 한다: " + maxRetries);
        }
        if (delay == null || delay.isNegative()) {
            throw new IllegalArgumentException("delay 는 0 이상이어야 한다: " + delay);
        }
    }

    /** 재시도 없음 — 종전 동작. */
    public static RetryPolicy none() {
        return new RetryPolicy(0, Duration.ZERO);
    }

    /** 설정 값(ms)에서 만든다. */
    public static RetryPolicy of(int maxRetries, long delayMs) {
        return new RetryPolicy(maxRetries, Duration.ofMillis(delayMs));
    }
}
