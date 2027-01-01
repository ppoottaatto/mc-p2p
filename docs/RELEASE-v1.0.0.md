# tuberl v1.0.0

把 Minecraft 服务端的 TCP 字节流装进 UDP/KCP，用 P2P 打洞或 IPv6 直连让外部玩家连进来。
数据不经过任何中转服务器。

## 包含内容

| 文件 | 说明 |
| --- | --- |
| `tuberl-1.0.0.jar` | Fabric 26.3 客户端模组（纯 Java，无原生库，任何架构通用） |
| `tuberld-windows-amd64.exe` / `tuberld-windows-arm64.exe` | 服务端转发程序（Windows） |
| `tuberld-linux-amd64` / `tuberld-linux-arm64` | 服务端转发程序（Linux） |
## 服务端

```powershell
tuberld.exe -port 25565 -psk "自己的密码"
```

- `-port` 同时决定 UDP 监听端口和 TCP 目标端口（默认 25565），不分开配置；
- `-psk` 可选：不写就是纯匿名直连模式；
- `-check-psk`：只检查这个密码有没有被别人使用，退出码 `0` = 空闲，`3` = 已被占用；
- `-psk-only`：只接受带密钥的客户端，拒绝匿名直连。

密码重复会有实际后果：rendezvous 的 topic 由密码派生，两个服务端用同一个密码会互相收到
对方的通告，客户端可能连到错误的机器。隧道启动时会检测并告警。

## 客户端

把 `tuberl-1.0.0.jar` 放进 `mods/`，需要 Fabric Loader ≥ 0.20.1、Java 25，
**不需要 Fabric API**。

服务器列表在 jar 内的 `tuberl.txt` 里，一行一个 `名称:地址`，用任意压缩软件编辑即可，不需要重新编译。
默认文件只有注释，因此不会自动创建任何条目。支持三种地址：

| 地址 | 认证 | 加密 | 打洞 |
| --- | --- | --- | --- |
| `p2p:<密码>` | HMAC | AES-GCM | 是 |
| `udp:<主机>:<端口>` | 无 | X25519 + AES-GCM | 否 |
| `udp:<主机>:<端口>#密码` | HMAC | AES-GCM | 否 |

## 已知边界

- 对称型 NAT 打洞会失败，先用 `tuberl-check` 测一下；
- 打洞需要一次地址交换（公共 MQTT / ntfy），可以换成自建或关闭；
- 跨公网打洞无法在单机上验证，除此之外的环节都有测试覆盖。
