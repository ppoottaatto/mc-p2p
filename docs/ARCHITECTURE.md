# 架构

## 数据路径

一条 Minecraft 连接从玩家点「加入服务器」到进入世界，经过下面这些环节：

```
Minecraft 客户端
  ConnectScreen.startConnecting(...)
        │  地址 "p2p" → 换成 127.0.0.1:<LoopbackBridge 端口>
        ▼
  Connection (Netty)  ──普通 TCP──►  127.0.0.1:<端口>
                                        │
                          LoopbackBridge │ accept + 两条拷贝线程
                                        ▼
                                   KcpStream(conv)
                                        │  32 KB 一块，写满 128 段未确认就阻塞（背压）
                                        ▼
                                   Kcp(conv)
                                        │  24 字节 KCP 头，NoDelay(1,5,2,1)
                                        ▼
                                   AES-128-GCM（每包独立 counter）
                                        │
                                   UDP socket（打洞用的同一个）
                                        │
════════════════════ 公网 P2P，无中转 ════════════════════
                                        │
                                   UDP :25565
                                        ▼
                                   tuberld（Go）
                                        │  按 conv 分发 → AES-GCM 解密 → Kcp(conv)
                                        ▼
                                   KcpStream(conv) → 两条拷贝线程
                                        ▼
                                   TCP 127.0.0.1:25565
                                        ▼
                                   Minecraft 服务端
```

两侧的 `Kcp` 是同一套逻辑的两份实现（`tunnel/internal/kcp/kcp.go` 与
`transport/src/main/java/tuberld/kcp/Kcp.java`），方法名一一对应，CI 里的 interop job 会用真实
数据把两边对接起来验证。

## 为什么是「回环 TCP + 字节搬运」而不是自定义 Netty Channel

需求是「理论上兼容所有改了收发包的模组」。实现自定义 `Channel`/`ChannelHandler` 会:

- 依赖 Netty 的内部结构（版本一换就崩）；
- 与压缩、加密、`CustomPayload` 注册、代理类模组的注入点冲突；
- 难以覆盖登录前后的两套 pipeline。

回环桥接的方案里，Minecraft 看到的是一条**完全普通的本地 TCP 连接**：

- 原版 `Connection`、`CompressionEncoder`、`CipherEncoder`、`CustomPayload` 全部照旧；
- 握手阶段的 `ServerAddress` 只用于显示/日志，实际连接地址被换成本机回环端口；
- 任何模组只要不假设「对端地址是公网 IP」，就一定工作。

代价是多一次本机 TCP 拷贝（内存拷贝，微秒级），换来的是最大兼容性。

## 客户端接入点（三个 Mixin）

| Mixin | 目标 | 作用 |
| --- | --- | --- |
| `MinecraftTickMixin` | `Minecraft#tick` HEAD | 第一帧时写一次 `servers.dat`，补上默认卡片（原版默认名 + `p2p:<密码>`） |
| `ServerAddressMixin` | `ServerAddress#parseString` / `#isValidAddress` HEAD | 把 `p2p:<密码>` 解析成回环地址（隧道未就绪时指向一个必然关闭的端口），并让编辑界面认为它是合法地址 |
| `ConnectScreenMixin` | `ConnectScreen#startConnecting` 里的 `connect(...)` 调用 | 真正的连接入口：p2p 地址时先打洞，再把地址换成回环地址调用原版 `connect` |

`ConnectScreenMixin` 用的是 `@Redirect` 而不是 `@Inject(cancellable)`：
`startConnecting` 里在 `connect` 之前已经完成了「建屏幕、`setScreen`、`prepareForMultiplayer`、
`updateReportEnvironment`、quick play 记录」等原版动作，只替换最后那一次连接调用，
原版行为保留得最多。取消按钮、`shouldCloseOnEsc`、连接中的提示文字都没有被改动。

失败路径：`P2pEndpoint.establish()` 抛异常 → 在**原版显示连接失败的那个屏幕**
（`DisconnectedScreen`，标题用原版 `connect.failed`）里显示 `P2P打洞失败`；
`udp:` 地址失败则完全沿用原版：同样的 `connectFailedTitle`，原因用
`Component.translatable("disconnect.genericReason", <异常信息>)`——和原版连接失败一模一样。

地址里的密码（`p2p:<密码>`）是连接时读取的，所以改密码不需要重新编译；
`bridge` 按密码缓存，密码一变就会重建整条路径。

密码的默认值放在 jar 根目录的 `tuberl.txt` 里（注释以 `#` 开头，第一个非空非注释行是密码），
运行时用 `Class.getResourceAsStream` 读取一次并缓存。文件为空 → 不自动创建服务器卡片，
用户自己加 `p2p:<密码>` 或 `udp:<主机>:<端口>`。这样发布出去的 jar 不需要重编译就能改密码。

## 传输层（`transport/`，纯 Java 25）

| 类 | 职责 |
| --- | --- |
| `tuberl.kcp.Kcp` | KCP 协议状态机（与 Go 版逐方法对应） |
| `tuberl.kcp.KcpStream` | 把 KCP 消息拼成字节流；写侧背压，读侧阻塞 |
| `tuberl.proto.Proto` | 16 字节外层头、HMAC 握手、AES-GCM 加解密 |
| `tuberl.net.Stun` | RFC 5389 Binding Request / XOR-MAPPED-ADDRESS |
| `tuberl.net.Addresses` | 两种虚拟地址的解析：`p2p[:密码]` 与 `udp:主机:端口[#密码]` |
| `tuberl.net.Rendezvous` | 地址交换的接口、topic/密钥派生、密文载荷编解码 |
| `tuberl.net.MqttRendezvous` | MQTT 3.1.1 传输（retained 消息） |
| `tuberl.net.NtfyRendezvous` | ntfy 传输（HTTP 发布/订阅） |
| `tuberl.net.RendezvousManager` | 并行跑多个传输，汇总到一个队列 |
| `tuberl.net.P2pClient` | 双栈 UDP socket、多候选地址打洞、握手、通道管理、收包循环、5 ms 定时器 |
| `tuberl.net.LoopbackBridge` | 回环 TCP 监听 ↔ KCP 通道 |

没有第三方依赖，也不引用任何 Minecraft 类，所以可以在 CI 里单独跑单元测试和互通测试。

## 服务端（`tunnel/`，Go）

| 包 | 职责 |
| --- | --- |
| `internal/kcp` | KCP 实现 + 字节流适配（`Stream`） |
| `internal/proto` | 外层头、HMAC、AES-GCM、地址解析 |
| `internal/stun` | STUN 客户端（`Discover` 阻塞式；`Request.Send/Match` 供收包循环内探测） |
| `internal/rendezvous` | 地址交换的传输层（MQTT / ntfy） |
| `internal/tunnel` | `Server`（UDP 收包、会话表、打洞、公网端点刷新、TCP 桥接）、`Client`（互通测试用） |

线程模型：

- 1 个 UDP 收包协程（只做解析 + `kcp.Input` + 匹配 STUN 响应，不做阻塞写）；
- 1 个 5 ms 定时协程（所有会话的 `Update` / 超时清理）；
- 每个通道 2 个拷贝协程（TCP→KCP、KCP→TCP）；
- 1 个 250 ms 打洞协程；
- 1 个 45 s 公网端点刷新协程（可 `-refresh` 调整）。

唯一共享的写入口是 `Server.writeTo`（一把互斥锁包住 `WriteToUDP`），避免多协程写同一 socket 时
出现乱序。

## KCP 参数与取舍

```go
kcp.NoDelay(1, 5, 2, 1)   // 无延迟模式、5ms 内部步长、快速重传阈值 2、关闭拥塞控制
kcp.WndSize(512, 512)
kcp.SetMtu(1400)          // +16 外层头 +16 GCM tag +28 IP/UDP = 1460 < 1500
kcp.SetMinRTO(25)         // 参考实现是 30ms，这里压到 25ms
```

- **关闭拥塞控制**：这条链路只有一个对端、一条业务流，cwnd 只会拖慢恢复速度。
- **每次 Write 立即 flush**：不依赖 `interval` 定时器，所以正常路径上没有「最多 5 ms」的排队延迟。
- **无 FEC**：FEC 用带宽换延迟，在丢包率低的宽带上不划算；KCP 的 ARQ 已经够用。
- **每条 TCP 连接一个 conv**：不同连接之间不会互相队头阻塞（相比之下，单条 KCP 上多路复用会把
  所有连接的丢包耦合在一起）。

## 背压

两层：

1. **写侧**：`KcpStream.write` 在未确认段达到 128 个时阻塞（`lock.wait`），把压力原样传回
   TCP socket 的接收窗口，Minecraft 自己就会降低发送速度。否则一次性把几百 KB 塞进 UDP，
   接收端 socket 缓冲区溢出会触发大量重传。
2. **读侧**：应用没读走的数据留在 KCP 的接收队列里（上限 1 MB），靠 KCP 的 `wnd` 字段告诉对端
   别发太快。

## 安全模型

两条通道，按地址形式选择：

| 地址 | 握手 | 数据 | 谁能连 |
| --- | --- | --- | --- |
| `p2p:密码` | `HMAC-SHA256` 认证 | `AES-128-GCM` | 知道密码的人 |
| `udp:host:port` | 临时 X25519 交换（不认证） | `AES-128-GCM` | 知道地址的人（除非服务端 `-psk-only`） |

- 认证通道的密钥：`HMAC-SHA256` 认证 `HELLO`/`HELLO_ACK`，`HELLO` 里带 16 字节随机 nonce，
  重放旧握手得不到新的会话密钥。
- 会话密钥：`HKDF` 风格派生（`HMAC(master, "c2s"/"s2c")`），两个方向独立，`AES-128-GCM`
  加密并认证每个 DATA 包；nonce = 4 字节方向前缀 + 8 字节计数器（计数器随包发送，
  因此 UDP 乱序不影响解密）。
- 匿名通道**不认证但加密**：`HELLO` 带一个临时 X25519 公钥（`mode=0`），`HELLO_ACK`
  带回服务端的公钥，双方用 ECDH 共享秘密走同一条派生流程。这就是原版"不用输密钥也有加密"
  的做法；代价是没有身份认证，握手阶段可被中间人替换——和原版一致。
- 未通过认证的 `HELLO` 直接丢弃，不回应、不建立 TCP 连接，避免被当成开放代理。
- `PUNCH` 回包只是 8 字节回显，不放大流量。

## 为什么需要 rendezvous（而不是纯 STUN）

STUN 只能返回「本机在公网上呈现的地址」。端口受限锥形 NAT 还要求**本机先发过包给对端**，
所以服务端所在机器必须知道客户端的公网 `IP:端口` 才能先打洞。两边的地址信息必须经过一次交换，
这就是 rendezvous 唯一的作用——它只传几百字节的密文，不参与数据面。
详见 `docs/NAT-TRAVERSAL.md`。

这一层是**可插拔**的（`tunnel/internal/rendezvous`、`transport/.../net/Rendezvous.java`）：
默认并行使用两个公共 MQTT broker 和 ntfy.sh，任一可达即可；也可以自建 mosquitto/ntfy，
或者用静态对端模式完全关掉。取舍与实测见 `docs/RENDEZVOUS.md`。

载荷带版本号，当前是 `2|role|endpoint|stamp|id|endpoint6`：末尾是可选的 IPv6 端点，
旧版 5 字段载荷仍能解析。IPv6 端点由网卡枚举得到（不需要 STUN），
但同样要经过 rendezvous 交换——对方并不知道你的地址。
