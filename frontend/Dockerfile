# 前端构建 + Nginx 运行（构建上下文为 ./frontend）
FROM node:22-alpine AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
# Public, build-time values only. Vite reads ARG in the build stage.
ARG VITE_BROWSER_SESSION_V2=false
ARG VITE_BASE_API=/api
ARG VITE_WCS_MONITOR_PATH=/ws/monitor
RUN node -e 'const flag = process.env.VITE_BROWSER_SESSION_V2 || "false"; \
    const api = process.env.VITE_BASE_API || "/api"; \
    const ws = process.env.VITE_WCS_MONITOR_PATH || "/ws/monitor"; \
    if (!["true", "false"].includes(flag)) throw Error("Invalid VITE_BROWSER_SESSION_V2"); \
    if (!/^\/[A-Za-z0-9_.~/-]*$/.test(api) || api.includes("//") || api.split("/").some(p => p === "." || p === "..")) throw Error("VITE_BASE_API must be a same-origin path"); \
    if (ws !== "/ws/monitor" && !(ws === "/api/wcs/ws/monitor" && api.replace(/\/$/, "") === "/api/wcs")) throw Error("Invalid VITE_WCS_MONITOR_PATH or API prefix");' \
    && npm run build

FROM nginx:1.27-alpine
# nginx:alpine 启动时自动对 /etc/nginx/templates/*.template 做 envsubst -> /etc/nginx/conf.d/
COPY docker/nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
ENV CAYLEYWCS_BACKEND_HOST=backend \
    CAYLEYWCS_BACKEND_PORT=20021 \
    CAYLEYWCS_NGINX_PORT=80
EXPOSE 80
