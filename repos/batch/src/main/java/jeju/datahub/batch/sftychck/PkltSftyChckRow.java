package jeju.datahub.batch.sftychck;

/**
 * 적재 행 — {@code parking.tb_pklt_sfty_chck} 1행.
 *
 * <p>주차장 매칭 결과와 원천 관측을 담는다. Writer가 수집일과 적재 유형을 설정한다.
 */
public record PkltSftyChckRow(
        long pkltId,            // pklt_id            (우리 tb_pblpklt.pklt_id — D2 로 해석한 값)
        String chckPrdCd,       // chck_prd_cd        H1/H2 (원천 값, nullable)
        String sftyChckRsltCd,  // sfty_chck_rslt_cd  A/B/C/D
        String rmrkCn, String srcJson) {}       // rmrk_cn            nullable · 4000자 절단
