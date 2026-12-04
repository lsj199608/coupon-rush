import { Link, useParams } from 'react-router-dom';
import type { CouponEvent } from '../api/coupons';
import { errorCodeOf } from '../api/errors';
import { NotFoundPage } from './NotFoundPage';
import { useAuth } from '../auth/AuthContext';
import { IssuePanel } from '../components/IssuePanel';
import { QueryState } from '../components/QueryState';
import { StatusBadge } from '../components/StatusBadge';
import { WebChatPanel } from '../components/WebChatPanel';
import { useEventQuery } from '../hooks/useEvents';
import { statusAt, useServerNow } from '../hooks/useServerClock';
import { formatCountdown, formatDateTime } from '../utils/format';
import { adminEventStatsPath } from '../routes';

export function EventDetailPage() {
  const id = Number(useParams().id);
  const validId = Number.isSafeInteger(id) && id > 0;
  const query = useEventQuery(id, { live: validId });

  // /events/abc 같은 주소는 쿼리가 꺼져(enabled=false) 영원히 로딩으로 남으므로 먼저 404로 돌린다.
  // 없는 이벤트(404)도 [다시 시도]가 의미 없으므로 같은 404 화면.
  if (!validId || errorCodeOf(query.error) === 'COUPON_NOT_FOUND') {
    return <NotFoundPage message="이벤트를 찾을 수 없어요." />;
  }

  return (
    <section>
      <QueryState query={query} loadingLabel="이벤트를 불러오는 중…">
        {(event) => <EventDetail event={event} />}
      </QueryState>
    </section>
  );
}

function EventDetail({ event }: { event: CouponEvent }) {
  // 응답 이후에도 시간이 흐르므로 상태는 서버 시계 기준 "지금"으로 다시 계산한다 → 오픈 순간 버튼이 바로 켜진다
  const now = useServerNow(event.serverTime);
  const status = statusAt(event, now);
  const untilOpen = new Date(event.issueStartAt).getTime() - now;
  const { user } = useAuth();

  return (
    <>
      <div className="detail-head">
        <StatusBadge status={status} />
        <h1>{event.name}</h1>
        {event.description && <p className="event-description">{event.description}</p>}
        {user?.role === 'ADMIN' && status === 'ENDED' && (
          <p>
            <Link to={adminEventStatsPath(event.id)}>결과 통계 보기 (관리자)</Link>
          </p>
        )}
      </div>
      <dl className="detail-info">
        <dt>발급 기간</dt>
        <dd>
          {formatDateTime(event.issueStartAt)} ~ {formatDateTime(event.issueEndAt)}
        </dd>
        <dt>남은 수량</dt>
        <dd>
          <strong>{event.remainingQuantity.toLocaleString()}</strong> / {event.totalQuantity.toLocaleString()}
        </dd>
      </dl>
      {status === 'UPCOMING' && (
        <p className="countdown" aria-live="polite">
          오픈까지 <strong>{formatCountdown(untilOpen)}</strong>
        </p>
      )}
      <IssuePanel couponId={event.id} status={status} remainingQuantity={event.remainingQuantity} />
      <EventWebChat eventId={event.id} />
    </>
  );
}

/**
 * 채팅방은 로그인 상태가 정해진 뒤에 연결한다 — 세션 복원 중(loading)에 비로그인으로 붙었다가 곧바로 다시 연결하지 않게.
 * key = 이벤트 ID: 다른 이벤트로 넘어가면 받은 메시지·연결을 새로 시작한다.
 */
function EventWebChat({ eventId }: { eventId: number }) {
  const { status, user } = useAuth();
  if (status === 'loading') return null;
  const userId = status === 'authenticated' && user !== undefined ? user.id : null;
  return <WebChatPanel key={eventId} eventId={eventId} userId={userId} />;
}
