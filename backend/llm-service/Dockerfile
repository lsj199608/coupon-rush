# llm-service 이미지 (compose 의 llm 프로필). 빌드 컨텍스트는 backend/ (멀티모듈 루트)
#   docker compose --profile llm build   (infra/ 에서)
#
# 1단계: Gradle 로 bootJar 만 만든다 (테스트는 로컬/CI 에서 — 이미지 빌드에 Docker 안의 Docker 가 필요해지므로)
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /workspace

# 의존성 계층을 소스와 분리 — 빌드 설정이 그대로면 소스만 바뀌어도 의존성을 다시 받지 않는다
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
# settings.gradle 이 모든 모듈을 include 하므로 모듈 build.gradle 은 전부 넣는다 (8단계에서 네 서비스 Dockerfile 모양을 맞춤)
COPY coupon-api/build.gradle coupon-api/build.gradle
COPY llm-service/build.gradle llm-service/build.gradle
COPY mcp-server/build.gradle mcp-server/build.gradle
COPY web-chat-service/build.gradle web-chat-service/build.gradle
COPY coupon-batch/build.gradle coupon-batch/build.gradle
COPY libs/llm-contract/build.gradle libs/llm-contract/build.gradle
COPY libs/web-chat-contract/build.gradle libs/web-chat-contract/build.gradle
RUN chmod +x gradlew && ./gradlew :llm-service:dependencies --no-daemon -q > /dev/null

COPY libs/llm-contract/src libs/llm-contract/src
COPY llm-service/src llm-service/src
RUN ./gradlew :llm-service:bootJar --no-daemon -q

# 2단계: 실행 이미지 (JRE + 헬스체크용 curl, root 아닌 사용자)
FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 app
WORKDIR /app
COPY --from=build /workspace/llm-service/build/libs/llm-service-*.jar app.jar
USER app

# 8081 은 헬스체크(actuator)용 — compose 에서 호스트로 열지 않는다 (공개 API 없음)
EXPOSE 8081
# 10-1: 관리 포트 — /actuator/health(전체 상태)·/actuator/prometheus(지표). 문서용 표시일 뿐 compose 는 호스트로 열지 않는다
EXPOSE 9081
# 헬스체크는 관리 포트의 전체 상태(DB·Redis 등 포함)를 본다 — 10-1에서 /actuator/health 가 관리 포트로 옮겨 갔다
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
    CMD curl -fs http://localhost:9081/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
