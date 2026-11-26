# Builds the static SPA. The nginx gateway image (deploy/) copies the result:
#   COPY --from=frontend /dist /usr/share/nginx/html
# Build context: ./frontend
FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json .npmrc ./
RUN npm ci
COPY . .
RUN npm run build

# Asset-only stage (not runnable): consumed via COPY --from by the gateway Dockerfile.
FROM scratch AS frontend
USER 65534
COPY --from=build /app/dist /dist
