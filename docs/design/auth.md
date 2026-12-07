# 회원 · 인증

소셜 로그인, JWT, 프론트의 토큰 처리.

> 2026-12-07 CLAUDE.md에서 옮긴 기록이다 (글은 그대로, 제목 단계만 조정). 규칙·명령·주의사항 요약은 CLAUDE.md에 있다.

## 회원 / 소셜 로그인
- 회원 식별 키는 (provider, providerId). 닉네임은 바뀔 수 있어 식별에 쓰지 않고 로그인마다 갱신.
  이메일은 nullable. 테이블명 users ("user"는 PostgreSQL 예약어).
  같은 사람이 다른 제공자로 로그인하면 별도 회원 (이메일로 계정 자동 병합 안 함 — 계정 탈취 위험).
- 제공자 공통 규칙(기본 닉네임 "{registrationId}_{id}", 50자 자르기, 빈 이메일 무시)은 AbstractOAuth2UserInfo에.
  구현체는 응답에서 값을 꺼내는 위치만 정의. 새 제공자 = 구현체 + OAuth2Provider 값 + Factory switch 분기
  + CHECK 제약 마이그레이션.
- 구글은 scope에 openid를 넣지 않는다 (넣으면 OidcUserService로 빠져 CustomOAuth2UserService를 안 탐).
  구글 이메일은 email_verified=true일 때만 저장. 네이버는 user-name-attribute=response (중첩 응답).
- 콜백 URL: http://localhost:8080/login/oauth2/code/{kakao|naver|google} (각 콘솔에 등록)

## 인증 (JWT)
- Security: 기본은 전부 인증 필요. 공개 경로는 /actuator/health·/actuator/prometheus(관리 포트 9080에만 있음, 10-1)·/livez·/readyz, POST /api/auth/refresh, GET /api/coupons, GET /api/coupons/*,
  POST /api/coupons/search, GET /api/coupons/search/* (A3).
  /api/admin/**는 ROLE_ADMIN. stateless, CSRF/폼로그인 off (OAuth2 state 보관에만 세션 잠깐 사용).
- 챗봇 /api/chatbot/** (C1)은 로그인 필요 — 기본 규칙(anyRequest().authenticated())이라 SecurityConfig에 따로 없다.
- 서비스 간 내부 API /internal/** (B2): X-Internal-Token = INTERNAL_API_TOKEN이면 ROLE_INTERNAL_SERVICE (InternalServiceAuthenticationFilter).
  사용자 JWT(ADMIN 포함)로는 403 — 경로의 userId를 그대로 믿는 API라서. 토큰은 /internal/**에서만 동작(사용자 API에 못 씀), 미설정이면 전부 401(닫힘),
  비교는 MessageDigest.isEqual. Vite 프록시는 /api만 넘기므로 브라우저에서 닿지 않고, 배포 시 리버스 프록시도 /internal/**을 내보내지 않는다.
- JWT에는 userId(sub), token_type(access|refresh), jti만 담고 access에만 role 추가. 개인정보는 넣지 않는다.
  token_type으로 refresh를 Bearer로 쓰는 것(또는 반대)을 막는다.
- 토큰 전달 (6단계에서 변경): **URL에는 토큰을 싣지 않는다.** 로그인 성공 시 refresh만 HttpOnly 쿠키로 심고
  프론트 콜백(/oauth/callback)으로 리다이렉트 → 프론트가 POST /api/auth/refresh로 access를 받아 **메모리에만** 둔다.
  (예전 방식 #accessToken= fragment는 방문 기록·주소창·페이지의 모든 스크립트에 노출돼서 제거. 새로고침 복원도 같은 refresh 호출)
  로그인 실패는 #error=login_failed (에러 코드만).
  refresh 쿠키: refresh_token, HttpOnly, Path=/api/auth, SameSite=Strict, Secure는 AUTH_COOKIE_SECURE.
  배포 시 프론트/백엔드가 다른 사이트면 SameSite=None + Secure로 바꿔야 한다.
- Redis 키: refresh:{userId} → SHA-256(refresh token), TTL 14d (사용자당 1개, 재로그인 시 이전 기기 무효)
  blacklist:{jti} → 로그아웃된 access token, TTL = 남은 유효시간. JwtAuthenticationFilter가 매 요청 확인.
- refresh 시 role은 DB에서 다시 읽는다. refresh token rotation은 아직 안 함 (추후 선택).
- 인증 실패: 401은 JsonAuthenticationEntryPoint (UNAUTHORIZED / TOKEN_EXPIRED / TOKEN_INVALID / TOKEN_REVOKED /
  REFRESH_TOKEN_*), 403은 JsonAccessDeniedHandler (FORBIDDEN). 필터 자체는 응답하지 않고 사유만 request attribute에 남긴다.
- JwtAuthenticationFilter는 @Component로 등록하지 않는다 (서블릿 필터 자동 등록으로 두 번 실행되는 것 방지).

## 인증 토큰 처리 방식과 이유

| 토큰 | 어디에 | 누가 다루나 | 이유 |
|---|---|---|---|
| access (30분) | **JS 메모리 변수**(api/tokenStore.ts)에만 | axios 인터셉터가 `Authorization: Bearer` 첨부 | localStorage·sessionStorage는 XSS 스크립트가 읽을 수 있다. 메모리는 새로고침하면 사라지지만 refresh로 다시 받으면 된다 |
| refresh (14일) | **HttpOnly 쿠키** `refresh_token` (Path=/api/auth, SameSite=Strict) | 브라우저만 (JS가 읽을 수 없음) | 탈취되면 오래 쓰이는 토큰이라 스크립트 접근 자체를 막는다. Path로 /api/auth 요청에만 실리고, SameSite=Strict로 다른 사이트발 요청(CSRF)에는 안 실린다 |

- **URL에 토큰을 싣지 않는다** (6단계에서 변경). 예전 `#accessToken=` fragment는 방문 기록·주소창·페이지의 모든 스크립트에 노출됐다.
  지금은 백엔드가 로그인 성공 시 refresh 쿠키만 심고 `/oauth/callback`으로 보낸다 → 프론트가 POST /api/auth/refresh로 access를 받는다.
  로그인 실패는 `#error=login_failed` (에러 코드만).
- **로그인 흐름**: [카카오로 로그인] → (location.assign) /oauth2/authorization/kakao → 제공자 → 8080 /login/oauth2/code/kakao
  → 백엔드가 회원 저장 + refresh 쿠키 → 5173/oauth/callback → refresh → access(메모리) → GET /api/users/me → 원래 화면.
  돌아갈 경로는 sessionStorage(coupon-rush:return-to)에 저장 (토큰이 아니라 경로만).
- **세션 복원**: 새로고침하면 메모리 access가 사라지므로 AuthProvider가 앱 시작 시 POST /api/auth/refresh 1회 → 성공하면 GET /api/users/me(['me']).
  상태: loading(복원 중) / authenticated / anonymous. refresh는 됐는데 /me가 실패해도 anonymous.
- **axios 인터셉터**(api/client.ts): 401이면 refresh 후 원래 요청을 **한 번만** 재시도(_retried).
  refresh는 **single-flight** — 동시 401 여러 개, StrictMode 이중 effect, 콜백 페이지와 앱 시작 복원이 겹쳐도 refresh 요청은 1번.
  /api/auth/* 자체의 401은 재발급하지 않음(무한 루프 방지). refresh 실패 → 토큰 삭제 + tokenStore.notifySessionExpired()
  → AuthContext가 anonymous로 → ProtectedRoute가 /login으로.
- 로그아웃: POST /api/auth/logout(서버가 refresh 삭제·쿠키 만료·access 블랙리스트) → 실패해도 메모리 토큰과 Query 캐시는 지운다.
- **같은 출처 + 프록시**: 개발 서버 5173이 /api, /oauth2, /login/oauth2를 8080으로 프록시 → 브라우저에겐 전부 localhost:5173
  → CORS 설정 불필요, SameSite=Strict 쿠키도 그대로 실린다. axios는 baseURL 없이 상대 경로. 백엔드에 CORS 설정을 추가하지 않는다
  (배포 때도 같은 도메인 + 리버스 프록시로 같은 구조 유지. 다른 사이트로 나누면 SameSite=None + Secure + CORS가 필요해진다).
- **프록시 규칙은 경로 앞부분 일치라 화면 경로와 겹치면 안 된다.** '/login' 전체를 넘겼더니 로그인 화면을 새로고침할 때 백엔드의 401 JSON이 보였다
  → 실제로 쓰는 /login/oauth2(OAuth 콜백)만 넘긴다. 화면 경로는 src/routes.ts(ROUTES)에 모으고 src/routes.test.ts가 겹침을 검사한다.
- /oauth2, /login/oauth2 프록시는 **changeOrigin: true** — Spring이 Host로 redirect_uri를 만들기 때문에 8080이 되어야 콘솔 등록 주소와 일치
  (false면 redirect_uri가 5173이 되어 "등록되지 않은 redirect_uri" 오류). 쿠키는 포트를 구분하지 않아서(localhost) 5173의 refresh 요청에도 실린다.
