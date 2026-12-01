package jeju.datahub.agent.service.impl;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jeju.datahub.agent.service.AiReportBlockVO;
import jeju.datahub.agent.service.AiReportHtmlSanitizer;

/**
 * assistant 답변에서 HTML 보고서 영역을 떼어 내는 추출기 (새니타이즈 포함).
 *
 * <p>보고서 영역 = <b>줄 첫머리</b>(앞 공백 허용)의 {@code <!DOCTYPE html} 또는 {@code <html} 부터 그 뒤 첫
 * {@code </html>} 까지다(대소문자 무시). 바로 앞 줄의 {@code ```html} 여는 펜스로 감쌌으면 닫는 펜스까지 영역이다.
 * 이 클래스는 영역마다 {@code content} 를 자리표시 {@code [[AI_REPORT:{n}]]}(n = 0부터)로 바꾸고, 떼어 낸 HTML 을
 * {@link AiReportBlockVO} 로 따로 돌려준다.
 *
 * <p><b>시작·끝 마커({@code html_report_start_/end_{UUID}}) 방식은 폐지됐다.</b> Agent 가 마커를
 * 보내지 않으며 인식 코드도 걷었다(운영 전이라 마커가 박힌 과거 대화를 지키지 않았다 — dev 의 옛 대화는 마커째 보인다).
 *
 * <p>🔴 <b>줄 첫머리로 묶은 이유</b> — 문장 속 {@code `<html>`} 언급까지 시작으로 보면 {@code </html>} 이 없어
 * 그 뒤 답변 전부가 미완성(PENDING) 영역으로 삼켜진다. {@code <table>}·{@code <p>} 같은 일반 태그는 보고서가 아니다.
 * ⚠️ 사용자가 HTML 예시 코드를 요청해 완전한 문서가 오면 그것도 보고서 카드가 된다(알고 받아들인 대가).
 *
 * <p>🔴 <b>모델 필터({@code AgentResponseFilter})가 아니다</b> — 모델과 무관한 우리 표시 규칙이라
 * 모델 필터 <b>다음</b> 단계에서 돈다. 필터에 넣으면 모델을 바꿀 때 함께 빠진다.
 *
 * <p>🔴 <b>{@code html} 은 새니타이즈된 값이다</b> — 처리 순서는 제목 추출(원문) →
 * {@link AiReportHtmlSanitizer}. 제목을 새니타이즈 <b>전</b>에 뽑는 이유는 {@code <title>} 이 {@code <head>} 안에 있어
 * 새니타이즈 뒤에는 사라지기 때문이다.
 *
 * <p>상태가 없는 일반 클래스다(빈이 아니다). 호출부가 {@code new} 로 들고 있는다.
 *
 * <ul>
 *   <li>제목: {@code <title>} → 첫 {@code <h1>} 의 텍스트 → {@code AI 보고서_{yyyyMMdd_HHmm}}, 256자 절단.</li>
 *   <li>크기: 영역 1건이 UTF-8 1MB 를 넘으면 추출하지 않고 원문을 그대로 두며 WARN 1줄.</li>
 *   <li>미완성: 시작만 있고 {@code </html>} 이 없으면 시작부터 끝까지를 자리표시로 바꾸고
 *       {@code stts=PENDING}({@code title}·{@code html} null). {@code TRUNCATED} 판정은 이 클래스가 하지 않는다.</li>
 * </ul>
 */
public class AgentReportExtractor {

    // 레포 관례 — @Slf4j 가 아니라 LoggerFactory 로 선언한다
    private static final Logger log = LoggerFactory.getLogger(AgentReportExtractor.class);

    /** 영역 1건 크기 상한 — UTF-8 바이트 기준 1MB. */
    static final int MAX_BLOCK_BYTES = 1024 * 1024;

    /** 제목 최대 길이 — {@code rptp_nm VARCHAR(256)}. */
    static final int MAX_TITLE_LEN = 256;

    /** 제목이 없을 때의 접두. */
    static final String DEFAULT_TITLE_PREFIX = "AI 보고서_";

    private static final DateTimeFormatter DEFAULT_TITLE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmm");

    private static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    /** 시작 매치의 여는 펜스 그룹 번호(없으면 null). */
    private static final int FENCE_GROUP = 1;

    /** 시작 매치의 문서 토큰 그룹 번호 — 보고서 본문은 여기부터(펜스 제외). */
    private static final int DOC_GROUP = 2;

    /** 문서 시작 — 줄 첫머리의 {@code <!DOCTYPE html} 또는 {@code <html}({@code <htmlx>} 제외), 앞 줄 여는 펜스 선택. */
    private static final Pattern HTML_START = Pattern.compile(
            "(?im)^[ \\t]*(```[A-Za-z0-9_-]*[ \\t]*\\R[ \\t]*)?(<!DOCTYPE\\s+html|<html(?=[\\s>]))");

    /** 문서 끝 — 시작 뒤 첫 {@code </html>}. */
    private static final Pattern HTML_END = Pattern.compile("(?i)</html\\s*>");

    /** {@code </html>} 바로 뒤의 닫는 펜스 — 펜스로 연 문서일 때만 본다. */
    private static final Pattern FENCE_CLOSE = Pattern.compile("[ \\t]*\\R?[ \\t]*```");

    /** 추출 결과 — 자리표시로 바뀐 본문 + 떼어 낸 영역 목록(순번 순). */
    public record Extracted(String content, List<AiReportBlockVO> reports) {}

    private final Clock clock;

    public AgentReportExtractor() {
        this(Clock.system(ZONE));
    }

    /** 테스트 시임 — 기본 제목의 시각을 고정한다. */
    AgentReportExtractor(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 자리표시 문자열 — {@code [[AI_REPORT:{n}]]}. */
    static String placeholder(int idx) {
        return "[[AI_REPORT:" + idx + "]]";
    }

    /**
     * 모델 필터를 거친 {@code content} 에서 보고서 영역을 떼어 낸다.
     *
     * @param content 필터 결과 문자열(null 이면 그대로 돌려준다)
     * @return 자리표시로 바뀐 본문과 영역 목록. 영역이 없으면 원문 그대로 + 빈 목록
     */
    public Extracted extract(String content) {
        if (content == null) {
            return new Extracted(null, List.of());
        }
        Matcher start = HTML_START.matcher(content);
        if (!start.find()) {
            return new Extracted(content, List.of());
        }

        List<AiReportBlockVO> reports = new ArrayList<>();
        StringBuilder out = new StringBuilder(content.length());
        Matcher end = HTML_END.matcher(content);
        int pos = 0;
        do {
            out.append(content, pos, start.start());

            if (!end.find(start.end())) {
                // </html> 이 없으면 시작부터 끝까지를 미완성 영역으로 본다
                out.append(placeholder(reports.size()));
                reports.add(new AiReportBlockVO(reports.size(), null, null, AiReportBlockVO.STTS_PENDING));
                pos = content.length();
                break;
            }

            String html = content.substring(start.start(DOC_GROUP), end.end());
            int regionEnd = end.end();
            if (start.group(FENCE_GROUP) != null) {
                Matcher fc = FENCE_CLOSE.matcher(content).region(regionEnd, content.length());
                if (fc.lookingAt()) {
                    regionEnd = fc.end();
                }
            }

            int bytes = html.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_BLOCK_BYTES) {
                // 추출하지 않고 원문 유지. 🔒 본문은 로그에 남기지 않는다
                log.warn("[agent-report] 보고서 영역이 상한을 넘어 추출하지 않는다 — bytes={} limit={}",
                        bytes, MAX_BLOCK_BYTES);
                out.append(content, start.start(), regionEnd);
            } else {
                int idx = reports.size();
                String title = extractTitle(html); // 🔴 새니타이즈 전 원문에서 — <title> 은 새니타이즈 뒤 사라진다
                reports.add(new AiReportBlockVO(idx, title, AiReportHtmlSanitizer.sanitize(html),
                        AiReportBlockVO.STTS_DONE));
                out.append(placeholder(idx));
            }
            pos = regionEnd;
        } while (pos < content.length() && start.find(pos));

        out.append(content, pos, content.length());
        return new Extracted(out.toString(), List.copyOf(reports));
    }

    /** {@code <title>} → 첫 {@code <h1>} → {@code AI 보고서_{yyyyMMdd_HHmm}}, 256자 절단. */
    String extractTitle(String html) {
        Document doc = Jsoup.parse(html);
        String title = doc.title().strip();
        if (title.isEmpty()) {
            Element h1 = doc.selectFirst("h1");
            title = h1 == null ? "" : h1.text().strip();
        }
        if (title.isEmpty()) {
            title = DEFAULT_TITLE_PREFIX + LocalDateTime.now(clock.withZone(ZONE)).format(DEFAULT_TITLE_FMT);
        }
        return truncate(title, MAX_TITLE_LEN);
    }

    /** 코드포인트 기준으로 자른다 — 서로게이트 쌍을 반으로 가르지 않는다. */
    private static String truncate(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }
}
