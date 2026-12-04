# 证书说明

`gen_cert.sh` 生成自签证书，主体（CN 与 SAN）固定为厂商控制域名，因为设备是按域名发起 TLS 连接的。

```bash
./gen_cert.sh                 # 默认域名
DOMAIN=xxx.example.com ./gen_cert.sh
```

生成的两个文件：

| 文件 | 用途 |
|---|---|
| `server_chain.pem` | 服务端证书（MQTT 19974 与上传 8443 共用） |
| `server.key` | 私钥，权限 600，**不要提交**（已在 .gitignore） |

设备固件多数只校验域名主体、不校验签发链，所以自签可用。个别固件版本若做证书固定（pinning），需要在设备侧信任该证书，或复用官方 App 抓到的证书链——这部分不在本仓库范围内。
