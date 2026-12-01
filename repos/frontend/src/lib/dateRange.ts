/**
 * 조회 기간(from~to) 공통 유틸.
 *
 * 기간 규칙(최대 길이·역전 금지)을 화면마다 따로 두지 않고 이 파일 하나에만 둔다 —
 * 규칙이 갈리면 어떤 화면은 통과하고 어떤 화면은 백엔드에서 400 을 받는 상태가 된다.
 */

/** 조회 가능한 최대 구간(일, 양끝 포함). 백엔드 `DateRanges.MAX_RANGE_DAYS` 와 같은 값이어야 한다. */
export const MAX_RANGE_DAYS = 366

/**
 * `Date` → `yyyy-MM-dd`.
 * ⚠️ `toISOString()` 은 UTC 로 바꾸므로 한국 시간 오전 9시 이전에는 **날짜가 하루 밀린다** — 직접 조립한다.
 */
export function toYmd(date: Date): string {
  const mm = `${date.getMonth() + 1}`.padStart(2, '0')
  const dd = `${date.getDate()}`.padStart(2, '0')
  return `${date.getFullYear()}-${mm}-${dd}`
}

/** `yyyy-MM-dd` 가 속한 달의 1일. */
export function firstDayOfMonth(ymd: string): string {
  return `${ymd.slice(0, 7)}-01`
}

/** `yyyy-MM-dd` 가 속한 달의 말일. `new Date(y, m, 0)` 이 m월의 마지막 날이다. */
export function lastDayOfMonth(ymd: string): string {
  const [y, m] = ymd.split('-').map(Number)
  return toYmd(new Date(y, m, 0))
}

/** 오늘 기준 상대 구간. `daysBack=29` → [오늘-29, 오늘]. */
export function recentDays(daysBack: number): { from: string; to: string } {
  const today = new Date()
  const start = new Date(today)
  start.setDate(start.getDate() - daysBack)
  return { from: toYmd(start), to: toYmd(today) }
}

/**
 * 민원현황·대시보드의 진입 시 기간(사용자 요청 고정 구간).
 * 진입하자마자 이 기간이 적용되어 조회되고, 기간 선택 팝오버의 기본값도 이 값이다.
 * 조회 단위(어제/주간/월간)를 누르면 종전대로 상대 구간으로 돌아간다.
 */
export const DEFAULT_COMPLAINT_RANGE: Readonly<{ from: string; to: string }> = Object.freeze({
  from: '2026-09-01',
  to: '2026-09-30',
})

/**
 * 어제까지 N일. `days=30` → [오늘-30, 오늘-1].
 * 민원은 매일 02:00 에 전날분을 수집해 오늘 칸이 거의 비므로, 민원현황·대시보드의 기본 구간은 어제까지다
 * (백엔드 `ComplaintUnit`·`DashboardUnit` 의 월간과 같은 구간).
 */
export function daysUntilYesterday(days: number): { from: string; to: string } {
  const end = new Date()
  end.setDate(end.getDate() - 1)
  const start = new Date(end)
  start.setDate(start.getDate() - (days - 1))
  return { from: toYmd(start), to: toYmd(end) }
}

/**
 * 어제 기준 최근 N개월. `months=1`(어제 11/22) → [10/22, 11/22].
 * 🔴 분석 화면의 기간 세그먼트(최근 N개월)는 **어제가 기준일**이다 — 민원은 매일 02:00 에 전날분을 수집해
 * 오늘 칸이 거의 비므로, 오늘을 끝으로 잡으면 마지막 하루가 항상 덜 찬 채로 분석된다.
 *
 * ⚠️ `setMonth(getMonth() - n)` 만 쓰면 **말일에 넘친다** — 3/31 에서 1개월을 빼면 2/31 이 없어
 * 3/3(윤년이면 3/2)으로 튕긴다. 대상 월의 말일로 clamp 해서 3/31 → 2/28 이 되게 한다
 * (백엔드 `LocalDate.minusMonths` 와 같은 결과).
 */
export function recentMonthsUntilYesterday(months: number): { from: string; to: string } {
  const end = new Date()
  end.setDate(end.getDate() - 1)
  const day = end.getDate()
  const start = new Date(end)
  start.setDate(1) // 먼저 1일로 내려 두면 월 이동에서 넘칠 일이 없다
  start.setMonth(start.getMonth() - months)
  const lastDayOfStartMonth = new Date(start.getFullYear(), start.getMonth() + 1, 0).getDate()
  start.setDate(Math.min(day, lastDayOfStartMonth))
  return { from: toYmd(start), to: toYmd(end) }
}

/**
 * 구간 길이(일, **당일 포함**).
 * 문자열을 UTC 자정으로 파싱해 뺀다 — 로컬 `Date` 로 계산하면 서머타임이 있는 지역에서 하루가 어긋난다.
 */
export function rangeDays(from: string, to: string): number {
  const utc = (ymd: string) => {
    const [y, m, d] = ymd.split('-').map(Number)
    return Date.UTC(y, m - 1, d)
  }
  return (utc(to) - utc(from)) / 86_400_000 + 1
}

/**
 * 결과 패널의 `분석 기간` 값. 세그먼트 키가 숫자면 `최근 N개월`, 직접설정(`custom`)이면 `from ~ to` 다.
 * 🔴 실행 시점에 만들어 **결과와 함께** 보관한다 — 지금 입력으로 그리면 실행 뒤 세그먼트만 바꿔도 결과 설명이 바뀐다.
 */
export function formatPeriodLabel(period: string, range: { from: string; to: string }): string {
  return period === 'custom' ? `${range.from} ~ ${range.to}` : `최근 ${period}개월`
}

/** `20260713` → `2026-07-13`. 서버가 정한 구간을 그대로 적는 화면용이다. */
export function dashedYmd(ymd: string): string {
  return ymd.replace(/^(\d{4})(\d{2})(\d{2})$/, '$1-$2-$3')
}

export type RangeError = 'EMPTY' | 'REVERSED' | 'TOO_LONG'

/** 검증 결과. 통과면 null. */
export function validateRange(from: string, to: string): RangeError | null {
  if (!from || !to) return 'EMPTY'
  if (from > to) return 'REVERSED'
  if (rangeDays(from, to) > MAX_RANGE_DAYS) return 'TOO_LONG'
  return null
}

/** 화면에 그대로 쓰는 안내 문구. */
export const RANGE_ERROR_TEXT: Record<RangeError, string> = {
  EMPTY: '시작일과 종료일을 모두 선택해 주세요.',
  REVERSED: '종료일은 시작일보다 빠를 수 없습니다.',
  TOO_LONG: `조회 기간은 최대 1년(${MAX_RANGE_DAYS}일)까지입니다.`,
}
