# Version et empreinte épinglées : une image modifiée sur Docker Hub ne peut pas se glisser dans la construction.
# Mise à jour : nouvelle version Node 26 + digest (docker buildx imagetools inspect node:26.x.y-alpine3.24)
FROM node:26.15.0-alpine3.24@sha256:5ad993aa6dbdfde1ee44f2e9d3cfba127e9985815965d4269b7ade77b54a8392

# Correctifs de sécurité Alpine (OpenSSL, zlib…) parus après l'image de base
RUN apk upgrade --no-cache

WORKDIR /app
COPY package*.json ./
RUN npm ci --omit=dev
COPY src ./src
COPY scripts ./scripts
COPY public ./public

ENV NODE_ENV=production \
    HOST=0.0.0.0 \
    PORT=3000 \
    DATA_DIR=/data \
    IN_CONTAINER=1

RUN mkdir -p /data && chown node:node /data
USER node
VOLUME /data
EXPOSE 3000

CMD ["node", "src/server.js"]
