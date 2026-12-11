-- 7단계 E2: 의미 검색용 쿠폰 벡터 (embedding-service 가 "이름 + 설명"을 계산, coupon-api 가 저장)
-- 원본(coupons)에서 계산한 "파생 데이터"라 언제든 다시 만들 수 있다 → 쿠폰당 한 줄, 다시 계산하면 덮어쓴다.
-- ON DELETE CASCADE: 파생 데이터라 원본 쿠폰이 사라지면 함께 사라져도 된다 (V11 통계 표와 같은 이유)
-- model = "이름@버전" — 지금 모델과 다르면 채우기 스케줄러가 다시 계산한다.
-- vector(768) = ko-sroberta-multitask 출력 크기. 크기가 다른 모델로 바꾸려면 새 마이그레이션이 필요하다.
-- 인덱스(HNSW)는 이벤트가 많아지면 — 지금은 수십 개라 전체 비교가 더 빠르다.

-- compose·k8s 는 초기화 스크립트(infra/postgres/init.sql)가 이미 만들지만, 테스트 DB·새 DB 에서도 이 마이그레이션 하나로 되게
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE coupon_embeddings
(
    coupon_id  BIGINT                      PRIMARY KEY REFERENCES coupons (id) ON DELETE CASCADE,
    model      VARCHAR(100)                NOT NULL,
    embedding  vector(768)                 NOT NULL,
    updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
);
