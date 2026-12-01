package jeju.datahub.agent.service;

import java.time.Duration;

/**
 * 재시도 사이 대기. 테스트가 실제로 자지 않고 호출만 세도록 갈아끼우는 시임이다.
 *
 * <p>🔴 인터럽트되면 <b>플래그를 복원하고 {@code false}</b> 를 돌려준다 — 호출부는 재시도를 멈추고
 * 원래 실패를 그대로 던진다(종료 중인 스레드가 외부 호출을 계속하지 않게).
 */
@FunctionalInterface
public interface Sleeper {

    /** @return 다 잤으면 {@code true}, 인터럽트로 깼으면 {@code false}(인터럽트 플래그는 다시 세워 둔다) */
    boolean sleep(Duration duration);

    /** 운영 구현 — {@link Thread#sleep(long)}. */
    Sleeper THREAD = duration -> {
        if (duration.isZero() || duration.isNegative()) {
            return !Thread.currentThread().isInterrupted();
        }
        try {
            Thread.sleep(duration.toMillis());   // Java 17 — Thread.sleep(Duration) 은 19+
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    };
}
