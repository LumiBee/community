# 物联网 mTLS 双向认证与 Secure Boot 安全启动排障

物联网边缘网关接入云端 MQTT Broker 或 CoAP/DTLS 服务时，普遍采用 mTLS（双向 TLS）设备证书认证配合 MCU 安全启动（Secure Boot）防止固件篡改和伪造设备接入。现场高频故障集中在证书链缺失、NTP 未同步导致校时失败以及密钥存储权限错误。

## 1. mTLS 握手关键错误码对照

| 错误码 / 日志 | 所属阶段 | 常见根因 | 修复手段 |
| --- | --- | --- | --- |
| `X509_BADCERT_FUTURE` | 证书有效期校验 | 设备刚上电无 RTC 电池，时间为 1970 | 建连前先执行 NTP/SNTP 或 HTTP Date 校时 |
| `X509_BADCERT_EXPIRED` | 证书有效期校验 | 设备证书或中间 CA 已过期 | 通过 OTA/运维通道轮换设备证书 |
| `MBEDTLS_ERR_X509_CERT_VERIFY_FAILED` | CA 链验证 | 客户端未内置根 CA 或 SNI 不匹配 | 核对 Broker 域名与证书 `SAN` 扩展字段 |
| `SSL_ERROR_WANT_READ` / 超时 | TLS 握手传输 | TCP MTU 过小导致大证书分片丢包 | 优先选用 ECDSA P-256 证书替代 RSA-4096 |
| Mosquitto `not authorised` | 应用层 ACL | 证书 CN 与 Topic 前缀不匹配 | 核查 `use_identity_as_username` 与 ACL 规则 |

## 2. Secure Boot 与 Flash Encryption 要点

| 机制 | 核心作用 | 工程风险提示 |
| --- | --- | --- |
| Secure Boot V2 | 验签 Bootloader 与 App 镜像（RSA-3072/ECDSA） | 烧录 eFuse 不可逆，产测前保留验证机 |
| Flash Encryption | AES-XTS 加密片外 Flash 固件与 NVS | 开发期使用 `Development` 模式，量产切 `Release` |
| 安全元件（ATECC608A） | 硬件托管私钥且不可导出 | 通过 I2C 接口调用签名，防止物理提取 |

## 3. 边缘网关排查建议

1. 使用 `openssl s_client -connect broker:8883 -CAfile ca.crt -cert dev.crt -key dev.key -servername broker` 在主机侧复现握手过程，剥离网络层与嵌入式内存问题。
2. 在嵌入式端裁剪 `mbedtls` 未用密码套件（禁用 SSLv3/TLS1.0/1.1 与 CBC 弱套件），将单路 TLS 握手 RAM 控制在 35~50 KB 以内，避免引发 FreeRTOS 堆溢出。
