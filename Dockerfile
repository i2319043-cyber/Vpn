# Stage 1: Build Go binaries (with SQLite3 CGO enabled for Control Plane)
FROM golang:1.23-bookworm AS builder
RUN apt-get update && apt-get install -y --no-install-recommends gcc libc6-dev libsqlite3-dev && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY cmd/ ./cmd/
COPY internal/ ./internal/
COPY pkg/ ./pkg/
RUN CGO_ENABLED=1 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/vpn-server ./cmd/vpn-server && \
    CGO_ENABLED=1 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/vpn-node ./cmd/vpn-node && \
    CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/telegram-bot ./cmd/telegram-bot && \
    CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/vpn-client ./cmd/vpn-client

# Stage 2: Minimal runtime with iproute2, iptables, and libsqlite3
FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
    iproute2 iptables libsqlite3-0 ca-certificates && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY --from=builder /out/vpn-server /app/bin/vpn-server
COPY --from=builder /out/vpn-node /app/bin/vpn-node
COPY --from=builder /out/telegram-bot /app/bin/telegram-bot
COPY --from=builder /out/vpn-client /app/bin/vpn-client
COPY scripts/enable-nat.sh /app/scripts/enable-nat.sh
RUN chmod +x /app/scripts/enable-nat.sh

EXPOSE 8080/tcp
EXPOSE 8443/tcp
EXPOSE 51820/udp

VOLUME ["/app/data"]
CMD ["/app/bin/vpn-server", "--http", "0.0.0.0:8080", "--udp", "0.0.0.0:51820", "--tls", "0.0.0.0:8443", "--data", "/app/data/astravpn.db"]
