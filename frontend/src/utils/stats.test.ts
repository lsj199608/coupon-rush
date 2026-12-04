import { describe, expect, it } from 'vitest';
import { formatDuration, MAX_BUCKETS, niceCeil, toBuckets } from './stats';

const at = (minute: number) => new Date(Date.UTC(2026, 11, 3, 1, minute)).toISOString();

describe('toBuckets', () => {
  it('빈 분을 0으로 채우고 누적은 앞 값을 이어 간다', () => {
    const { buckets, bucketMinutes } = toBuckets([
      { minuteAt: at(0), issuedCount: 5, cumulativeCount: 5 },
      { minuteAt: at(3), issuedCount: 2, cumulativeCount: 7 },
    ]);

    expect(bucketMinutes).toBe(1);
    expect(buckets.map((b) => b.issuedCount)).toEqual([5, 0, 0, 2]);
    expect(buckets.map((b) => b.cumulativeCount)).toEqual([5, 5, 5, 7]);
  });

  it(`분이 ${MAX_BUCKETS}개를 넘으면 묶는다 (합계는 그대로)`, () => {
    const minutes = Array.from({ length: 300 }, (_, i) => ({ minuteAt: at(i), issuedCount: 1, cumulativeCount: i + 1 }));

    const { buckets, bucketMinutes } = toBuckets(minutes);

    expect(bucketMinutes).toBe(5);
    expect(buckets).toHaveLength(60);
    expect(buckets.reduce((sum, b) => sum + b.issuedCount, 0)).toBe(300);
    expect(buckets[buckets.length - 1].cumulativeCount).toBe(300);
  });

  it('발급이 없으면 막대도 없다', () => {
    expect(toBuckets([]).buckets).toEqual([]);
  });
});

describe('formatDuration / niceCeil', () => {
  it.each([
    [800, '0.8초'],
    [12_400, '12초'],
    [65_000, '1분 5초'],
    [120_000, '2분'],
    [7_380_000, '2시간 3분'],
  ])('%i ms → %s', (ms, text) => expect(formatDuration(ms)).toBe(text));

  it.each([
    [0, 1],
    [3, 5],
    [12, 20],
    [50, 50],
    [51, 100],
  ])('%i → %i', (value, nice) => expect(niceCeil(value)).toBe(nice));
});
