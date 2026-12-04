import { useState } from 'react';
import type { CouponStatsMinute } from '../api/admin';
import { formatTime } from '../utils/format';
import { niceCeil, toBuckets, type IssueBucket } from '../utils/stats';

const WIDTH = 640;
const HEIGHT = 220;
const PAD = { top: 16, right: 12, bottom: 28, left: 40 };
const MAX_BAR = 24;
const RADIUS = 4;

/**
 * 시간대별 발급 수 (막대 하나 = 1분, 길면 묶음). 계열이 하나라 범례 없이 제목이 이름을 대신한다.
 * 막대 위에 마우스를 올리거나 Tab 으로 가면 그 구간의 시각·발급 수·누적을 보여 주고, 같은 값을 표로도 펼쳐 볼 수 있다.
 * 누적은 같은 축에 겹쳐 그리지 않는다(눈금이 달라 축 두 개가 필요) — 툴팁·표에서만.
 */
export function IssueTimelineChart({ minutes }: { minutes: CouponStatsMinute[] }) {
  const { buckets, bucketMinutes } = toBuckets(minutes);
  const [active, setActive] = useState<number | null>(null);
  if (buckets.length === 0) return null;

  const top = niceCeil(Math.max(...buckets.map((b) => b.issuedCount)));
  const plotW = WIDTH - PAD.left - PAD.right;
  const plotH = HEIGHT - PAD.top - PAD.bottom;
  const slot = plotW / buckets.length;
  const barW = Math.max(1, Math.min(MAX_BAR, slot - 2));   // 막대 사이 2px 이상 틈
  const y = (v: number) => PAD.top + plotH - (v / top) * plotH;
  const unit = bucketMinutes === 1 ? '1분' : bucketMinutes < 60 ? `${bucketMinutes}분` : `${bucketMinutes / 60}시간`;
  const label = (b: IssueBucket) => `${formatTime(new Date(b.startAt).toISOString())} ${b.issuedCount.toLocaleString()}장 (누적 ${b.cumulativeCount.toLocaleString()})`;
  const activeBucket = active === null ? null : buckets[active];

  return (
    <figure className="stats-chart">
      <figcaption>
        <h2>시간대별 발급 수</h2>
        <span className="muted">막대 하나 = {unit}</span>
      </figcaption>
      <div className="stats-chart-plot">
        <svg viewBox={`0 0 ${WIDTH} ${HEIGHT}`} role="img" aria-label={`시간대별 발급 수, 막대 하나 ${unit}`}>
          {[0, top / 2, top].map((tick) => (
            <g key={tick}>
              <line className="stats-grid" x1={PAD.left} x2={WIDTH - PAD.right} y1={y(tick)} y2={y(tick)} />
              <text className="stats-axis" x={PAD.left - 6} y={y(tick)} textAnchor="end" dominantBaseline="middle">
                {tick.toLocaleString()}
              </text>
            </g>
          ))}
          {buckets.map((b, i) => {
            const x = PAD.left + i * slot + (slot - barW) / 2;
            const h = y(0) - y(b.issuedCount);
            const r = Math.min(RADIUS, barW / 2, h);
            return (
              <g
                key={b.startAt}
                tabIndex={0}
                aria-label={label(b)}
                onMouseEnter={() => setActive(i)}
                onMouseLeave={() => setActive(null)}
                onFocus={() => setActive(i)}
                onBlur={() => setActive(null)}
              >
                {/* 막대보다 넓은 투명 영역 — 0인 구간도 가리킬 수 있게 */}
                <rect x={PAD.left + i * slot} y={PAD.top} width={slot} height={plotH} fill="transparent" />
                {h > 0 && (
                  // 위쪽 모서리만 둥글게, 바닥은 기준선에 붙여 각지게
                  <path
                    className={i === active ? 'stats-bar active' : 'stats-bar'}
                    d={`M${x},${y(0)} V${y(b.issuedCount) + r} Q${x},${y(b.issuedCount)} ${x + r},${y(b.issuedCount)}
                        H${x + barW - r} Q${x + barW},${y(b.issuedCount)} ${x + barW},${y(b.issuedCount) + r} V${y(0)} Z`}
                  />
                )}
              </g>
            );
          })}
          <line className="stats-baseline" x1={PAD.left} x2={WIDTH - PAD.right} y1={y(0)} y2={y(0)} />
          <text className="stats-axis" x={PAD.left} y={HEIGHT - 8}>
            {formatTime(new Date(buckets[0].startAt).toISOString())}
          </text>
          {buckets.length > 1 && (
            <text className="stats-axis" x={WIDTH - PAD.right} y={HEIGHT - 8} textAnchor="end">
              {formatTime(new Date(buckets[buckets.length - 1].startAt).toISOString())}
            </text>
          )}
        </svg>
        {activeBucket && (
          <div
            className="stats-tooltip"
            role="status"
            style={{ left: `${((PAD.left + (active! + 0.5) * slot) / WIDTH) * 100}%` }}
          >
            {label(activeBucket)}
          </div>
        )}
      </div>
      <details className="stats-table">
        <summary>표로 보기</summary>
        <table>
          <thead>
            <tr>
              <th scope="col">시각</th>
              <th scope="col">발급</th>
              <th scope="col">누적</th>
            </tr>
          </thead>
          <tbody>
            {buckets
              .filter((b) => b.issuedCount > 0)
              .map((b) => (
                <tr key={b.startAt}>
                  <td>{formatTime(new Date(b.startAt).toISOString())}</td>
                  <td>{b.issuedCount.toLocaleString()}</td>
                  <td>{b.cumulativeCount.toLocaleString()}</td>
                </tr>
              ))}
          </tbody>
        </table>
      </details>
    </figure>
  );
}
