/*
 * 직접 생성 탭 필터의 입력 원본 타입·상수.
 * 툴바(`ManualReportToolbar`)와 화면(`ReportsPage`)이 함께 쓴다 — 컴포넌트 파일에 두면
 * Fast Refresh 규칙(react-refresh/only-export-components)에 걸려 따로 뺐다.
 */

/** 툴바 입력 원본. `anlsTypeCd` 의 `'all'` 은 화면 전용 값이다(서버로는 보내지 않는다). */
export interface ManualReportFilter {
  keyword: string
  anlsTypeCd: string
  fromYmd: string
  toYmd: string
}

/** 출처 셀렉트의 `전체` 값. */
export const SRC_ALL = 'all'

/**
 * 출처 셀렉트의 `AI 어시스턴트` 값 — 화면 전용이다.
 * AI 어시스턴트 보고서는 분석 실행이 없어 `ANLS_TYPE_CD` 코드가 없다. 그래서 `anlsTypeCd` 로 보내지 않고
 * 목록 요청의 생성구분을 `crtType=AI` 로 좁혀 표현한다(공통코드 값은 대문자라 겹치지 않는다).
 */
export const SRC_AI = 'ai-assistant'

/** AI 어시스턴트 보고서의 출처 표시명 — 셀렉트 옵션과 목록 출처 칸이 같은 이름을 쓴다. */
export const AI_SRC_NM = 'AI 어시스턴트'

export const EMPTY_MANUAL_FILTER: ManualReportFilter = {
  keyword: '',
  anlsTypeCd: SRC_ALL,
  fromYmd: '',
  toYmd: '',
}
