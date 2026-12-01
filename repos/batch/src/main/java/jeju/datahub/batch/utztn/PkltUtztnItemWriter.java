package jeju.datahub.batch.utztn;

import javax.sql.DataSource;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.StepExecutionListener;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ItemWriter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import jeju.datahub.batch.collect.ParkingObservationHash;

/** 매 수집 실행을 별도 관측으로 추가한다. 동일 실행의 청크 재시도만 중복 방지한다. */
@Component
public class PkltUtztnItemWriter implements ItemWriter<PkltUtztnRow>, StepExecutionListener {
    private static final String INSERT = """
            INSERT INTO parking.tb_pklt_utztn_pttn
                (pklt_id, tot_ym, prk_cntom, trnvr_cnt, day_avg_trnvr_rt, load_dt, btch_excn_id, src_hash, src_json)
            SELECT pklt_id, to_char(load_dt, 'YYYYMM'),
                   CASE WHEN monthly_use_cnt BETWEEN -2147483648 AND 2147483647 THEN monthly_use_cnt::integer END,
                   daily_use_cnt,
                   CASE WHEN abs(daily_turnover_rate) < 1000000 THEN daily_turnover_rate END,
                   load_dt, btch_excn_id, src_hash, src_json
              FROM (VALUES (?::bigint, ?::integer, ?::integer, CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Seoul',
                            ?::bigint, ?::text, ?::jsonb))
                   AS observation(pklt_id, daily_use_cnt, pklt_cpcty, load_dt, btch_excn_id, src_hash, src_json)
             CROSS JOIN LATERAL (
                 SELECT daily_use_cnt::bigint
                            * EXTRACT(DAY FROM date_trunc('month', load_dt) + INTERVAL '1 month - 1 day')::integer
                            AS monthly_use_cnt,
                        CASE WHEN pklt_cpcty > 0 THEN round(daily_use_cnt::numeric / pklt_cpcty, 6) END
                            AS daily_turnover_rate
             ) AS calculated
            ON CONFLICT (btch_excn_id, src_hash) DO NOTHING
            """;
    private final JdbcTemplate jdbc;
    private Long executionId;
    public PkltUtztnItemWriter(DataSource dataSource) { jdbc = new JdbcTemplate(dataSource); }
    @Override public void beforeStep(StepExecution step) { executionId = step.getJobExecutionId(); }
    @Override public void write(Chunk<? extends PkltUtztnRow> chunk) {
        jdbc.batchUpdate(INSERT, chunk.getItems().stream().map(r -> {
            String payload = r.srcJson();
            // 수동/테스트 호출에도 결정적인 해시를 사용한다. 실제 원천은 JSON 전체를 보존한다.
            String hashInput = payload == null ? r.toString() : payload;
            return new Object[] {r.pkltId(), r.dailyUseCnt(), r.pkltCpcty(),
                    executionId, ParkingObservationHash.of(r.pkltId(), hashInput), payload};
        }).toList());
    }
}
