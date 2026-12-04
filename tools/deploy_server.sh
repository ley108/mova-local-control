#!/bin/bash
# 把 server/app 同步到远端主机并重启容器
# 用法: ./tools/deploy_server.sh user@host [容器名]
set -euo pipefail
TARGET="${1:?用法: deploy_server.sh user@host [container]}"
CONTAINER="${2:-mova-server}"
SRC="$(cd "$(dirname "$0")/../server/app" && pwd)"

TMP=$(mktemp -d)
tar czf "$TMP/app.tgz" -C "$SRC" --exclude='__pycache__' --exclude='*.pyc' .
scp "$TMP/app.tgz" "$TARGET:/tmp/mova-app.tgz"
ssh "$TARGET" "set -e
  rm -rf /tmp/mova-deploy && mkdir -p /tmp/mova-deploy
  tar xzf /tmp/mova-app.tgz -C /tmp/mova-deploy
  docker cp /tmp/mova-deploy/. $CONTAINER:/app/
  docker restart $CONTAINER
  sleep 3 && docker ps --filter name=$CONTAINER --format '{{.Names}} {{.Status}}'"
rm -rf "$TMP"
