# syntax=docker/dockerfile:1

FROM golang:1.26-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY . .
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 go build -trimpath -o /out/notification-svc ./cmd/consumer

FROM alpine:3.22
RUN apk add --no-cache ca-certificates && adduser -D -u 10001 seatforge
COPY --from=build /out/notification-svc /usr/local/bin/notification-svc
USER seatforge
ENTRYPOINT ["/usr/local/bin/notification-svc"]