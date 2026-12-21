# Version et empreinte épinglées : une image modifiée sur Docker Hub ne peut pas se glisser dans la construction.
# Mise à jour : nouvelle version Node 26 + digest (docker buildx imagetools inspect node:26.x.y-alpine3.24)
FROM node:26.15.1-alpine3.24@sha256:dd6f241b9c59c6b93629e3b597f4581a834bce342b9834a68cd6cb264abe113f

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
