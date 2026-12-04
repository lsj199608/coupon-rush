#!/bin/sh
# 배치 전용 계정 coupon_batch 를 "접속할 수 있게" 만든다 (9단계, coupon-batch 모듈이 이 계정으로 coupon_rush 에 접속).
#
# 이 스크립트가 하는 일은 계정 + 비밀번호뿐. 어떤 표를 읽고 쓸지(권한)와 batch 스키마는 coupon-api 의 Flyway V12 가 정한다
#   (통계 표가 Flyway 로 생기므로, DB 를 처음 만들 때 도는 이 스크립트 시점에는 아직 GRANT 할 표가 없다).
#   어느 쪽이 먼저 돌아도 된다: V12 는 계정이 없으면 NOLOGIN 으로 만들고, 이 스크립트는 계정이 있으면 LOGIN + 비밀번호만 맞춘다.
#
# 언제 실행되나: Postgres 컨테이너가 "빈 볼륨으로 처음" 만들어질 때 docker-entrypoint-initdb.d 에서 자동으로 1회.
#   이미 있는 볼륨에서는 돌지 않는다 → 직접 한 번 실행 (README "환경변수"의 COUPON_BATCH_DB_PASSWORD):
#   docker exec coupon-rush-postgres sh /docker-entrypoint-initdb.d/30-coupon-batch-db.sh
# 여러 번 실행해도 된다. web_chat 스크립트와 달리 **실행할 때마다 비밀번호를 .env 값으로 맞춘다**
#   (V12 가 먼저 만든 NOLOGIN 계정에도 비밀번호를 넣어야 해서 — 비밀번호를 바꾸려면 .env 를 고치고 다시 실행).
set -eu

: "${COUPON_BATCH_DB_PASSWORD:?COUPON_BATCH_DB_PASSWORD 가 필요합니다 (infra/.env)}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v batch_password="$COUPON_BATCH_DB_PASSWORD" <<'EOSQL'
SELECT 'CREATE ROLE coupon_batch NOLOGIN'
 WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'coupon_batch')\gexec
-- 슈퍼유저·DB 생성·계정 생성 권한 없음을 명시 (기본값이지만 의도를 적어 둠)
ALTER ROLE coupon_batch LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'batch_password';
EOSQL

echo "coupon_batch 계정 준비 완료 — 접속(CONNECT)·표 권한은 coupon-api 를 (다시) 띄울 때 Flyway V12 가 준다. 그 전에는 permission denied for database"
