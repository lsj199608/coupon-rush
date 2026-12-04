# coupon-batch 이미지 (9단계 Kubernetes CronJob). 빌드 컨텍스트는 backend/ (멀티모듈 루트)
#   docker build -f backend/coupon-batch/Dockerfile -t coupon-rush/coupon-batch:local backend   (저장소 루트에서)
# 구조는 다른 백엔드 Dockerfile 과 같다. 다른 모듈에 의존하지 않는다.
# 웹 서버가 아니라 실행하고 끝나는 프로세스라 포트·HEALTHCHECK·curl 이 없다 (성공/실패는 종료 코드 0/1)
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /workspace

COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY coupon-api/build.gradle coupon-api/build.gradle
COPY llm-service/build.gradle llm-service/build.gradle
COPY mcp-server/build.gradle mcp-server/build.gradle
COPY web-chat-service/build.gradle web-chat-service/build.gradle
COPY coupon-batch/build.gradle coupon-batch/build.gradle
COPY libs/llm-contract/build.gradle libs/llm-contract/build.gradle
COPY libs/web-chat-contract/build.gradle libs/web-chat-contract/build.gradle
RUN chmod +x gradlew && ./gradlew :coupon-batch:dependencies --no-daemon -q > /dev/null

COPY coupon-batch/src coupon-batch/src
RUN ./gradlew :coupon-batch:bootJar --no-daemon -q

FROM eclipse-temurin:21-jre-jammy
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /workspace/coupon-batch/build/libs/coupon-batch-*.jar app.jar
USER app

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
