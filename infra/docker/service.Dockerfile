# ==============================================================================
#  通用 Java 服务镜像（多阶段构建）
#
#  设计要点：build 阶段与 SERVICE 无关 → BuildKit 会缓存该层，
#            6 个服务共用一次 Maven 构建，而不是各建一次。
#
#  用法（由 docker-compose 调用，不要手工执行）：
#    docker build -f infra/docker/service.Dockerfile --build-arg SERVICE=m1-seat .
#
#  注意：Git 元信息（GIT_COMMIT_ID / GIT_COMMIT_BRANCH）通过「运行时环境变量」注入，
#       不作为 build arg —— 否则每次提交都会让镜像构建缓存失效。
# ==============================================================================

ARG MAVEN_IMAGE=maven:3.9-eclipse-temurin-17
ARG JRE_IMAGE=eclipse-temurin:17-jre-jammy

# ------------------------------------------------------------------------------
# 构建阶段（与 SERVICE 无关，全服务共用）
# ------------------------------------------------------------------------------
FROM ${MAVEN_IMAGE} AS build

WORKDIR /workspace
COPY infra/docker/maven-build.sh /opt/csp/maven-build.sh
ARG CSP_MAVEN_CONNECT_TIMEOUT_MS=10000
ARG CSP_MAVEN_READ_TIMEOUT_MS=30000
ARG CSP_MAVEN_PHASE_TIMEOUT_SECONDS=600
ARG CSP_MAVEN_CACHE_SCOPE=csp-maven-local-official
ARG CSP_MAVEN_POLICY_SHA256=official-default

# 先复制全部 POM，让依赖下载层可被缓存
COPY pom.xml ./
COPY services/d-identity/pom.xml services/d-identity/
COPY services/d-space/pom.xml    services/d-space/
COPY services/d-notify/pom.xml   services/d-notify/
COPY services/m1-seat/pom.xml    services/m1-seat/
COPY services/m2-room/pom.xml    services/m2-room/
COPY services/m3-ticket/pom.xml  services/m3-ticket/

# Dependency download failure is a build failure; never mask unavailable repositories.
RUN --mount=type=secret,id=csp_maven_settings \
    --mount=type=cache,id=${CSP_MAVEN_CACHE_SCOPE},target=/root/.m2/repository,sharing=locked \
    bash /opt/csp/maven-build.sh go-offline

# 复制源码并整体打包（一次构建产出 6 个 jar）
COPY services/ services/
RUN --mount=type=secret,id=csp_maven_settings \
    --mount=type=cache,id=${CSP_MAVEN_CACHE_SCOPE},target=/root/.m2/repository,sharing=locked \
    bash /opt/csp/maven-build.sh package

# ------------------------------------------------------------------------------
# 运行阶段
# ------------------------------------------------------------------------------
FROM ${JRE_IMAGE}

ARG SERVICE

ENV SERVICE_NAME=${SERVICE} \
    TZ=Asia/Shanghai \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

# curl 用于容器健康检查；tzdata 保证时区正确（签到窗口、超时升级都依赖时间）
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl tzdata \
 && rm -rf /var/lib/apt/lists/* \
 && useradd --uid 10001 --create-home --shell /bin/bash csp

USER csp
WORKDIR /app

COPY --from=build --chown=csp:csp /workspace/services/${SERVICE}/target/*.jar /app/app.jar

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=90s --retries=10 \
  CMD curl -fsS http://localhost:8080/actuator/health | grep -q UP || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
