package jeju.datahub.batch.pblpklt;

import static org.assertj.core.api.Assertions.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParameters;
import org.springframework.batch.item.Chunk;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import jeju.datahub.batch.utztn.*;
import jeju.datahub.batch.sftychck.*;

@EnabledIfEnvironmentVariable(named="PBLPKLT_TEST_DB_URL", matches=".+")
class ParkingObservationDatabaseTest {
    DriverManagerDataSource ds;
    JdbcTemplate jdbc;
    PkltUtztnItemWriter usage;
    PkltSftyChckItemWriter safety;

    @BeforeEach void setup() throws Exception {
        ds = new DriverManagerDataSource(System.getenv("PBLPKLT_TEST_DB_URL"),
                System.getenv("PBLPKLT_TEST_DB_USER"), System.getenv("PBLPKLT_TEST_DB_PASSWORD"));
        jdbc = new JdbcTemplate(ds);
        assertThat(jdbc.queryForObject("SELECT current_database()",String.class)).startsWith("jeju_pblpklt_test_");
        jdbc.execute("""
            DROP SCHEMA IF EXISTS parking CASCADE; CREATE SCHEMA parking;
            CREATE TABLE parking.tb_pblpklt(pklt_id bigint PRIMARY KEY);
            INSERT INTO parking.tb_pblpklt VALUES (1);
            CREATE TABLE parking.tb_pklt_utztn_pttn(
                utztn_stts_id bigserial PRIMARY KEY, pklt_id bigint REFERENCES parking.tb_pblpklt,
                tot_ym char(6) NOT NULL, tot_ymd date, prk_cntom integer, trnvr_cnt integer, day_avg_trnvr_rt numeric(12,6),
                CONSTRAINT uq_tb_pklt_utztn_pttn_pklt_ym UNIQUE(pklt_id,tot_ym));
            CREATE TABLE parking.tb_pklt_sfty_chck(
                sfty_chck_id bigserial PRIMARY KEY, pklt_id bigint REFERENCES parking.tb_pblpklt,
                chck_ymd char(8) NOT NULL, chck_prd_cd varchar(30) NOT NULL,
                sfty_chck_type_cd varchar(30) NOT NULL, sfty_chck_rslt_cd varchar(30),
                rmrk_cn varchar(4000),rgtr_id varchar(20),reg_dt timestamp,
                CONSTRAINT uq_tb_pklt_sfty_chck UNIQUE(pklt_id,chck_ymd,sfty_chck_type_cd));
            INSERT INTO parking.tb_pklt_utztn_pttn(pklt_id,tot_ym,prk_cntom) VALUES(1,'202601',7);
            INSERT INTO parking.tb_pklt_sfty_chck(pklt_id,chck_ymd,chck_prd_cd,sfty_chck_type_cd,sfty_chck_rslt_cd,rgtr_id)
                VALUES(1,'20260101','H1','REGULAR','A','admin');
            """);
        jdbc.execute(Files.readString(Path.of("../../database/migrations/sql/113-PARKING-OBSERVATION-HISTORY.sql")));
        usage=new PkltUtztnItemWriter(ds); safety=new PkltSftyChckItemWriter(ds);
    }

    void execution(long id) {
        var step=new JobExecution(id,new JobParameters()).createStepExecution("fixture");
        usage.beforeStep(step); safety.beforeStep(step);
    }

    @Test void eachExecutionAppendsWhileSameExecutionRetryDoesNotDuplicate() {
        var u=new PkltUtztnRow(1, 20, 10, "{\"index\":1,\"msmt_ym\":\"2025-06\"}");
        var s=new PkltSftyChckRow(1, "H1", "B", null, "{\"sfty_chck_id\":1}");
        execution(101); usage.write(new Chunk<>(List.of(u))); safety.write(new Chunk<>(List.of(s)));
        usage.write(new Chunk<>(List.of(u))); safety.write(new Chunk<>(List.of(s)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.tb_pklt_utztn_pttn",Integer.class)).isEqualTo(2);
        execution(102); usage.write(new Chunk<>(List.of(u))); safety.write(new Chunk<>(List.of(s)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.tb_pklt_utztn_pttn",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.tb_pklt_sfty_chck",Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT prk_cntom FROM parking.tb_pklt_utztn_pttn WHERE utztn_stts_id=1",Integer.class)).isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT rgtr_id FROM parking.tb_pklt_sfty_chck WHERE sfty_chck_id=1",String.class)).isEqualTo("admin");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.v_pklt_utztn_pttn_latest WHERE btch_excn_id IS NOT NULL",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT day_avg_trnvr_rt FROM parking.v_pklt_utztn_pttn_latest WHERE btch_excn_id=102",BigDecimal.class)).isEqualByComparingTo("2.0");
        assertThat(jdbc.queryForObject("SELECT tot_ym = to_char(load_dt, 'YYYYMM') FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=102",Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT src_json->>'msmt_ym' FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=102",String.class)).isEqualTo("2025-06");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.v_pklt_sfty_chck_latest WHERE btch_excn_id IS NOT NULL",Integer.class)).isEqualTo(1);
    }

    @Test void dailyUsageUsesLoadMonthAndPreservesUnknownSourceDates() {
        execution(103);
        usage.write(new Chunk<>(List.of(new PkltUtztnRow(1, 14, 94,
                "{\"msmt_ym\":null,\"use_rate\":\"14.89\",\"pklt_cpcty\":94}"))));
        safety.write(new Chunk<>(List.of(new PkltSftyChckRow(1, null, "D", "원천 D", "{\"chck_ymd\":\"\"}"))));
        var loadDate = jdbc.queryForObject("SELECT load_dt::date FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",LocalDate.class);
        var loadMonth = YearMonth.from(loadDate);
        assertThat(jdbc.queryForObject("SELECT tot_ym FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",String.class))
                .isEqualTo(loadMonth.format(DateTimeFormatter.ofPattern("uuuuMM")));
        assertThat(jdbc.queryForObject("SELECT trnvr_cnt FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",Integer.class)).isEqualTo(14);
        assertThat(jdbc.queryForObject("SELECT prk_cntom FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",Integer.class)).isEqualTo(14 * loadMonth.lengthOfMonth());
        assertThat(jdbc.queryForObject("SELECT tot_ymd FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",LocalDate.class)).isNull();
        var expectedRate = BigDecimal.valueOf(14)
                .divide(BigDecimal.valueOf(94), 6, RoundingMode.HALF_UP);
        assertThat(jdbc.queryForObject("SELECT day_avg_trnvr_rt FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",BigDecimal.class))
                .isEqualByComparingTo(expectedRate);
        assertThat(jdbc.queryForObject("SELECT src_json->>'use_rate' FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",String.class)).isEqualTo("14.89");
        assertThat(jdbc.queryForObject("SELECT src_json->>'msmt_ym' FROM parking.tb_pklt_utztn_pttn WHERE btch_excn_id=103",String.class)).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT chck_ymd = to_char(load_dt, 'YYYYMMDD') AND sfty_chck_type_cd = 'REGULAR'
                FROM parking.tb_pklt_sfty_chck WHERE btch_excn_id=103
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT sfty_chck_rslt_cd FROM parking.tb_pklt_sfty_chck WHERE btch_excn_id=103",String.class)).isEqualTo("D");
        assertThat(jdbc.queryForObject("SELECT load_dt IS NOT NULL FROM parking.tb_pklt_sfty_chck WHERE btch_excn_id=103",Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT load_dt FROM parking.tb_pklt_sfty_chck WHERE sfty_chck_id=1",java.sql.Timestamp.class)).isNull();
    }

    @Test void outOfRangeDerivedValuesStillKeepSourceRows() {
        execution(106);
        usage.write(new Chunk<>(List.of(
                new PkltUtztnRow(1, 14, 0, "{\"pklt_cpcty\":0}"),
                new PkltUtztnRow(1, Integer.MAX_VALUE, 1, "{\"pklt_cpcty\":1}"))));

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM parking.tb_pklt_utztn_pttn
                WHERE btch_excn_id=106 AND src_json IS NOT NULL AND day_avg_trnvr_rt IS NULL
                """, Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT prk_cntom FROM parking.tb_pklt_utztn_pttn WHERE trnvr_cnt=2147483647",Integer.class)).isNull();
    }

    @Test void backfillUsesStoredLoadMonthAndValidCapacity() throws Exception {
        jdbc.execute("""
                INSERT INTO parking.tb_pklt_utztn_pttn
                    (pklt_id, tot_ym, tot_ymd, prk_cntom, day_avg_trnvr_rt, load_dt, btch_excn_id, src_json)
                VALUES
                    (1, NULL, NULL, 999, 0.004965, '2026-11-23', 201, '{"use_cnt":14,"pklt_cpcty":94,"msmt_ym":null}'),
                    (1, NULL, NULL, 29, NULL, '2024-02-01', 202, '{"use_cnt":"29","pklt_cpcty":"10"}'),
                    (1, NULL, NULL, 14, NULL, '2026-11-23', 203, '{"use_cnt":14,"pklt_cpcty":0}'),
                    (1, NULL, NULL, 14, NULL, '2026-11-23', 204, '{"use_cnt":14,"pklt_cpcty":"unknown"}'),
                    (1, NULL, '2026-11-22', 14, 1.25, '2026-11-23', 205, '{"use_cnt":14,"pklt_cpcty":94}'),
                    (1, '202610', NULL, 14, NULL, '2026-11-23', 206, '{"use_cnt":14,"pklt_cpcty":94}'),
                    (1, NULL, NULL, 14, NULL, NULL, 207, '{"use_cnt":14,"pklt_cpcty":94}'),
                    (1, NULL, NULL, 2147483647, NULL, '2026-11-23', 208, '{"use_cnt":2147483647,"pklt_cpcty":1}'),
                    (1, NULL, NULL, 14, NULL, '2026-11-23', 209, '{"use_cnt":"unknown","pklt_cpcty":94}'),
                    (1, NULL, NULL, 14, NULL, '2026-11-23', 210, '{"use_cnt":14,"pklt_cpcty":94,"msmt_ym":"2026-10"}');
                """);
        String backfill = Files.readString(Path.of("../../database/migrations/sql/115-PKLT-UTZTN-DAILY-AVERAGES.sql"));
        assertThat(jdbc.update(backfill)).isEqualTo(5);
        assertThat(jdbc.update(backfill)).isZero();
        assertThat(jdbc.queryForList("""
                SELECT day_avg_trnvr_rt FROM parking.tb_pklt_utztn_pttn
                WHERE btch_excn_id BETWEEN 201 AND 210 ORDER BY btch_excn_id
                """, BigDecimal.class)).containsExactly(new BigDecimal("0.148936"), new BigDecimal("2.900000"),
                null, null, new BigDecimal("1.250000"), null, null, null, null, null);
        assertThat(jdbc.queryForList("""
                SELECT tot_ym || ':' || trnvr_cnt || ':' || prk_cntom FROM parking.tb_pklt_utztn_pttn
                WHERE btch_excn_id IN (201,202) ORDER BY btch_excn_id
                """, String.class)).containsExactly("202611:14:420", "202402:29:841");
    }

    @Test void safetySourceDateAndTypeRemainInJsonAndDGradeStaysOutOfAnalysis() {
        execution(105);
        safety.write(new Chunk<>(List.of(new PkltSftyChckRow(1, "H1", "D", null,
                "{\"chck_ymd\":20260201,\"sfty_chck_type_cd\":\"PRECISION\"}"))));
        assertThat(jdbc.queryForObject("""
                SELECT chck_ymd = to_char(load_dt, 'YYYYMMDD') AND sfty_chck_type_cd = 'REGULAR'
                    AND src_json->>'chck_ymd' = '20260201' AND src_json->>'sfty_chck_type_cd' = 'PRECISION'
                FROM parking.tb_pklt_sfty_chck WHERE btch_excn_id=105
                """, Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.tb_pklt_sfty_chck WHERE sfty_chck_rslt_cd='D'",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.v_pklt_sfty_chck_latest WHERE sfty_chck_rslt_cd='D'",Integer.class)).isZero();
    }

    @Test void safetyBackfillUsesOnlyDatedBatchObservations() throws Exception {
        jdbc.execute("""
                INSERT INTO parking.tb_pklt_sfty_chck
                    (pklt_id, chck_ymd, sfty_chck_type_cd, sfty_chck_rslt_cd, load_dt, btch_excn_id, src_json)
                VALUES
                    (1, NULL, NULL, 'A', '2026-11-15 01:02:03', 301, '{"chck_ymd":null}'),
                    (1, '20260101', 'PRECISION', 'B', '2026-11-15 23:59:59', 302, '{"chck_ymd":20260101}'),
                    (1, '20261115', 'REGULAR', 'C', '2026-11-15 12:00:00', 303, '{}'),
                    (1, '20260301', 'PRECISION', 'A', NULL, 304, '{}'),
                    (1, '20260401', 'OCCASION', 'A', '2026-11-15 12:00:00', NULL, '{}');
                """);
        String backfill = Files.readString(Path.of("../../database/migrations/sql/116-PKLT-SFTY-CHCK-LOAD-DATE.sql"));
        assertThat(jdbc.update(backfill)).isEqualTo(2);
        assertThat(jdbc.update(backfill)).isZero();
        assertThat(jdbc.queryForList("""
                SELECT chck_ymd || ':' || sfty_chck_type_cd FROM parking.tb_pklt_sfty_chck ORDER BY sfty_chck_id
                """, String.class)).containsExactly("20260101:REGULAR", "20261115:REGULAR", "20261115:REGULAR",
                "20261115:REGULAR", "20260301:PRECISION", "20260401:OCCASION");
    }

    @Test void failedChunkRollsBackNewObservations() {
        execution(104);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        assertThatThrownBy(()->tx.executeWithoutResult(status->{
            usage.write(new Chunk<>(List.of(new PkltUtztnRow(1, 30, 10, "{}"))));
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking.tb_pklt_utztn_pttn",Integer.class)).isEqualTo(1);
    }
}
