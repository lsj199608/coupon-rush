import { Link, useParams } from 'react-router-dom';
import type { CouponStats, CouponStatsSummary } from '../api/admin';
import { errorCodeOf, failureReasonAdminLabel } from '../api/errors';
import { IssueTimelineChart } from '../components/IssueTimelineChart';
import { QueryState } from '../components/QueryState';
import { useCouponStatsQuery } from '../hooks/useAdminEvents';
import { eventPath } from '../routes';
import { formatDateTime } from '../utils/format';
import { formatDuration } from '../utils/stats';
import { NotFoundPage } from './NotFoundPage';

/**
 * 관리자 결과 통계 (9단계 E6). 숫자는 coupon-batch 가 이벤트가 끝난 다음 날 새벽 3시(KST)에 집계한 값이다 —
 * 실시간 숫자가 아니라 "끝난 이벤트의 확정 결과"라서 화면도 다시 읽지 않는다.
 */
export function AdminEventStatsPage() {
  const id = Number(useParams().id);
  const validId = Number.isSafeInteger(id) && id > 0;
  const query = useCouponStatsQuery(id, validId);

  if (!validId || errorCodeOf(query.error) === 'COUPON_NOT_FOUND') {
    return <NotFoundPage message="이벤트를 찾을 수 없어요." />;
  }

  return (
    <section className="stats-page">
      <QueryState query={query} loadingLabel="결과 통계를 불러오는 중…">
        {(stats) => <Stats stats={stats} />}
      </QueryState>
    </section>
  );
}

function Stats({ stats }: { stats: CouponStats }) {
  return (
    <>
      <div className="detail-head">
        <p className="muted">
          <Link to={eventPath(stats.couponId)}>← 이벤트 화면</Link>
        </p>
        <h1>{stats.name} — 결과 통계</h1>
        <p className="muted">
          발급 기간 {formatDateTime(stats.issueStartAt)} ~ {formatDateTime(stats.issueEndAt)}
        </p>
      </div>
      {stats.aggregated && stats.summary ? (
        <>
          <Summary summary={stats.summary} totalQuantity={stats.totalQuantity} />
          {stats.minutes.length > 0 ? (
            <IssueTimelineChart minutes={stats.minutes} />
          ) : (
            <p className="muted">발급된 쿠폰이 없어 그래프가 없어요.</p>
          )}
          <Failures stats={stats} />
          <p className="muted stats-footnote">집계 시각 {formatDateTime(stats.summary.aggregatedAt)} (매일 새벽 3시 배치)</p>
        </>
      ) : (
        <p className="notice">
          아직 집계 전이에요. 이벤트가 끝난 다음 날 새벽 3시(한국 시각)에 결과 집계 배치가 돌면 여기에 나타나요.
        </p>
      )}
    </>
  );
}

function Summary({ summary, totalQuantity }: { summary: CouponStatsSummary; totalQuantity: number }) {
  const rate = totalQuantity > 0 ? Math.round((summary.issuedCount / totalQuantity) * 100) : 0;
  return (
    <dl className="stats-tiles">
      <div>
        <dt>발급</dt>
        <dd>
          <strong>{summary.issuedCount.toLocaleString()}</strong> / {totalQuantity.toLocaleString()}
          <span className="muted"> ({rate}%)</span>
        </dd>
      </div>
      <div>
        <dt>오픈 → 매진</dt>
        <dd>
          {summary.soldOutMillis !== null ? <strong>{formatDuration(summary.soldOutMillis)}</strong> : <strong>매진 안 됨</strong>}
        </dd>
      </div>
      <div>
        <dt>첫 발급 / 마지막 발급</dt>
        <dd>
          {summary.firstIssuedAt ? formatDateTime(summary.firstIssuedAt) : '-'}
          <br />
          {summary.lastIssuedAt ? formatDateTime(summary.lastIssuedAt) : '-'}
        </dd>
      </div>
      <div>
        <dt>처리 결과 (비동기 요청)</dt>
        <dd>
          성공 <strong>{summary.completedRequestCount.toLocaleString()}</strong> · 실패{' '}
          <strong>{summary.failedRequestCount.toLocaleString()}</strong>
        </dd>
      </div>
    </dl>
  );
}

function Failures({ stats }: { stats: CouponStats }) {
  return (
    <div className="stats-failures">
      <h2>실패 사유</h2>
      <p className="muted">
        DB 저장 단계에서 실패한 요청만 셉니다. 소진·이미 발급 같은 즉시 거절(Redis 판정)은 기록하지 않아 여기에 없어요.
      </p>
      {stats.failures.length === 0 ? (
        <p>실패한 요청이 없어요.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th scope="col">사유</th>
              <th scope="col">건수</th>
            </tr>
          </thead>
          <tbody>
            {stats.failures.map((f) => (
              <tr key={f.reason}>
                <td>
                  {failureReasonAdminLabel(f.reason)} <code>{f.reason}</code>
                </td>
                <td>{f.requestCount.toLocaleString()}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}
