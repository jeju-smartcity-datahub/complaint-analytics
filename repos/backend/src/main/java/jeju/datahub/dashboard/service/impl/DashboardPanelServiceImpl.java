package jeju.datahub.dashboard.service.impl;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.egovframe.rte.fdl.cmmn.EgovAbstractServiceImpl;
import org.springframework.stereotype.Service;

import jeju.datahub.analysis.service.HotspotAnalysisRequest;
import jeju.datahub.analysis.service.HotspotAnalysisResultVO;
import jeju.datahub.analysis.service.HotspotAnalysisService;
import jeju.datahub.analysis.service.HotspotZoneVO;
import jeju.datahub.dashboard.service.AnalysisVO;
import jeju.datahub.dashboard.service.CvlcptLoadDtVO;
import jeju.datahub.dashboard.service.DashboardPanelService;
import jeju.datahub.dashboard.service.DataFreshnessItemVO;
import jeju.datahub.dashboard.service.DataFreshnessVO;
import jeju.datahub.dashboard.service.HotspotVO;
import jeju.datahub.dashboard.service.ReportVO;
import jeju.datahub.dashboard.service.SuggestionVO;
import lombok.RequiredArgsConstructor;

/**
 * 대시보드 하단/집중구역 카드 서비스 구현체. 전자정부 {@link EgovAbstractServiceImpl} 상속.
 *
 * <p>카드 4종 중 <b>집중구역만</b> 성격이 다르다 — 나머지 3종(분석·리포트·AI 추천)은 단순 조회
 * 위임이지만(로직은 SQL 에 있음), 집중구역은 {@link HotspotAnalysisService} 에 위임하는
 * <b>실시간 군집 분석</b>이다. 자세한 근거는 {@link #getHotspots(int, String)} 참고.
 */
@Service
@RequiredArgsConstructor
public class DashboardPanelServiceImpl extends EgovAbstractServiceImpl implements DashboardPanelService {

    /**
     * 집중구역 카드의 분석 기간(개월). 2026-11-19 — 집중구역 메뉴의 {@code 최근3개월} 과 <b>같은 구간</b>이다:
     * {@code [어제 - 3개월, 어제]}(같은 날 · 대상 월 말일로 clamp — 프론트 {@code recentMonthsUntilYesterday} 와 같다).
     * 같은 날 1개월 → 3개월로 늘렸다(사용자 요청).
     * 대시보드 조회단위(어제/주간/월간)와는 <b>무관하게 고정</b>이다 — 이유는 {@link #getHotspots(int, String)}.
     *
     * <p>종전의 "기준일 = 최신 민원 발생일 · 30일" 은 폐기했다 — 수집이 밀리면 카드에는 결과가
     * 나오는데 메뉴의 같은 {@code 최근1개월} 은 비어 두 화면이 어긋났다(사용자 결정).
     */
    private static final int HOTSPOT_PERIOD_MONTHS = 3;

    /** 분석 서비스의 기간 파라미터 형식(YYYYMMDD). */
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("uuuuMMdd");

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    /**
     * 화면에 세우는 데이터 5종. 🔴 순서가 곧 툴팁 표의 행 순서다.
     *
     * <p>🔴 {@code srcPath} 가 있으면 그 경로 민원의 최신 {@code load_dt} 가, 없으면 {@code jobNm} 배치의
     * 마지막 성공 실행 시각이 기준일이다. {@code srcPath} 는 {@code tb_cvlcpt.src_path} 원문과
     * <b>정확히 일치</b>해야 한다(120만덕콜센터의 원문은 {@code 120 상담} 이다).
     *
     * <p>🔴 {@code riskAlertJudgeJob}·{@code reportAutoCrtJob} 은 넣지 않는다 — 외부 원천을
     * 수집하는 잡이 아니라 우리 데이터를 가공하는 잡이다.
     */
    // 🔴 이름을 `DataSource` 로 짓지 않는다 — Spring 앱에서 `javax.sql.DataSource` 와 읽는 사람이 헷갈린다.
    private record FreshnessSource(String jobNm, String dataNm, String srcPath) {}

    private static final List<FreshnessSource> SOURCES = List.of(
            new FreshnessSource("complaintFetchJob", "안전신문고 민원", "안전신문고"),
            new FreshnessSource("complaintFetchJob", "국민신문고 민원", "국민신문고"),
            new FreshnessSource("complaintFetchJob", "120만덕콜센터 민원", "120 상담"),
            new FreshnessSource("crackdownFetchJob", "단속", null),
            new FreshnessSource("pblpkltFetchJob", "공영주차장", null));

    private final DashboardPanelMapper dashboardPanelMapper;
    private final HotspotAnalysisService hotspotAnalysisService;

    /**
     * {@inheritDoc}
     *
     * <p><b>저장된 분석 결과가 아니라 실시간 군집 분석이다</b>. 예전에는 0행짜리
     * 저장된 분석 결과 테이블을 읽어 카드가 늘 비어 있었다. 지금은 분석 화면과 같은
     * {@link HotspotAnalysisService#analyze(HotspotAnalysisRequest)} 를 그대로 호출하므로
     * <b>카드와 분석 화면이 같은 산식·같은 등급 임계값</b>을 본다(계산을 두 벌 두지 않는다).
     *
     * <h2>기간이 {@value #HOTSPOT_PERIOD_MONTHS}개월 고정인 이유</h2>
     * 대시보드 KPI·추이는 조회단위(어제/주간/월간)를 따르지만 이 카드는 따르지 <b>않는다</b> —
     * 하루치로는 DBSCAN 최소 점 개수를 못 채워 군집이 0개로 나오기 때문이다(실측). 조회단위를
     * 따르게 하면 "어제"에서 카드가 구조적으로 항상 비므로, 집중구역 메뉴의 {@code 최근3개월} 과 같은
     * {@code [어제 - 3개월, 어제]} 을 고정으로 쓴다.
     *
     * <p>⚠️ 기준일이 어제라 <b>수집이 밀리면 카드가 비어 보일 수 있다</b> — 고장이 아니라 그 구간에
     * 군집이 없다는 뜻이며, 메뉴의 {@code 최근3개월} 도 같은 결과다(2026-11-19 — 종전 기준일 폐기).
     *
     * <p>지역은 {@code sggCd} 를 따른다. <b>미전송·빈 값·미등록 코드일 때만</b>
     * 전 지역이다 — {@link #resolveSggNm(String)} 이 {@code null} 을 돌려주고 분석 서비스가
     * 그것을 "전체"로 읽는다. {@code limit} 은 호출자가 준 값 그대로 넘긴다 —
     * 🔴 <b>카드는 반드시 값을 명시한다</b>(5). 분석 서비스는 {@code limit} 이 {@code null} 이면
     * <b>전량</b>을 돌려주므로(상한이 없어졌다), 비워 두면 카드가 수십 칸을 받는다.
     * 하한만 클램프된다({@code 0}·음수 → 1).
     */
    @Override
    public List<HotspotVO> getHotspots(int limit, String sggCd) {
        // 기준일은 어제다 — 분석 메뉴(프론트 recentMonthsUntilYesterday)와 같은 기준일이어야 카드와 `자세히 보기` 가 갈리지 않는다.
        LocalDate base = LocalDate.now(SEOUL).minusDays(1);

        HotspotAnalysisRequest request = new HotspotAnalysisRequest();
        // minusMonths 는 말일을 clamp 한다(3/31 → 2/28) — 메뉴의 recentMonths 와 같은 구간이다.
        request.setBgngYmd(base.minusMonths(HOTSPOT_PERIOD_MONTHS).format(YMD));
        request.setEndYmd(base.format(YMD));  // 어제 포함 — 분석 서비스가 +1일 반열림으로 바꾼다
        request.setLimit(limit);
        // 🔴 분석 서비스는 코드가 아니라 **시군구명**을 받는다(`HotspotAnalysisRequest.sggNm`).
        //    emdCd 는 여전히 미지정(null)이다.
        request.setSggNm(resolveSggNm(sggCd));    // null = 전 지역(종전 동작)

        HotspotAnalysisResultVO result = hotspotAnalysisService.analyze(request);
        return toCards(result == null ? null : result.getZones());
    }

    /**
     * 시군구코드(5자리) → 시군구명. 분석 서비스가 코드가 아니라 이름을 받으므로 옮긴다.
     *
     * <p>🔴 <b>빈 문자열은 {@code null} 로 접는다</b>({@code anlsTypeCd} 와 같은 규약) — 그냥
     * 내려가면 쿼리가 0행을 돌려주고, 그게 다시 "전 지역"이라 조용히 맞는 것처럼 보인다.
     *
     * <p>⚠️ 미등록 코드면 조회 결과가 없어 {@code null} = 전 지역이다(예외가 아니다).
     * 화면 셀렉트가 2개뿐이라 실질 위험은 없지만, 넓힐 때는 검증을 붙인다.
     *
     * @return 시군구명. {@code sggCd} 미전송·빈 값·미등록 코드면 {@code null}(= 전 지역).
     */
    private String resolveSggNm(String sggCd) {
        if (sggCd == null || sggCd.isBlank()) {
            return null;
        }
        return dashboardPanelMapper.selectSggNm(sggCd);
    }

    /**
     * 분석 결과 구역 → 카드 VO 매핑. 분석 응답에서 카드가 쓰는 필드만 옮긴다
     * (구역명 출처{@code zoneNmSrc}·읍면동명은 카드에 표시하지 않는다).
     *
     * <p>결과 0건은 오류가 아니라 빈 목록이다 — 조회 기간에 데이터가 없거나 군집이
     * 형성되지 않은 정상 상태이며, 프론트는 기존 "데이터 없음" 표시를 그대로 쓴다.
     */
    private static List<HotspotVO> toCards(List<HotspotZoneVO> zones) {
        if (zones == null || zones.isEmpty()) {
            return List.of();
        }
        List<HotspotVO> cards = new ArrayList<>(zones.size());
        for (HotspotZoneVO zone : zones) {
            HotspotVO card = new HotspotVO();
            card.setRnk(zone.getRnk());
            card.setZoneNm(zone.getZoneNm());
            card.setCvlcptCnt(zone.getCvlcptCnt());
            card.setCrdnCnt(zone.getCrdnCnt());
            card.setSnthsScr(zone.getSnthsScr());
            card.setGrade(zone.getGrade());
            card.setGradeNm(zone.getGradeNm());
            card.setMrkLat(zone.getMrkLat());
            card.setMrkLot(zone.getMrkLot());
            cards.add(card);
        }
        return cards;
    }

    @Override
    public List<AnalysisVO> getRecentAnalyses(int limit, String anlsTypeCd, String userId) {
        // 빈 문자열이 그대로 내려가면 `= ''` 로 걸려 항상 0건이 된다.
        String typeCd = (anlsTypeCd == null || anlsTypeCd.isBlank()) ? null : anlsTypeCd;
        return dashboardPanelMapper.selectRecentAnalyses(limit, typeCd, userId);
    }

    @Override
    public List<ReportVO> getRecentReports(int limit, List<String> crtTypes, String ownerId) {
        // 🔴 빈 문자열이 그대로 내려가면 `crt_type = ''` 로 걸려 항상 0건이 된다.
        //    위 anlsTypeCd 와 같은 수법으로 빈 값을 걸러 내고, 남는 게 없으면 null 로 접어 "전체" 로 떨어뜨린다.
        List<String> types = (crtTypes == null) ? List.of()
                : crtTypes.stream().filter(t -> t != null && !t.isBlank()).map(String::trim).distinct().toList();
        List<String> type = types.isEmpty() ? null : types;
        // 🔴 매퍼가 ownerWhereRowwise 로 "남의 것" 만 뺀다(AUTO 는 배포 부서·ALL·보고서 관리 메뉴 보유자)
        return dashboardPanelMapper.selectRecentReports(limit, type, ownerId);
    }

    @Override
    public List<SuggestionVO> getAiSuggestions(int limit) {
        return dashboardPanelMapper.selectAiSuggestions(limit);
    }

    /**
     * {@inheritDoc}
     *
     * <p>SQL 은 값이 있는 원천만 돌려주므로 여기서 {@link #SOURCES} 순서로 <b>5행을 고정</b>으로 세우고,
     * 없는 원천은 {@code crtrDt = null} 로 채운다. {@code latestDt} 는 null 이 아닌 값 중
     * 최댓값이며 전부 null 이면 null 이다.
     *
     * <p>⚠️ 조회 실패는 삼키지 않는다 — 전용 엔드포인트라 500 이 나도 프론트가 {@code —} 로
     * 떨어뜨려 화면을 지킨다(집중구역 기준일처럼 다른 카드를 끌고 죽지 않는다).
     */
    @Override
    public DataFreshnessVO getDataFreshness() {
        List<String> jobNms = SOURCES.stream()
                .filter(src -> src.srcPath() == null).map(FreshnessSource::jobNm).toList();
        List<String> srcPaths = SOURCES.stream()
                .filter(src -> src.srcPath() != null).map(FreshnessSource::srcPath).toList();

        Map<String, LocalDateTime> lastByJob = new LinkedHashMap<>();
        for (DataFreshnessItemVO row : dashboardPanelMapper.selectDataFreshness(jobNms)) {
            lastByJob.put(row.getJobNm(), row.getCrtrDt());
        }
        Map<String, LocalDateTime> lastBySrcPath = new LinkedHashMap<>();
        for (CvlcptLoadDtVO row : dashboardPanelMapper.selectCvlcptLastLoadDt(srcPaths)) {
            lastBySrcPath.put(row.getSrcPath(), row.getLastLoadDt());
        }

        List<DataFreshnessItemVO> items = new ArrayList<>(SOURCES.size());
        LocalDateTime latest = null;
        for (FreshnessSource src : SOURCES) {
            // 값이 없으면 null — 행은 남긴다
            LocalDateTime last = src.srcPath() != null
                    ? lastBySrcPath.get(src.srcPath())
                    : lastByJob.get(src.jobNm());

            DataFreshnessItemVO item = new DataFreshnessItemVO();
            item.setJobNm(src.jobNm());
            item.setDataNm(src.dataNm());
            item.setCrtrDt(last);
            items.add(item);

            if (last != null && (latest == null || last.isAfter(latest))) {
                latest = last;
            }
        }

        DataFreshnessVO vo = new DataFreshnessVO();
        vo.setLatestDt(latest);
        vo.setItems(items);
        return vo;
    }
}
