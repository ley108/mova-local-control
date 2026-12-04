#!/bin/sh
# 生成冒充厂商云所需的证书：主体必须与设备请求的域名一致
set -e
DIR=$(cd "$(dirname "$0")" && pwd)
DOMAIN="${DOMAIN:-20000.mt.cn.iot.mova-tech.com}"

openssl req -x509 -newkey rsa:2048 -nodes -days 3650 \
  -keyout "$DIR/server.key" \
  -out "$DIR/server_chain.pem" \
  -subj "/C=CN/O=Local Cloud/CN=$DOMAIN" \
  -addext "subjectAltName=DNS:$DOMAIN" 2>/dev/null

chmod 600 "$DIR/server.key"
echo "已生成："
echo "  $DIR/server_chain.pem"
echo "  $DIR/server.key"
openssl x509 -in "$DIR/server_chain.pem" -noout -subject -enddate
