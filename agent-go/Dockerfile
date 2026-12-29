FROM golang:1.24-alpine AS builder

WORKDIR /src

COPY go.mod go.sum ./

RUN go mod download

COPY . .

RUN CGO_ENABLED=0 GOOS=linux go build \
    -o /out/db-fleet-agent \
    ./cmd/db-fleet-agent

RUN CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -o /out/sql-editor-executor-amd64 ./cmd/sql-editor-executor \
    && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -o /out/sql-editor-executor-arm64 ./cmd/sql-editor-executor

FROM docker:27-cli AS docker-cli

# 8.0 원본의 기존 백업은 해당 버전의 SHOW MASTER STATUS 규약을 유지한다.
FROM mysql:8.0.39@sha256:ccb8f749bb5e59f9f8f03bf7282c7ef27a93a1814a24f0a8a926fb4e19b7fb97 AS mysql-legacy-tools

# 공식 최소 이미지는 mysqlbinlog를 포함하지 않아 동일 버전 서명 RPM에서 도구만 가져온다.
FROM golang:1.24-alpine AS mysql-tools
ARG TARGETARCH
RUN apk add --no-cache curl rpm2cpio cpio
RUN case "$TARGETARCH" in amd64) pkgarch=x86_64 ;; arm64) pkgarch=aarch64 ;; *) exit 1 ;; esac \
    && curl -fSL --retry 3 "https://repo.mysql.com/yum/mysql-8.4-community/el/9/$pkgarch/mysql-community-client-8.4.13-1.el9.$pkgarch.rpm" -o /tmp/mysql-client.rpm \
    && mkdir /extracted && cd /extracted \
    && rpm2cpio /tmp/mysql-client.rpm | cpio -id ./usr/bin/mysqlbinlog

FROM mysql:8.4.13@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902

COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=mysql-tools /tmp/mysql-client.rpm /tmp/mysql-client.rpm
RUN rpm --import /etc/pki/rpm-gpg/RPM-GPG-KEY-mysql \
    && rpmkeys --checksig /tmp/mysql-client.rpm && rm /tmp/mysql-client.rpm
COPY --from=mysql-tools /extracted/usr/bin/mysqlbinlog /usr/bin/mysqlbinlog
COPY --from=mysql-legacy-tools /usr/bin/mysqldump /usr/local/bin/mysqldump80

WORKDIR /app

COPY --from=builder /out/db-fleet-agent /app/db-fleet-agent
COPY --from=builder /out/sql-editor-executor-amd64 /app/sql-editor-executor-amd64
COPY --from=builder /out/sql-editor-executor-arm64 /app/sql-editor-executor-arm64

RUN mkdir -p /var/lib/db-fleet-agent/backups

ENV CONTROL_PLANE_URL=http://db-fleetops-api:8080
ENV AGENT_NAME=container-agent
ENV AGENT_VERSION=0.1.0
ENV AGENT_STATE_FILE=/var/lib/db-fleet-agent/agent-state.json
ENV BACKUP_DIRECTORY=/var/lib/db-fleet-agent/backups

VOLUME ["/var/lib/db-fleet-agent"]

ENTRYPOINT ["/app/db-fleet-agent"]
