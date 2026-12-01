package jeju.datahub.batch.utztn;

/**
 * 주차장 매칭을 마친 일평균 이용 관측.
 *
 * @param pkltId      내부 주차장 ID
 * @param dailyUseCnt 원천 {@code use_cnt}를 일평균으로 해석한 이용 건수
 * @param pkltCpcty   원천 주차면수
 * @param srcJson     원천 응답 JSON
 */
public record PkltUtztnRow(long pkltId, int dailyUseCnt, int pkltCpcty, String srcJson) {}
