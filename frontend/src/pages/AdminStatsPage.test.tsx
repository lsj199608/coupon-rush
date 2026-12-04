import { fireEvent, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import * as adminApi from '../api/admin';
import type { CouponStats } from '../api/admin';
import * as authApi from '../api/auth';
import * as couponsApi from '../api/coupons';
import { tokenStore } from '../api/tokenStore';
import { apiError, renderApp } from '../test/renderApp';

vi.mock('../api/auth', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/auth')>();
  return { ...actual, restoreSession: vi.fn(), fetchMe: vi.fn(), logout: vi.fn() };
});
vi.mock('../api/admin', () => ({ createEvent: vi.fn(), fetchStockReconciliation: vi.fn(), fetchCouponStats: vi.fn() }));
vi.mock('../api/coupons', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/coupons')>();
  return { ...actual, fetchEvents: vi.fn().mockResolvedValue([]), fetchEvent: vi.fn() };
});

function loginAs(role: 'USER' | 'ADMIN') {
  vi.mocked(authApi.restoreSession).mockImplementation(async () => {
    tokenStore.set('access-token');
    return 'access-token';
  });
  vi.mocked(authApi.fetchMe).mockResolvedValue({ id: 1, provider: 'KAKAO', nickname: '관리자', email: null, role });
}

function stats(overrides: Partial<CouponStats> = {}): CouponStats {
  return {
    couponId: 7,
    name: '오픈 기념 쿠폰',
    totalQuantity: 100,
    issueStartAt: '2026-12-03T01:00:00Z',
    issueEndAt: '2026-12-03T05:00:00Z',
    aggregated: true,
    summary: {
      issuedCount: 100,
      completedRequestCount: 100,
      failedRequestCount: 3,
      firstIssuedAt: '2026-12-03T01:00:00.400Z',
      lastIssuedAt: '2026-12-03T01:01:05Z',
      soldOutAt: '2026-12-03T01:01:05Z',
      soldOutMillis: 65_000,
      aggregatedAt: '2026-12-03T18:00:20Z',
    },
    minutes: [
      { minuteAt: '2026-12-03T01:00:00Z', issuedCount: 80, cumulativeCount: 80 },
      { minuteAt: '2026-12-03T01:01:00Z', issuedCount: 20, cumulativeCount: 100 },
    ],
    failures: [
      { reason: 'RETRY_EXHAUSTED', requestCount: 2 },
      { reason: 'UNKNOWN', requestCount: 1 },
    ],
    ...overrides,
  };
}

afterEach(() => tokenStore.clear());

describe('관리자 결과 통계 화면', () => {
  it('요약·그래프·실패 사유를 보여 준다', async () => {
    loginAs('ADMIN');
    vi.mocked(adminApi.fetchCouponStats).mockResolvedValue(stats());

    renderApp('/admin/events/7/stats');

    expect(await screen.findByRole('heading', { name: '오픈 기념 쿠폰 — 결과 통계' })).toBeInTheDocument();
    expect(adminApi.fetchCouponStats).toHaveBeenCalledWith(7);
    expect(screen.getByText('1분 5초')).toBeInTheDocument();
    expect(screen.getByText('(100%)')).toBeInTheDocument();
    expect(screen.getByRole('img', { name: '시간대별 발급 수, 막대 하나 1분' })).toBeInTheDocument();
    expect(screen.getByText('DB 저장 재시도를 모두 실패 (DLT)')).toBeInTheDocument();
    expect(screen.getByText('사유 기록 없음')).toBeInTheDocument();
  });

  it('막대에 포커스하면 그 분의 발급 수와 누적을 알려 준다', async () => {
    loginAs('ADMIN');
    vi.mocked(adminApi.fetchCouponStats).mockResolvedValue(stats());
    renderApp('/admin/events/7/stats');

    const bars = await screen.findAllByLabelText(/장 \(누적/);
    fireEvent.focus(bars[1]);

    expect(screen.getByRole('status')).toHaveTextContent('20장 (누적 100)');
  });

  it('매진이 안 됐으면 그렇게 표시하고, 발급이 없으면 그래프 대신 안내', async () => {
    loginAs('ADMIN');
    const base = stats();
    vi.mocked(adminApi.fetchCouponStats).mockResolvedValue(
      stats({ summary: { ...base.summary!, issuedCount: 0, soldOutAt: null, soldOutMillis: null }, minutes: [], failures: [] }),
    );

    renderApp('/admin/events/7/stats');

    expect(await screen.findByText('매진 안 됨')).toBeInTheDocument();
    expect(screen.getByText('발급된 쿠폰이 없어 그래프가 없어요.')).toBeInTheDocument();
    expect(screen.getByText('실패한 요청이 없어요.')).toBeInTheDocument();
    expect(screen.queryByRole('img')).not.toBeInTheDocument();
  });

  it('집계 전이면 언제 생기는지 안내', async () => {
    loginAs('ADMIN');
    vi.mocked(adminApi.fetchCouponStats).mockResolvedValue(stats({ aggregated: false, summary: null, minutes: [], failures: [] }));

    renderApp('/admin/events/7/stats');

    expect(await screen.findByText(/아직 집계 전이에요/)).toBeInTheDocument();
  });

  it('없는 이벤트는 404 화면', async () => {
    loginAs('ADMIN');
    vi.mocked(adminApi.fetchCouponStats).mockRejectedValue(apiError(404, 'COUPON_NOT_FOUND'));

    renderApp('/admin/events/999/stats');

    expect(await screen.findByText('이벤트를 찾을 수 없어요.')).toBeInTheDocument();
  });

  it('일반 회원은 들어올 수 없고 API 도 부르지 않는다', async () => {
    loginAs('USER');

    renderApp('/admin/events/7/stats');

    await screen.findByRole('link', { name: '내 쿠폰' });
    expect(screen.queryByText(/결과 통계/)).not.toBeInTheDocument();
    expect(adminApi.fetchCouponStats).not.toHaveBeenCalled();
  });

  it('끝난 이벤트 상세 화면에 관리자에게만 통계 링크', async () => {
    vi.mocked(couponsApi.fetchEvent).mockResolvedValue({
      id: 7, name: '오픈 기념 쿠폰', description: null, totalQuantity: 100, issuedQuantity: 100, remainingQuantity: 0,
      issueStartAt: '2026-12-03T01:00:00Z', issueEndAt: '2026-12-03T05:00:00Z', status: 'ENDED', serverTime: new Date().toISOString(),
    });

    loginAs('ADMIN');
    const admin = renderApp('/events/7');
    expect(await screen.findByRole('link', { name: '결과 통계 보기 (관리자)' })).toHaveAttribute('href', '/admin/events/7/stats');
    admin.unmount();

    loginAs('USER');
    renderApp('/events/7');
    await screen.findByRole('heading', { name: '오픈 기념 쿠폰' });
    await screen.findByRole('link', { name: '내 쿠폰' });
    expect(screen.queryByRole('link', { name: '결과 통계 보기 (관리자)' })).not.toBeInTheDocument();
  });
});
