import { isAxiosError } from 'axios';
import type { ApiError } from './client';

/**
 * 백엔드 에러 코드 → 사용자 메시지. 화면에서 메시지를 직접 만들지 않고 여기서만 정한다.
 * (코드는 백엔드 global/error/ErrorCode, 컨슈머 FAILED 사유와 이름이 같다)
 */
const MESSAGES: Record<string, string> = {
  // 발급 요청 거절 (Redis 판정 단계, 즉시 응답)
  COUPON_SOLD_OUT: '아쉽게도 쿠폰이 모두 소진되었어요.',
  COUPON_ALREADY_ISSUED: '이미 발급받은 쿠폰이에요.',
  COUPON_NOT_IN_PERIOD: '지금은 발급 기간이 아니에요.',
  COUPON_NOT_FOUND: '이벤트를 찾을 수 없어요.',
  COUPON_STOCK_NOT_READY: '발급 준비 중이에요. 잠시 후 다시 시도해 주세요.',
  COUPON_ISSUE_UNAVAILABLE: '요청이 몰려 접수하지 못했어요. 잠시 후 다시 시도해 주세요.',
  COUPON_ISSUE_CONFLICT: '요청이 몰려 발급하지 못했어요. 잠시 후 다시 시도해 주세요.',
  ISSUE_REQUEST_NOT_FOUND: '발급 결과를 확인할 수 없어요. 내 쿠폰에서 확인해 주세요.',
  // 인증
  UNAUTHORIZED: '로그인이 필요해요.',
  TOKEN_EXPIRED: '로그인이 만료되었어요. 다시 로그인해 주세요.',
  TOKEN_INVALID: '로그인이 만료되었어요. 다시 로그인해 주세요.',
  TOKEN_REVOKED: '로그아웃된 상태예요. 다시 로그인해 주세요.',
  FORBIDDEN: '권한이 없어요.',
  INVALID_INPUT: '요청 값이 올바르지 않아요.',
  // 관리자 문구 생성 (접수 단계에서 바로 거절)
  LLM_RATE_LIMITED: '문구 생성은 1분에 5번까지예요. 잠시 후 다시 시도해 주세요.',
  LLM_DAILY_LIMIT_EXCEEDED: '오늘 문구 생성 횟수(50번)를 모두 썼어요. 내일 다시 시도해 주세요.',
  LLM_BUDGET_EXCEEDED: '오늘 문구 생성 예산을 모두 썼어요. 내일 다시 시도하거나 직접 입력해 주세요.',
  LLM_REQUEST_UNAVAILABLE: '문구 생성 요청을 접수하지 못했어요. 잠시 후 다시 시도해 주세요.',
  LLM_REQUEST_NOT_FOUND: '문구 생성 결과를 찾을 수 없어요. 다시 생성해 주세요.',
  // 자연어 검색 (한도·예산·장애는 에러가 아니라 키워드 검색 결과로 온다 — SEARCH_FALLBACK_MESSAGES)
  EVENT_SEARCH_NOT_FOUND: '검색 결과를 찾을 수 없어요. 다시 검색해 주세요.',
  // 챗봇 (질문 접수 단계에서 바로 거절)
  CHATBOT_SESSION_NOT_FOUND: '대화를 찾을 수 없어요. 새 대화를 시작해 주세요.',
  CHATBOT_TURN_NOT_FOUND: '대화를 찾을 수 없어요. 새 대화를 시작해 주세요.',
  CHATBOT_TURN_IN_PROGRESS: '앞 질문의 답을 기다리는 중이에요. 답이 온 뒤에 보내 주세요.',
  CHATBOT_RATE_LIMITED: '질문은 1분에 5번까지예요. 잠시 후 다시 보내 주세요.',
  CHATBOT_DAILY_LIMIT_EXCEEDED: '오늘 질문 횟수(50번)를 모두 썼어요. 내일 다시 이용해 주세요.',
  CHATBOT_BUDGET_EXCEEDED: '오늘 AI 사용량을 모두 써서 지금은 답할 수 없어요. 내일 다시 이용해 주세요.',
  CHATBOT_UNAVAILABLE: '질문을 보내지 못했어요. 잠시 후 다시 보내 주세요.',
  // 이벤트 채팅방 — 내 메시지 거절(/user/queue/errors, 백엔드 web-chat-service WebChatErrorCode)과 지난 대화 조회
  WEB_CHAT_INVALID_MESSAGE: '메시지를 보내지 못했어요. 다시 보내 주세요.',
  WEB_CHAT_EMPTY_MESSAGE: '메시지를 입력해 주세요.',
  WEB_CHAT_MESSAGE_TOO_LONG: '메시지는 500자까지 보낼 수 있어요.',
  WEB_CHAT_RATE_LIMITED: '메시지를 너무 빨리 보내고 있어요. 잠시 후 다시 보내 주세요.',
  WEB_CHAT_UNAVAILABLE: '메시지를 보내지 못했어요. 잠시 후 다시 보내 주세요.',
  WEB_CHAT_INVALID_REQUEST: '요청 값이 올바르지 않아요.',
  WEB_CHAT_HISTORY_UNAVAILABLE: '지난 대화를 불러오지 못했어요. 지금 대화는 계속할 수 있어요.',
  // 채팅 연결 티켓 (coupon-api)
  WEB_CHAT_TICKET_UNAVAILABLE: '채팅 로그인 확인에 실패했어요. 잠시 후 다시 시도해 주세요.',
};

/** 채팅 거절 코드(연결 유지) → 메시지. 모르는 코드면 보내지 못했다는 일반 안내 */
export function webChatRejectionMessage(code: string): string {
  return MESSAGES[code] ?? MESSAGES.WEB_CHAT_UNAVAILABLE;
}

/** 키워드 검색으로 대신한 이유(FALLBACK.fallbackReason, 백엔드 SearchFallbackReason) → 안내 */
const SEARCH_FALLBACK_MESSAGES: Record<string, string> = {
  RATE_LIMITED: 'AI 검색을 너무 자주 써서 이번엔 단어로 찾았어요. 잠시 후 다시 써 보세요.',
  BUDGET_EXCEEDED: '오늘 AI 검색 사용량을 모두 써서 단어로 찾았어요.',
  TIMEOUT: 'AI 검색이 오래 걸려 단어로 찾았어요.',
  LLM_UNAVAILABLE: 'AI 검색이 잠시 원활하지 않아 단어로 찾았어요.',
};

/** 문구 생성 실패 사유(FAILED.failureReason, 백엔드 LlmFailureReason) → 메시지 */
const LLM_FAILURE_MESSAGES: Record<string, string> = {
  LLM_UNAVAILABLE: 'AI 문구 생성이 잠시 원활하지 않아요. 잠시 후 다시 시도해 주세요.',
  BUDGET_EXCEEDED: MESSAGES.LLM_BUDGET_EXCEEDED,
  INVALID_OUTPUT: '쓸 만한 문구를 만들지 못했어요. 다시 시도해 주세요.',
  CONTENT_REFUSED: '이 내용으로는 문구를 만들 수 없어요. 키워드를 바꿔 주세요.',
  TIMEOUT: '문구 생성이 너무 오래 걸려 중단했어요. 다시 시도해 주세요.',
  PUBLISH_FAILED: MESSAGES.LLM_REQUEST_UNAVAILABLE,
};

/** 챗봇 답 실패 사유(FAILED.failureReason, 백엔드 LlmFailureReason) → 말풍선 안내 */
const CHATBOT_FAILURE_MESSAGES: Record<string, string> = {
  LLM_UNAVAILABLE: '지금은 답을 만들 수 없어요. 잠시 후 다시 보내 주세요.',
  BUDGET_EXCEEDED: MESSAGES.CHATBOT_BUDGET_EXCEEDED,
  INVALID_OUTPUT: '답을 제대로 만들지 못했어요. 다시 보내 주세요.',
  CONTENT_REFUSED: '이 질문에는 답할 수 없어요. 다르게 물어봐 주세요.',
  TIMEOUT: '답이 너무 오래 걸려 멈췄어요. 다시 보내 주세요.',
  PUBLISH_FAILED: MESSAGES.CHATBOT_UNAVAILABLE,
};

/** 컨슈머가 DB 저장에 실패한 사유(FAILED.failureReason) → 메시지 */
const FAILURE_REASON_MESSAGES: Record<string, string> = {
  COUPON_ALREADY_ISSUED: MESSAGES.COUPON_ALREADY_ISSUED,
  PUBLISH_CANCELLED: '접수가 취소되었어요. 다시 시도해 주세요.',
  RETRY_EXHAUSTED: '발급 처리 중 문제가 생겼어요. 잠시 후 다시 시도해 주세요.',
  DATA_INTEGRITY_VIOLATION: '발급 처리 중 문제가 생겼어요. 잠시 후 다시 시도해 주세요.',
  STOCK_MISMATCH: '발급 처리 중 문제가 생겼어요. 잠시 후 다시 시도해 주세요.',
};

/**
 * 관리자 결과 통계(9단계)에 보이는 실패 사유 설명 — 회원용 메시지(위)와 달리 무슨 일이 있었는지를 적는다.
 * UNKNOWN = 사유 없이 FAILED 로 남은 요청 (배치가 붙인 이름)
 */
const FAILURE_REASON_ADMIN_LABELS: Record<string, string> = {
  COUPON_ALREADY_ISSUED: 'DB에 이미 발급 이력 (Redis 판정과 어긋남)',
  PUBLISH_CANCELLED: 'Kafka 발행 실패로 취소된 요청',
  RETRY_EXHAUSTED: 'DB 저장 재시도를 모두 실패 (DLT)',
  DATA_INTEGRITY_VIOLATION: 'DB 제약 위반 (회원 없음 등)',
  STOCK_MISMATCH: 'DB 재고 카운터 불일치',
  UNKNOWN: '사유 기록 없음',
};

export function failureReasonAdminLabel(reason: string): string {
  return FAILURE_REASON_ADMIN_LABELS[reason] ?? reason;
}

const GENERIC = '문제가 생겼어요. 잠시 후 다시 시도해 주세요.';
const NETWORK = '서버에 연결할 수 없어요. 네트워크를 확인해 주세요.';

/** 다시 눌러도 결과가 바뀌지 않는 거절 — 재시도 버튼을 보여주지 않는다 */
const FINAL_CODES = new Set(['COUPON_SOLD_OUT', 'COUPON_ALREADY_ISSUED', 'COUPON_NOT_IN_PERIOD', 'COUPON_NOT_FOUND']);

export function errorCodeOf(error: unknown): string | undefined {
  if (isAxiosError<ApiError>(error)) {
    return error.response?.data?.code;
  }
  return undefined;
}

export function errorMessageOf(error: unknown): string {
  if (isAxiosError(error) && !error.response) {
    return NETWORK;
  }
  const code = errorCodeOf(error);
  return (code && MESSAGES[code]) || GENERIC;
}

/**
 * 입력 검증 실패(400 INVALID_INPUT)는 서버가 어떤 필드가 왜 틀렸는지 message 에 담아 준다 → 그대로 보여 준다.
 * (관리자 폼처럼 사용자가 값을 고쳐야 하는 화면용. 그 밖의 코드는 errorMessageOf 와 같다)
 */
export function formErrorMessageOf(error: unknown): string {
  if (isAxiosError<ApiError>(error) && error.response?.data?.code === 'INVALID_INPUT' && error.response.data.message) {
    return `입력값을 확인해 주세요. (${error.response.data.message})`;
  }
  return errorMessageOf(error);
}

export function failureReasonMessage(reason: string | undefined): string {
  return (reason && FAILURE_REASON_MESSAGES[reason]) || GENERIC;
}

export function llmFailureMessage(reason: string | null | undefined): string {
  return (reason && LLM_FAILURE_MESSAGES[reason]) || GENERIC;
}

export function chatbotFailureMessage(reason: string | null | undefined): string {
  return (reason && CHATBOT_FAILURE_MESSAGES[reason]) || GENERIC;
}

export function searchFallbackMessage(reason: string | null | undefined): string {
  return (reason && SEARCH_FALLBACK_MESSAGES[reason]) || 'AI 검색을 쓸 수 없어 단어로 찾았어요.';
}

export function isFinalRejection(code: string | undefined): boolean {
  return code !== undefined && FINAL_CODES.has(code);
}
