# Rendezvous：能不能不用第三方服务？

## 先说结论

- **“找一个服务来换掉”**：能。现在已经不是硬编码 ntfy，而是 **可插拔的多传输层**，
  默认同时试三个：`broker.emqx.io`（MQTT）、`test.mosquitto.org`（MQTT）、`ntfy.sh`。
  任意一个通就能用，全都不通才会失败。
- **“一个都不用”**：只在一种情况下可行——家里那台机器**能被外部直接访问**（纯 IPv6 且防火墙放行，
  或者哪怕有一个端口能做映射）。此时用 `-peer` / `P2pClient.direct` 的静态模式，完全不经过任何第三方。
  在“端口受限锥形 NAT + 无端口映射”的前提下，**做不到**，原因见下。

## 为什么必须有这一次交换

端口受限锥形 NAT 的规则是：外部包能进来，当且仅当**内网主机先向那个 `IP:端口` 发过包**。

于是两边都想先收到对方的包：

```
玩家 ──发包──► 家里 NAT     （家里没发过包给玩家，丢）
家里 ──发包──► 玩家 NAT     （家里不知道玩家在哪，发不出去）
```

玩家自己的公网 `IP:端口` 只有玩家通过 STUN 才知道；家里那台机器的 NAT 又要求它先知道这个地址。
**信息必须要流动一次**，而两个方向都被 NAT 挡住，所以只能借助一个双方都能访问的第三方把这条信息递过去。

这不是实现偷懒，而是 NAT 打洞的必要条件：任何号称“零第三方”的 P2P 方案，要么有 STUN + 信令，
要么本来就有一端是公网可直连的。

**但它只递几百字节**，而且：

- topic 是 `SHA-256(密码)` 的前 20 个 hex 字符，猜不到、也扫不到；
- 消息体是 AES-GCM 密文，服务商只能看到一串 base64；
- 只有“发起连接”时才会发几条，游戏数据一个字节都不经过它。

## 现在的选择

| 方式 | 说明 | 什么时候用 |
| --- | --- | --- |
| `mqtt://broker.emqx.io:1883` | 公共 MQTT broker，retained 消息，无每日配额；国内可达性好 | **默认第一顺位** |
| `mqtt://test.mosquitto.org:1883` | 另一个公共 MQTT broker | 默认第二顺位 |
| `https://ntfy.sh` | ntfy 主题，HTTP 发布/订阅 | 默认第三顺位 |
| `mqtt://<你的服务器>:1883` | 自建 mosquitto | 有 VPS / 软路由 / 群晖时最稳 |
| `https://<你的域名>` | 自建 ntfy | 同上 |
| `-peer <ip:port>` | 完全不用 rendezvous，静态对端 | 对端可直连（IPv6 / 有端口映射） |

### 怎么改

**服务端**（不用重新编译）：

```powershell
# 只用自建 broker
mckcp.exe -listen :26000 -target 127.0.0.1:26000 -psk "你的密码" -rendezvous "mqtt://你的服务器:1883"

# 混着用
mckcp.exe ... -rendezvous "mqtt://你的服务器:1883,https://ntfy.sh"

# 完全关掉（只能用 -peer 静态对端）
mckcp.exe ... -rendezvous off -peer 1.2.3.4:50000
```

**模组**：改一个常量再重新编译。

```java
// transport/src/main/java/mckcp/net/Rendezvous.java
String[] DEFAULT_SPECS = {
        "mqtt://你的服务器:1883",
};
```

（`mod/src/client/java/mckcp/mod/P2pEndpoint.java` 里的 `RENDEZVOUS` 直接引用这个数组。）

### 自建最省事的做法

一台 1 核 512M 的小机器（或者家里另一条能端口映射的线路）跑 mosquitto 就够：

```conf
# mosquitto.conf
listener 1883
allow_anonymous true
```

公网 MQTT broker 只要允许匿名连接 + 允许任意 topic，就能当 rendezvous 用；
不需要任何插件、数据库或账号体系。用的人多时可以加 `password_file` 并把密码写进两边。

## 实测

| 服务 | 本机连通性 | 备注 |
| --- | --- | --- |
| `broker.emqx.io:1883` | ✅ 257 ms | EMQ 是国内公司，公共 broker 长期在线 |
| `broker.emqx.io:8883` | ✅ 187 ms | TLS 端口也通 |
| `test.mosquitto.org:1883` | ✅ 210 ms | |
| `broker.hivemq.com:1883` | ❌ 超时 | |
| `mqtt.eclipseprojects.io:1883` | ❌ 超时 | |
| `ntfy.sh` | ✅ 可达 | 但历史上国内时通时不通 |

跨语言互通已实测：Go 服务端 ↔ Java 客户端，MQTT 与 ntfy 两条链路都拿到了对方的公网地址。
