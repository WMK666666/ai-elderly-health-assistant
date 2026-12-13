FROM node:20.16-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm config set registry https://registry.npmmirror.com
RUN npm ci --legacy-peer-deps --no-audit --no-fund
COPY public ./public
COPY src ./src
# 关掉 sourcemap：CRA 默认会产出 main.<hash>.js.map（约 2.7MB），
# 而且它躺在 /static 下、匿名可下 —— 等于把整个前端源码公开（2026-10-26 审计发现）。
# 关掉后线上排障要先本地 build 才能对着源码看，这是刻意换的。
ENV GENERATE_SOURCEMAP=false
RUN npm run build

FROM nginx:1.31.3-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/build /usr/share/nginx/html
EXPOSE 80
