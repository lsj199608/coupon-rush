import type { CouponStatsMinute } from '../api/admin';

/** 그래프 막대 하나 = 시작 시각부터 bucketMinutes 동안의 발급 수 */
export interface IssueBucket {
  startAt: number;
  issuedCount: number;
  /** 이 구간 끝까지의 누적 발급 수 */
  cumulativeCount: number;
}

/** 막대가 너무 많으면 묶는다 — 고를 수 있는 구간 길이(분), 작은 것부터 */
const BUCKET_STEPS = [1, 5, 10, 30, 60, 180, 360, 720, 1440];
export const MAX_BUCKETS = 120;
const MINUTE = 60_000;

/**
 * 서버는 발급이 있던 분만 준다 → 첫 분부터 마지막 분까지 빈 분을 0으로 채워 시간축이 일정하게 한다
 * (빈 분을 빼면 "1분 만에 다 나감"과 "3시간에 걸쳐 나감"이 같은 모양이 된다).
 * 분이 MAX_BUCKETS 보다 많으면 5분·10분·… 구간으로 묶는다. 구간은 첫 발급 분에서 시작한다.
 */
export function toBuckets(minutes: CouponStatsMinute[]): { buckets: IssueBucket[]; bucketMinutes: number } {
  if (minutes.length === 0) return { buckets: [], bucketMinutes: 1 };

  const points = minutes.map((m) => ({ at: Date.parse(m.minuteAt), ...m }));
  const first = points[0].at;
  const spanMinutes = (points[points.length - 1].at - first) / MINUTE + 1;
  const bucketMinutes = BUCKET_STEPS.find((step) => Math.ceil(spanMinutes / step) <= MAX_BUCKETS) ?? BUCKET_STEPS[BUCKET_STEPS.length - 1];
  const count = Math.ceil(spanMinutes / bucketMinutes);

  const buckets: IssueBucket[] = Array.from({ length: count }, (_, i) => ({
    startAt: first + i * bucketMinutes * MINUTE,
    issuedCount: 0,
    cumulativeCount: 0,
  }));
  for (const point of points) {
    const bucket = buckets[Math.floor((point.at - first) / (bucketMinutes * MINUTE))];
    bucket.issuedCount += point.issuedCount;
    bucket.cumulativeCount = Math.max(bucket.cumulativeCount, point.cumulativeCount);
  }
  // 발급 없는 구간의 누적은 앞 구간 값 그대로
  for (let i = 1; i < buckets.length; i++) {
    buckets[i].cumulativeCount = Math.max(buckets[i].cumulativeCount, buckets[i - 1].cumulativeCount);
  }
  return { buckets, bucketMinutes };
}

/** 걸린 시간 → "0.8초" / "1분 5초" / "2시간 3분" */
export function formatDuration(ms: number): string {
  if (ms < 60_000) {
    const seconds = ms / 1000;
    return `${seconds < 10 ? seconds.toFixed(1) : Math.round(seconds)}초`;
  }
  const totalSeconds = Math.round(ms / 1000);
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  if (hours > 0) return minutes > 0 ? `${hours}시간 ${minutes}분` : `${hours}시간`;
  return seconds > 0 ? `${minutes}분 ${seconds}초` : `${minutes}분`;
}

/** 위쪽 눈금 = 최댓값 이상인 보기 좋은 수 (1·2·5 × 10^n) */
export function niceCeil(value: number): number {
  if (value <= 1) return 1;
  const power = 10 ** Math.floor(Math.log10(value));
  for (const step of [1, 2, 5, 10]) {
    if (step * power >= value) return step * power;
  }
  return 10 * power;
}
