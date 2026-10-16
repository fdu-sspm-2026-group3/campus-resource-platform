# ==============================================================================
#  前端镜像：Vue 3 + Vite 构建 → nginx 托管静态资源并反代后端
#
#  用法（由 docker-compose 调用）：
#    docker build -f infra/docker/web.Dockerfile .
# ==============================================================================

ARG NODE_IMAGE=node:20-alpine
ARG NGINX_IMAGE=nginx:1.27-alpine

# ------------------------------------------------------------------------------
# 构建阶段
# ------------------------------------------------------------------------------
FROM ${NODE_IMAGE} AS build

WORKDIR /web

COPY web/package.json web/package-lock.json* ./
RUN npm ci --no-audit --no-fund || npm install --no-audit --no-fund

COPY web/ ./
RUN npm run build

# ------------------------------------------------------------------------------
# 运行阶段
# ------------------------------------------------------------------------------
FROM ${NGINX_IMAGE}

RUN apk add --no-cache curl tzdata \
 && ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
 && echo "Asia/Shanghai" > /etc/timezone

COPY --from=build /web/dist /usr/share/nginx/html
COPY infra/docker/web/nginx.conf /etc/nginx/conf.d/default.conf

EXPOSE 80

HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=5 \
  CMD curl -fsS http://localhost/ >/dev/null || exit 1
