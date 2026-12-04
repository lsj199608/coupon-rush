import { apiClient } from './client';
import type { CouponEvent } from './coupons';

/** POST /api/admin/coupons 바디 (백엔드 CouponCreateRequest 와 같은 모양, 시각은 ISO-8601 UTC) */
export interface CreateEventInput {
  name: string;
  /** 선택 (최대 500자). 비우면 null */
  description: string | null;
  totalQuantity: number;
  issueStartAt: string;
  issueEndAt: string;
}

/** GET /api/admin/coupons/{id}/reconciliation — Redis 재고 ↔ DB 발급 대조 (읽기 전용) */
export interface StockReconciliation {
  couponId: number;
  totalQuantity: number;
  eventEnded: boolean;
  /** false 면 Redis 에 재고 키가 없다 (적재 실패) */
  redisLoaded: boolean;
  redisRemaining: number | null;
  redisIssuedCount: number;
  dbIssuedCount: number;
  dbIssuedQuantity: number;
  problems: string[];
  consistent: boolean;
}

export async function createEvent(input: CreateEventInput): Promise<CouponEvent> {
  const response = await apiClient.post<CouponEvent>('/api/admin/coupons', input);
  return response.data;
}

export async function fetchStockReconciliation(couponId: number): Promise<StockReconciliation> {
  const response = await apiClient.get<StockReconciliation>(`/api/admin/coupons/${couponId}/reconciliation`);
  return response.data;
}

/** GET /api/admin/coupons/{id}/stats — coupon-batch 가 집계한 결과 통계 (9단계). 이벤트가 끝난 다음 날 새벽 3시 이후에 생긴다 */
export interface CouponStats {
  couponId: number;
  name: string;
  totalQuantity: number;
  issueStartAt: string;
  issueEndAt: string;
  /** false 면 아직 집계 전 — summary 는 null, 목록은 빈 배열 */
  aggregated: boolean;
  summary: CouponStatsSummary | null;
  /** 발급이 있던 분만, 오래된 것부터 (빈 분은 화면이 0으로 채운다) */
  minutes: CouponStatsMinute[];
  /** 많은 사유부터 */
  failures: CouponStatsFailure[];
}

export interface CouponStatsSummary {
  issuedCount: number;
  completedRequestCount: number;
  failedRequestCount: number;
  firstIssuedAt: string | null;
  lastIssuedAt: string | null;
  /** 다 나가지 않았으면 null */
  soldOutAt: string | null;
  soldOutMillis: number | null;
  aggregatedAt: string;
}

export interface CouponStatsMinute {
  minuteAt: string;
  issuedCount: number;
  cumulativeCount: number;
}

export interface CouponStatsFailure {
  reason: string;
  requestCount: number;
}

export async function fetchCouponStats(couponId: number): Promise<CouponStats> {
  const response = await apiClient.get<CouponStats>(`/api/admin/coupons/${couponId}/stats`);
  return response.data;
}
