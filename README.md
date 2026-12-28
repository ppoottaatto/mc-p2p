# mc-p2p

把 Minecraft Java 服务器的 **TCP 字节流原样**搬进 **UDP + KCP**，再用 **P2P 打洞**让外面的玩家
直接连进来。适用于「有公网 IP、但拿不到路由器超管密码，做不了端口映射」的家庭宽带。

```
 Minecraft 客户端 (Fabric + mc-p2p 模组)                          家里的机器
 ┌──────────────────────────────┐                        ┌──────────────────────────────┐
 │ 原版连接逻辑（完全没改）      │                        │  Leaf / Vanilla 服务器        │
 │   TCP 127.0.0.1:<临时端口>   │                        │   TCP 0.0.0.0:26000          │
 │            ▲                 │                        │            ▲                 │
 │            │ 普通 TCP         │                        │            │ 普通 TCP         │
 │   LoopbackBridge（本机回环）  │                        │   mckcp（UDP→TCP 转发）       │
 │            │                 │                        │            │                 │
 │   KCP(conv) + AES-GCM        │                        │   KCP(conv) + AES-GCM        │
 └────────────┼─────────────────┘                        └────────────┼─────────────────┘
              │        UDP 打洞（无中转，直连）                          │
              └───────────────────────────────────────────────────────┘
                      STUN 发现公网地址 → 交换地址 → 双向打洞 → KCP
```

## 一句话原理

- **服务器侧** `mckcp`：监听 UDP 26000，终结 KCP；每来一个经过认证的通道，就向
  `127.0.0.1:26000` 开一条 TCP 连接，两个方向**原样搬运字节**，不解析、不改写任何一个字节。
- **客户端侧** 模组：在本机回环上开一个 TCP 监听端口，Minecraft 用**原版逻辑**连到它；
  模组把这根 TCP 连接塞进一条 KCP 通道，走打洞好的 UDP 路径送到家里。
- 因为隧道里跑的是**不透明字节流**，所以任何「改了收发包」的模组（自定义 payload、压缩、
  加密、协议扩展、代理型模组）都天然兼容——隧道根本不知道里面是什么。

## 目录

| 路径 | 内容 |
| --- | --- |
| `tunnel/` | 服务器侧转发器（Go，零第三方依赖，含自己的 KCP 实现） |
| `transport/` | 客户端传输层（纯 Java 25，无 Minecraft 依赖，可单独测试） |
| `mod/` | Fabric 26.3 客户端模组（Mixin 接入原版连接流程） |
| `docs/` | 架构、NAT 打洞原理、rendezvous 可替换性、协议细节 |
| `.github/workflows/ci.yml` | 全部编译/测试在 GitHub Actions 完成 |

## 先自检你的网络

```powershell
mkcheck.exe
```

它用同一个本地 UDP socket 分别问两个 STUN 服务器，比较返回的公网端点：

```
mapping behaviour : endpoint-independent (cone)
verdict           : 打洞可行 / punching should work
carrier grade NAT : not detected from the first hop
public endpoint   : 1.2.3.4:54412
```

- 两个端点相同 → 锥形，能打洞（**在 CGNAT 后面也一样**，只要行为是锥形）；
- 端口不同 / IP 不同 → 对称型，打洞会失败，别折腾了。

## 快速开始

### 1. 家里的机器

```powershell
# 编译产物见 GitHub Actions 的 tunnel-binaries
mckcp.exe -listen :26000 -target 127.0.0.1:26000 -psk "换成你自己的密码"
```

- 服务器本体仍然监听 **TCP 26000**（`server.properties` 里的 `server-port`）。
- `mckcp` 占用 **UDP 26000**，TCP/UDP 同端口号不冲突。
- `-psk` 必须和模组里的常量一致（见下）。
- 首次启动会打印 `public endpoint: 1.2.3.x:26000 (via stun.miwifi.com:3478)`，
  日志里的 IP 是打码的。

### 2. 玩家
把 `mod/build/libs/mc-p2p-1.0.0.jar` 丢进 `mods/`（Fabric Loader ≥ 0.20.1，Java 25，
**不需要 Fabric API**）。第一次进游戏会在多人游戏列表里自动出现一张卡片：

- 名称：`默认`
- 地址：`p2p`

其余行为与原版完全一致：可以改名、改排序、编辑、删除、看 MOTD/人数/延迟。
双击它就自动打洞连接；打洞失败时，在原版显示连接错误的位置显示 `P2P打洞失败`。

### 3. 改密码

两边各一处：

- 服务器：`mckcp -psk "..."`
- 模组：`mod/src/client/java/mckcp/mod/P2pEndpoint.java` 里的 `PSK`

改完重新编译即可。**不要在公开仓库里用默认密码。**

## 构建

所有编译都在 GitHub Actions 里完成（见 `.github/workflows/ci.yml`）：

| Job | 说明 |
| --- | --- |
| `tunnel` | `go vet`、`go test`，交叉编译 Windows/Linux × amd64/arm64 的四个小工具 |
| `mod` | `./gradlew :transport:test :mod:build`，产出模组 jar 和传输层 jar |
| `interop` | 起真实的 Go 转发器 + Java 客户端，跑 256 KB 回环校验，验证两种语言实现互通 |

```bash
./gradlew :transport:test :mod:build    # 本地等价命令
cd tunnel && go test ./...
```

## 实测（本机，Windows 11 / Zulu 25）

用 **真实的 Minecraft 26.3 服务端**（`server.jar`，等价 Leaf 26.3）验证：

| 测试 | 结果 |
| --- | --- |
| 原版状态查询（直连 TCP 26000） | 返回 `{"version":{"name":"26.3","protocol":777},...}` |
| 状态查询经 `mckcp`（Go 客户端） | 同样的 JSON，往返 7.3 ms |
| 状态查询经 Java 传输层 | 同样的 JSON，热态 7.8 ms（首次 69 ms 是 JVM 预热） |
| Java ↔ Go 互传 256 KB | 逐字节一致，173 ms（≈1.45 MB/s，回环 + 128 段拥塞窗口） |
| 40% 丢包下的 KCP 单测 | 4 万字节完整送达 |

> 说明：Leaf 的 `leaf-26.3-44.jar` 是 Paperclip 引导器，在本机拉取
> `maven.leafmc.one` 上的运行时依赖时超时，因此改用 Mojang 官方 26.3 服务端做端到端验证。
> 隧道只搬运字节，服务端是 Leaf 还是 Vanilla 对结果没有影响。

**单机测试的边界**：把服务端和客户端放在同一台机器上时，两者的公网端点落在同一台 NAT 设备后面，
需要路由器支持 UDP 回环（hairpinning）才能互连。本机实测路由器**不支持**，所以“跨网络打洞”这一步
无法在本机验证。已经逐段验证的是：

| 环节 | 验证方式 |
| --- | --- |
| STUN 取公网地址 | 真实小米 / B站 STUN 服务器 |
| rendezvous 交换 | Go↔Java 双向，MQTT 与 ntfy 两条链路 |
| PUNCH / PUNCH_ACK | 回环打通 + CI 测试（`Punch: true`） |
| HELLO 认证 + AES-GCM + KCP | 真实 26.3 服务端端到端 |
| 数据面 | 256 KB 逐字节回环校验 |

真正需要两台不同网络的机器才能证明的，只有“NAT 打洞成功”这一步本身。

## 为什么"理论上兼容所有改包模组"

因为隧道**不参与 Minecraft 协议**：

1. 模组没有替换 Netty 管线、没有重写 `Connection`、没有碰压缩/加密/`CustomPayload`。
2. 它只做两件事：把连接目标从 `p2p` 换成 `127.0.0.1:<本地端口>`；把这条 TCP 连接的字节
   塞进 KCP。对 Minecraft 来说，这就是一次普通的本地 TCP 连接。
3. 因此协议版本、模组扩展包、服务端插件、`network` 相关 mixin 全都照旧工作。
   **唯一的前提**是：模组不能在握手阶段依赖"对端 IP 是公网地址"这类假设
   （绝大多数模组没有这种假设）。

## 延迟

隧道增加的延迟只有三部分，且都可控：

| 来源 | 量级 | 说明 |
| --- | --- | --- |
| KCP 封包/解包 | < 0.1 ms | 24 字节头，无 FEC、无拥塞控制 |
| AES-GCM（AES-NI） | < 0.05 ms/包 | 每包 16 字节 tag |
| 发送时机 | **0** | 每次 `Write` 立刻 `flush`，不等 10 ms 定时器 |
| 丢包重传 | 25 ms 起 | 仅在真的丢包时发生（KCP 最小 RTO 调到 25 ms） |

本机实测（200 次 1 字节 ping-pong，回环）：

```
直连 echo 服务器:        min=0s      p95=511µs  avg=26µs
经 KCP 隧道（mkclient）: min=0s      p95=523µs  avg=125µs
```

也就是**本地额外约 0.1 ms**（两次 AES-GCM、KCP 组包、两段回环转发与线程切换）。
跨公网时这点处理时间相对 RTT 可以忽略；不丢包时不存在额外的往返。

丢包时按 KCP 的 RTO 退避，和 TCP 重传一个量级，但不会出现 TCP 的队头阻塞跨连接放大
（每条 TCP 连接一条独立 conv）。

## 隐私：客户端看不到你家 IP

- 模组里**没有**你家 IP：地址只能通过加密的 rendezvous 消息拿到，且只存在于
  `InetSocketAddress` 里，不写日志、不进 UI。
- 服务列表里显示的是 `p2p`；连接日志里显示的是 `127.0.0.1:<端口>`。
- 服务端 `mckcp` 的日志把所有对端/本机地址打码（`1.2.3.x:26000`）。
- rendezvous 的 topic 是 `SHA-256(密码)` 的前 20 个 hex 字符，消息体是 AES-GCM 密文，
  所以即使有人知道你在用这个服务，也读不到地址、猜不到 topic。

**边界**：这是 P2P 直连，数据包的目的 IP 就是你家的公网 IP，抓包一定能看到（用户已确认可接受）。
真正意义上的隐藏需要中转，而中转会额外增加延迟且被明确排除。

## 打洞原理（详见 `docs/NAT-TRAVERSAL.md`）

家里是**端口受限锥形 NAT**：只有「本机先发给过某个 `IP:端口`」的外部主机才能发进来。
所以两边必须**同时**向对方发包：

1. 双方各自用**同一个 UDP socket**（就是后面跑 KCP 的那个）向 STUN 问自己的公网 `IP:端口`。
2. 客户端把「我的地址」发到 rendezvous；`mckcp` 收到后把「我的地址」发回去，并开始向客户端打洞。
3. 客户端拿到家里地址后也开始打洞。两边各发各的，谁的 NAT 先开，对方的包就能进来。
4. 收到 `PUNCH_ACK` → 发 `HELLO`（HMAC 认证）→ 收到 `HELLO_ACK` → KCP 开始跑数据。

`mckcp` 必须用**绑定 26000 的那个 socket** 去打洞，否则 NAT 映射对不上——这也是实现里
UDP 读写全部集中在一个 socket 上的原因。

## 协议速查

```
0..1  'M' 'K'      2  version=1     3  type
4..7  conv (BE)    8..15 counter (BE, AES-GCM nonce)
16..  body
```

| type | 名称 | body |
| --- | --- | --- |
| 1 | PUNCH | 8 字节随机 token |
| 2 | PUNCH_ACK | 原样回显 token |
| 3 | HELLO | 16 字节 nonceC + 32 字节 HMAC |
| 4 | HELLO_ACK | 16 字节 nonceS + 32 字节 HMAC |
| 5 | DATA | AES-GCM 加密的 KCP 段 |
| 6 | BYE | 空 |

KCP 段是标准 24 字节头（无 FEC），所以这个实现可以和任何「plain KCP」对端互通。

## 已知限制

- 打洞需要一次地址交换（原理上不可避免，见 `docs/RENDEZVOUS.md`）。地址交换走**可插拔的多传输
  层**：默认并行尝试 `mqtt://broker.emqx.io:1883`、`mqtt://test.mosquitto.org:1883`、
  `https://ntfy.sh`，任意一个通就行；也可以换成自建 mosquitto/ntfy，或用 `-peer` 完全关掉。
  它只传几条几百字节的密文，游戏数据一个字节都不经过。
- 对称型 NAT（symmetric NAT）打洞会失败，此时按需求**不尝试中转**，直接显示 `P2P打洞失败`。
  **CGNAT 本身不是问题**，只要端到端行为仍是锥形（用 `mkcheck.exe` 一测便知），详见
  `docs/NAT-TRAVERSAL.md`。
- 动态公网 IP 没问题：服务端每 45 秒重查一次公网端点（`-refresh`），变了就立刻重新发布；
  客户端连续失败 3 次会自动重建路径。
- 服务端 `mckcp` 需要先启动（或重启后客户端重连），因为打洞是一次性的。
- 隧道不改变 Minecraft 的 `online-mode` 等任何服务端配置。
