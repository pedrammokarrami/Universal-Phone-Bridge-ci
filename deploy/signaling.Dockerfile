# Tether signaling (Go). Builds without CGO into a small static binary.
# syntax=docker/dockerfile:1
FROM golang:1.23.4-alpine AS build
WORKDIR /src
RUN apk add --no-cache ca-certificates
COPY go.mod ./
COPY *.go ./
RUN go mod tidy
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/signaling .

FROM alpine:3.21.2
RUN apk add --no-cache ca-certificates && \
    addgroup -S tether && adduser -S -G tether -u 10001 tether && \
    mkdir -p /data && chown tether:tether /data && chmod 700 /data
COPY --from=build /out/signaling /usr/local/bin/signaling
USER 10001
VOLUME ["/data"]
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
  CMD wget -q -O - http://127.0.0.1:8080/healthz | grep -q '"ok":true' || exit 1
ENTRYPOINT ["/usr/local/bin/signaling"]
