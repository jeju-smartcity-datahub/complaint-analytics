package jeju.datahub.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import jeju.datahub.dashboard.service.DashboardPanelService;
import jeju.datahub.dashboard.service.DataFreshnessItemVO;
import jeju.datahub.dashboard.service.DataFreshnessVO;

/**
 * 데이터 기준일 툴팁 — 행 구성과 행별 기준일 출처를 지킨다.
 *
 * <p>🔴 기대값을 상수로 박지 않는다 — 적재 시점마다 달라지므로 같은 DB 를 직접 집계해 비교한다. 읽기만 한다.
 */
@SpringBootTest
@DisplayName("데이터 최신 갱신 (DashboardPanelService.getDataFreshness)")
class DataFreshnessIntegrationTest {

    @Autowired
    private DashboardPanelService dashboardPanelService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("시안 순서의 5행이고, 민원은 경로별 load_dt · 단속·공영주차장은 배치 성공 시각이다")
    void itemsFollowEachSource() {
        DataFreshnessVO result = dashboardPanelService.getDataFreshness();
        List<DataFreshnessItemVO> items = result.getItems();

        assertThat(items).extracting(DataFreshnessItemVO::getDataNm).containsExactly(
                "안전신문고 민원", "국민신문고 민원", "120만덕콜센터 민원", "단속", "공영주차장");

        assertThat(items.get(0).getCrtrDt()).isEqualTo(lastLoadDt("안전신문고"));
        assertThat(items.get(1).getCrtrDt()).isEqualTo(lastLoadDt("국민신문고"));
        assertThat(items.get(2).getCrtrDt()).isEqualTo(lastLoadDt("120 상담"));
        assertThat(items.get(3).getCrtrDt()).isEqualTo(lastCompleted("crackdownFetchJob"));
        assertThat(items.get(4).getCrtrDt()).isEqualTo(lastCompleted("pblpkltFetchJob"));

        LocalDateTime latest = items.stream().map(DataFreshnessItemVO::getCrtrDt)
                .filter(Objects::nonNull).max(LocalDateTime::compareTo).orElse(null);
        assertThat(result.getLatestDt()).isEqualTo(latest);
    }

    private LocalDateTime lastLoadDt(String srcPath) {
        return jdbcTemplate.queryForObject(
                "SELECT max(load_dt) FROM parking.tb_cvlcpt WHERE src_path = ?", LocalDateTime.class, srcPath);
    }

    private LocalDateTime lastCompleted(String jobNm) {
        return jdbcTemplate.queryForObject(
                "SELECT max(coalesce(ended_dt, started_dt)) FROM batch.tb_btch_excn_hstry"
                        + " WHERE status = 'COMPLETED' AND job_nm = ?", LocalDateTime.class, jobNm);
    }
}
