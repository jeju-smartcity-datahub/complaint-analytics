package jeju.datahub.dashboard.service;

import java.time.LocalDateTime;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * 데이터 최신 갱신 — 데이터 1종 1행.
 *
 * <p>화면 상단 {@code 최신 갱신} 표기의 (!) 툴팁 한 행이다. 민원 3행은 경로별 최신 적재일시
 * ({@code tb_cvlcpt.load_dt}), 단속·공영주차장은 <b>수집 배치 실행일</b>
 * ({@code batch.tb_btch_excn_hstry})이 기준이다 —
 * {@code GET /api/dashboard/data-status}(민원이 언제 <b>발생</b>했나)와 다른 사실을 말한다.
 *
 * <p>컬럼(스네이크) → 필드(카멜) 매핑은 map-underscore-to-camel-case=true 로 자동 처리.
 * {@code dataNm} 은 SQL 이 주지 않고 서비스가 채운다.
 */
@Getter
@Setter
@ToString
@NoArgsConstructor
public class DataFreshnessItemVO {

    /** 이 데이터를 수집하는 Spring Batch Job 이름 (job_nm). 🔴 민원 3행은 값이 같아 행 key 로 쓰지 않는다. */
    private String jobNm;

    /**
     * 화면 표시명이자 프론트의 행 key — {@code 안전신문고 민원} · {@code 국민신문고 민원} ·
     * {@code 120만덕콜센터 민원} · {@code 단속} · {@code 공영주차장}.
     */
    private String dataNm;

    /**
     * 기준일시 (crtr_dt). 민원은 경로별 {@code max(load_dt)}, 단속·공영주차장은 마지막 <b>성공</b>(COMPLETED)
     * 배치 실행 일시({@code coalesce(ended_dt, started_dt)})다.
     *
     * <p>🔴 값이 없으면 {@code null} 이다 — 행 자체는 사라지지 않는다("목록에 없다" 와
     * "아직 값이 없다" 를 구분해야 한다).
     */
    private LocalDateTime crtrDt;
}
