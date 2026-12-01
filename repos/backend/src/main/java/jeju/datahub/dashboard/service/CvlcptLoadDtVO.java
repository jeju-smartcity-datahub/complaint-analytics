package jeju.datahub.dashboard.service;

import java.time.LocalDateTime;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * 민원 경로별 최신 적재일시 — 데이터 기준일 툴팁의 민원 행 조회 결과.
 */
@Getter
@Setter
@ToString
@NoArgsConstructor
public class CvlcptLoadDtVO {

    /** 민원 경로 원문 (src_path) — 예: {@code 안전신문고}. */
    private String srcPath;

    /** 그 경로 민원의 최신 적재일시 ({@code max(load_dt)}). */
    private LocalDateTime lastLoadDt;
}
