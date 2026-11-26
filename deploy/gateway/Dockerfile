# Gateway image: nginx + built SPA (12 section 4.2). Build context: repo root.
FROM node:22-alpine AS build
WORKDIR /app
COPY frontend/package.json frontend/package-lock.json frontend/.npmrc ./
RUN npm ci
COPY frontend/ .
RUN npm run build

FROM nginx:1.27-alpine
# OS security patches released after the base image was built (Trivy gate)
RUN apk upgrade --no-cache
COPY deploy/nginx/default.conf /etc/nginx/conf.d/default.conf
COPY deploy/nginx/security-headers.inc /etc/nginx/conf.d/security-headers.inc
COPY --from=build /app/dist /usr/share/nginx/html
# non-root (Trivy AVD-DS-0002): unprivileged port 8080 inside the container, pid file in /tmp
RUN chown -R nginx:nginx /var/cache/nginx /usr/share/nginx/html && sed -i 's#^pid .*#pid /tmp/nginx.pid;#' /etc/nginx/nginx.conf
USER nginx
EXPOSE 8080
CMD ["nginx", "-g", "daemon off;"]
