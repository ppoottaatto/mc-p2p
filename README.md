<p align="center">
  <img src="docs/tuberl-lockup.svg" alt="Tuberl" width="420">
</p>

# tuberl

把 Minecraft Java 服务端的 **TCP 字节流原样**装进 **UDP + KCP**，再用 **P2P 打洞**让外部玩家直接连进来。
数据不经过任何中转服务器。

适用于服务端处在 NAT 后面、无法配置端口映射的场景：家庭宽带、运营商 CGNAT、只允许出站的云主机、
临时联机环境。

```
 Minecraft 客户端 (Fabric + tuberl 模组)                     服务端所在网络
 ┌──────────────────────────────┐                    ┌──────────────────────────────┐
 │ 原版连接逻辑（完全没改）      │                    │  Minecraft 服务端             │
 │   TCP 127.0.0.1:<临时端口>   │                    │   TCP 0.0.0.0:25565          │
 │            ▲                 │                    │            ▲                 │
 │            │ 普通 TCP         │                    │            │ 普通 TCP         │
 │   LoopbackBridge（本机回环）  │                    │   tuberld（UDP→TCP 转发）       │
 │            │                 │                    │            │                 │
 │   KCP(conv) + AES-GCM        │                    │   KCP(conv) + AES-GCM        │
 └────────────┼─────────────────┘                    └────────────┼─────────────────┘
              │        UDP 打洞（无中转，直连）                        │
              └───────────────────────────────────────────────────────┘
                      STUN 发现公网地址 → 交换地址 → 双向打洞 → KCP
```

## 一句话原理

- **服务端** `tuberld`：监听 UDP 25565，终结 KCP；每来一个经过认证的通道，就向
  `127.0.0.1:25565` 开一条 TCP 连接，两个方向**原样搬运字节**，不解析、不改写任何一个字节。
- **客户端** 模组：在本机回环上开一个 TCP 监听端口，Minecraft 用**原版逻辑**连到它；
  模组把这根 TCP 连接塞进一条 KCP 通道，走打洞好的 UDP 路径送到服务端。
- 因为隧道里跑的是**不透明字节流**，所以任何「改了收发包」的模组（自定义 payload、压缩、
  加密、协议扩展、代理型模组）都天然兼容——隧道根本不知道里面是什么。

## 目录

| 路径 | 内容 |
| --- | --- |
| `tunnel/` | 服务端转发器（Go，零第三方依赖，含自己的 KCP 实现） |
| `transport/` | 客户端传输层（纯 Java 25，无 Minecraft 依赖，可单独测试） |
| `mod/` | Fabric 26.3 客户端模组（Mixin 接入原版连接流程） |
| `docs/` | 架构、NAT 打洞原理、rendezvous 可替换性、协议细节 |
| `.github/workflows/ci.yml` | 全部编译/测试在 GitHub Actions 完成 |

## 先自检网络

```powershell
tuberl-check.exe
```

它用同一个本地 UDP socket 分别询问两个 STUN 服务器，比较返回的公网端点：

```
mapping behaviour : endpoint-independent (cone)
verdict           : 打洞可行 / punching should work
carrier grade NAT : not detected from the first hop
public endpoint   : 1.2.3.4:54412
public ipv6       : 2408:8215:...:f65
```

- 两个端点相同 → 锥形，能打洞（**在 CGNAT 后面也一样**，只要端到端行为是锥形）；
- 端口不同 / IP 不同 → 对称型，打洞会失败；
- 有 `public ipv6` → 还有一条不需要 NAT 的直连路径（见下）。

## 下载

模组有两个构建：`tuberl-1.1.0+mc26.3fabric.jar`（Minecraft 26.3 / Java 25）和
`tuberl-1.1.0+mc1.21.11fabric.jar`（Minecraft 1.21.11 / Java 21），功能完全一致。

预编译产物在 [Releases](https://github.com/ppoottaatto/tuberl/releases)：服务端转发程序与模组 jar 在同一个 release 里。
国内网络可以用镜像下载模组：

```
https://v6.gh-proxy.org/https://github.com/ppoottaatto/tuberl/releases/download/v1.1.0/tuberl-1.1.0+mc26.3fabric.jar
```

### 命令行工具（可选）

release 里另附四个压缩包，一个平台一个，里面装齐该平台的全部工具：

| 压缩包 | 内容 |
| --- | --- |
| `tuberl-tools-windows-amd64.zip` | `tuberld.exe`、`tuberl-client.exe`、`tuberl-ping.exe`、`tuberl-echo.exe`、`tuberl-rtt.exe`、`tuberl-probe.exe`、`tuberl-check.exe` |
| `tuberl-tools-windows-arm64.zip` | 同上，Windows arm64 |
| `tuberl-tools-linux-amd64.zip` | 同上，Linux amd64 |
| `tuberl-tools-linux-arm64.zip` | 同上，Linux arm64 |

国内网络走镜像，把文件名换成上面任意一个即可：

```
https://v6.gh-proxy.org/https://github.com/ppoottaatto/tuberl/releases/download/v1.1.0/tuberl-tools-windows-amd64.zip
```

有 Go 环境的话也可以只装单个工具：

```bash
go install github.com/ppoottaatto/tuberl/tunnel/cmd/tuberl-check@latest
```

| 工具 | 用途 |
| --- | --- |
| `tuberl-check` | 检测 NAT 类型（锥形 / 对称），判断打洞能否成功 |
| `tuberl-ping` / `tuberl-rtt` | 延迟测试 |
| `tuberl-echo` / `tuberl-probe` | 本机回声服务 / 连通性探测 |
| `tuberl-client` | 命令行客户端，CI 的 interop 作业用它 |

## 快速开始

### 1. 服务端所在机器

```powershell
tuberld.exe -port 25565 -psk "换成随机串"
```

- `-port` 是默认值来源：**UDP 监听端口**和 **Minecraft 的 TCP 端口**都默认取它，缺省 25565。
- `-port-udp` 单独指定对外 UDP 端口；`-port-mc` 单独指定 Minecraft 服务器的 TCP 端口。两者传了就覆盖 `-port`，没传的仍用 `-port`。
  - `-port-udp 25566` → UDP 25566，Minecraft 25565，不监听 TCP
  - `-port 25566 -port-mc 25567` → UDP 25566，Minecraft 25567
- `-port-tcp` 额外监听一个 TCP 端口并把字节原样转给 Minecraft 服务器（不加这个参数就完全不监听 TCP）：

- `-proxy-protocol` 让服务端看到玩家真实 IP 而不是 `127.0.0.1`：隧道在转发时先写一行 PROXY protocol，
  地址来自客户端自己做的 STUN 探测（隧道本身看不到，frpc 会改写源地址）。默认关闭；
  打开时服务端也要开 PROXY protocol（Paper/Leaf：`proxies.proxy-protocol: true`），
  并且此时所有连接都必须带这行头，所以服务端不要再让别的来源直连。
  客户端 STUN 结果缓存 5 分钟，只有首次连接多一个往返；STUN 全部失败时隧道退回普通转发，不会报错。
  `-port 25566 -port-mc 25567 -port-tcp 25566` 就是 UDP 走隧道、TCP 走原版直连并存。
- `-psk` 是可选的：不写就只服务匿名直连；写了则 rendezvous 与 `p2p:` 客户端也能用。
- 加了 `-psk-only` 就只接受带密钥的客户端，匿名直连一律拒绝。
- 服务端本体监听 **TCP 25565**（`server.properties` 里的 `server-port`）；不是默认值就用 `-port-mc` 指过去。
- 启动时会打印实际使用的端口组合，例如 `udp 25566 -> minecraft 127.0.0.1:25565`。
- 启动后会打印 `public endpoint: 1.2.3.x:25565 (via stun.miwifi.com:3478)`，日志里的 IP 是打码的。
- 公网地址是动态的也不用管：默认每 45 秒重新探测一次（`-refresh`），变了会自动重新发布。

### 密码别和别人撞

rendezvous 的 topic 由密码派生，**两个服务端用同一个密码会互相收到对方的通告**，
客户端可能被送到错误的机器。程序做了两层检测：

```powershell
tuberld.exe -check-psk -psk "候选密码"
# 退出码 0 = 没人用，3 = 已被占用（会列出对方的端点与实例号）
```

正常运行时也会检测：订阅到别的实例发来的 `srv` 通告就立刻告警，
启动 3 秒后如果仍然存在冲突会再汇总一次。实例号每次启动随机，所以告警只说明"有别人在用这个密码"。

### 2. 客户端

把 `tuberl-1.1.0+mc26.3fabric.jar` 丢进 `mods/`（Fabric Loader ≥ 0.20.1，Java 25，
**不需要 Fabric API**）。

服务器列表来自 jar 里的 `tuberl.txt`：**一行一个服务器**，用任意压缩软件打开 jar
编辑它、存回去、重启游戏即可，**不用重新编译**。示例：

```
Minecraft服务器:p2p:my-secret
Minecraft服务器1:udp:1.2.3.4:1234
滑滑水:mc.huahuamc.cn
mc.example.com
```

纯 `host[:port]`（和原版写法完全一样；不写端口按 25565）会**同时尝试两条路**：立刻开始 UDP 隧道，50 毫秒后再发起原版 TCP 连接，
哪条先连上就用哪条；连接界面的状态文字后面会标出实际生效的协议，例如 `正在连接到服务器… (UDP)`。

- `tcp:host:port`：只用原版 TCP，不额外显示括号；
- `udp:host[:port]`：只用 UDP 隧道，不额外显示括号（不写端口按 25565）；
- `tcp:<密码>`：先用 rendezvous 查到服务端的公网 IPv6，再用原版 TCP 直连（这条要密码，和 `tcp:host:port` 靠写法区分）；
- `p2p:<密码>`：双向打洞，走 UDP 隧道。

这样做的好处是：服务端只开了隧道、没有公网 TCP 时，UDP 会赢；反过来只开了 TCP 时，TCP 会赢；两边都开就按速度取先到的那个。

规则：

- `#` 开头是注释，空行忽略；
- 没有双引号时，**第一个冒号**分隔名称和地址；
- 整行没有冒号时，整行当地址、名称用默认名（原版「添加服务器」时的那个名字）；
- 名称或地址本身含冒号时用英文双引号括起来，此时**以双引号为界、不再数冒号**，
  引号不会写进名称或地址：
  - `"example:example":udp:1.2.3.4:1234` → 名称 `example:example`，地址 `udp:1.2.3.4:1234`
  - `example:example:"3c3u.cn:25565"` → 名称 `example:example`，地址 `3c3u.cn:25565`
  - `"p2p:你的密码"` → 整行只有一段引号，所以它是地址，名称用默认名
- 已经存在的同地址条目不会重复添加；文件为空则什么都不加。
### 3. 直接连 UDP 地址

在「直接连接」框里、或者服务器卡片的地址栏里填 `udp:主机:端口`，就直接向这个地址发 UDP 握手：

- **不需要密码**：这是一条不认证的通道，但**仍然加密**——用临时 X25519 交换派生会话密钥，
  和原版客户端"不用输入密钥也有加密"是同一种做法（原版用服务端 RSA + 客户端随机 AES，
  这里换成 ECDH）；
- 前缀 `udp:` 不区分大小写（`UDP:`、`UdP:` 都认）；
- IPv6 用方括号：`udp:[2408:8215::1]:25565`；
- **不打洞**：不做 STUN、不经 rendezvous、不发 PUNCH。连得上就连上，连不上就报错；
- 失败时**和原版完全一致**：同样的标题、同样的 `disconnect.genericReason` 文案
  （原版连接失败就是这么显示的），没有自定义提示；
- 想走认证通道就在后面加 `#密码`：`udp:1.2.3.4:25565#mysecret`，此时用 HMAC 认证 +
  PSK 派生的会话密钥。

不认证意味着有人可以在握手阶段做中间人——原版也是这样，所以它才会在单人游戏里提示
"你正在连接一个自定义服务器"。要防这个就用 `#密码` 走认证通道。

服务端默认接受匿名直连。**这意味着任何知道这个端口的人都能连到你的 Minecraft 服务器**——
和把服务器直接暴露在公网上是一样的。不想开放就加 `-psk-only`，此时只接受带密钥的客户端。

这个地址也能存成普通服务器卡片，改名/排序/删除/看 MOTD 都和其他卡片一样。


### 4. 直连 IPv6（`tcp:密码`）

向 rendezvous 问一次服务端的公网 IPv6，然后**用原版 TCP 直接连**那个地址（端口沿用服务端
通告的端口，也就是 Minecraft 的端口）。整条连接没有隧道、没有回环桥、没有额外加密，
连上之后就是普通的一次原版连接；连接界面的标题同样显示 `(IPv6 Direct)`。

它不需要打洞，也不经过任何中转——前提是服务端有公网 IPv6 且入站放行。
查不到地址时按原版连接失败处理。

### 5. 改密码

密码写在地址里（`p2p:密码`），改 jar 里的 `tuberl.txt` 对应那一行、或者直接在游戏里
编辑那张卡片都可以，不需要重新编译。

服务端 `-psk` 与客户端地址里的那一段保持一致即可。两边都用匿名直连（`udp:`）时可以完全不用密码。

## 自建信令（不走公共 MQTT）

默认用 `broker.emqx.io` / `test.mosquitto.org` / `ntfy.sh` 交换地址。不想用公共服务的，可以让 `tuberld` 自己开一个信令端口：

```powershell
tuberld.exe -port-udp 26000 -port-mc 26000 -psk potatoserver -signal-port 7000
```

- 这个端口**只跑原始 TCP 帧，完全没有 HTTP**（长度前缀 + 单行 ASCII：`SUB` / `PUB` / `PING` / `MSG`），可以安全地经过带 DPI 的 TCP 隧道；
- 加了 `-signal-port` 就**不再连接任何公共 MQTT / ntfy**；
- topic 仍是 `sha256("tuberl-topic-v1|" + 密码)`，负载仍是 AES-GCM，信令服务器只转发密文。

客户端把密码位置换成大括号包住的信令服务器地址，可以写多个，谁先响应就用谁：

```
p2p:{1.2.3.4:7000}{example.com:7000}
```

- 大括号里是 `host:port`，对外暴露几个写几个；
- `p2p:<密码>` 的老写法保持可用（走公共 MQTT / ntfy）；
- 自建信令**不需要密码**：信令通道的 topic 与负载密钥是固定的，里面只有公网端点；数据通道仍由隧道自己的 PSK（或匿名 ECDH）鉴权。

## 用同名文件传参数

`tuberld` 启动时会看**当前目录**里和自己同名的文件（忽略后缀，排除自己）。

- 匹配到的文件数量 **≠ 1**：什么都不做，只按命令行参数运行；
- 有且仅有 **1** 个：当成文本读，把内容拆成参数**拼在命令行后面**；
- 不是文本（含 NUL 或非 UTF-8）：忽略；
- 拆出来的参数如果写错，报错和真在命令行里敲错完全一样（`flag provided but not defined: ...` + 用法，退出码 2）。

例如把 `tuberld.exe` 放在 `C:\Servers\ny\`，再放一个 `tuberld.txt`：

```
-port-udp 26000 -port-mc 26000 -psk potatoserver -signal-port 7000
```

双击 `tuberld.exe` 就等于带着这些参数启动。引号可以包住带空格的值，单双引号都行，不支持转义。

## 构建

所有编译都在 GitHub Actions 里完成（见 `.github/workflows/ci.yml`）：

| Job | 说明 |
| --- | --- |
| `tunnel` | `go vet`、`go test`，交叉编译 Windows/Linux × amd64/arm64 的全部小工具 |
| `mod` | `./gradlew :transport:test :mod:build`，产出模组 jar 和传输层 jar |
| `interop` | 起真实的 Go 转发器 + Java 客户端，跑 256 KB 回环校验，验证两种语言实现互通 |

```bash
./gradlew :transport:test :mod:build    # 本地执行同样的构建
cd tunnel && go test ./...
```

## 验证

| 项目 | 方式 | 结果 |
| --- | --- | --- |
| 状态查询（直连） | Mojang 官方 26.3 服务端 | `{"version":{"name":"26.3","protocol":777},...}` |
| 状态查询（经隧道） | Go 客户端 → `tuberld` | 同样的 JSON，往返 7.3 ms |
| 状态查询（经 Java 传输层） | `P2pClient` → `tuberld` | 同样的 JSON，热态 7.8 ms（首次 69 ms 是 JVM 预热） |
| 数据面 | Java ↔ Go 互传 256 KB | 逐字节一致，173 ms（≈1.45 MB/s） |
| 丢包恢复 | KCP 单测，40% 丢包 | 4 万字节完整送达 |
| 动态公网 IP | 单测：端点 IP 与端口分别变化 | 自动跟上并重新发布 |
| IPv6 直连（不打洞、不经 rendezvous） | 客户端直连服务端全局 IPv6 | 通道建立在 IPv6 上，200 次 echo 正常，p50 515µs |
| IPv6 完整链路 | STUN + MQTT + 后台打洞 | 1.5 s 内就绪，通道落在 IPv6 |
| rendezvous 互通 | Go ↔ Java，MQTT 与 ntfy | 两条链路都成功交换地址 |
| STUN | 小米 / B站 / Cloudflare 真实服务器 | 取到公网地址，服务商轮转与故障转移正常 |

**验证范围**：跨 NAT 打洞成功这一步需要两台位于不同网络的机器，自动化环境无法覆盖；
除此之外的每个环节（STUN 取址、 rendezvous 交换、PUNCH/ACK、HELLO 认证、KCP 数据面、
与真实服务端的完整互通）都有对应的测试或端到端验证。
兼容性验证使用 Mojang 官方 26.3 服务端；Paper / Leaf 等服务端共用同一 TCP 协议，
隧道只搬运字节，但没有对它们单独做回归。

## 为什么"理论上兼容所有改包模组"

因为隧道**不参与 Minecraft 协议**：

1. 模组没有替换 Netty 管线、没有重写 `Connection`、没有碰压缩/加密/`CustomPayload`。
2. 它只做两件事：把连接目标从 `p2p:<密码>` 换成 `127.0.0.1:<本地端口>`；把这条 TCP 连接的字节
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

回环基准（200 次 1 字节 ping-pong，Windows 11 / Zulu 25）：

```
直连 echo 服务器:        min=0s      p95=511µs  avg=26µs
经 KCP 隧道（tuberl-client）: min=0s      p95=523µs  avg=125µs
```

即**本地额外约 0.1 ms**（两次 AES-GCM、KCP 组包、两段回环转发与线程切换）。
跨公网时这点处理时间相对 RTT 可以忽略；不丢包时不存在额外的往返。
丢包时按 KCP 的 RTO 退避，和 TCP 重传一个量级，但不会出现 TCP 的队头阻塞跨连接放大
（每条 TCP 连接一条独立 conv）。

## 隐私：客户端看不到服务端地址

- 模组里**没有**服务端 IP：地址只能通过加密的 rendezvous 消息拿到，且只存在于
  `InetSocketAddress` 里，不写日志、不进 UI。
- 服务列表里显示的是 `p2p:<密码>`（密码不是地址）；连接日志里显示的是 `127.0.0.1:<端口>`。
- 服务端 `tuberld` 的日志把所有对端地址打码（`1.2.3.x:25565`）。
- rendezvous 的 topic 是 `SHA-256(密码)` 的前 20 个 hex 字符，消息体是 AES-GCM 密文，
  所以即使有人知道在用哪个服务，也读不到地址、猜不到 topic。

**边界**：这是 P2P 直连，数据包的目的 IP 就是服务端的公网 IP，抓包一定能看到。
真正意义上的隐藏需要中转，而中转会额外增加延迟，本项目不提供该路径。

## 打洞原理（详见 `docs/NAT-TRAVERSAL.md`）

服务端网络是**端口受限锥形 NAT** 时：只有「内网先发给过某个 `IP:端口`」的外部主机才能发进来。
所以两边必须**同时**向对方发包：

1. 双方各自用**同一个 UDP socket**（就是后面跑 KCP 的那个）向 STUN 询问自己的公网 `IP:端口`。
2. 客户端把「我的地址」发到 rendezvous；`tuberld` 收到后把「我的地址」发回去，并开始向客户端打洞。
3. 客户端拿到服务端地址后也开始打洞。两边各发各的，谁的 NAT 先开，对方的包就能进来。
4. 收到 `PUNCH_ACK` → 发 `HELLO`（HMAC 认证）→ 收到 `HELLO_ACK` → KCP 开始跑数据。

`tuberld` 必须用**绑定 25565 的那个 socket** 去打洞，否则 NAT 映射对不上——这也是实现里
UDP 读写全部集中在一个 socket 上的原因。

## IPv6：优先走的一条路

如果服务端有公网 IPv6，它会把自己的 IPv6 端点一起通告出去；客户端有 IPv6 时**两条路同时打洞、同时握手，
谁先成功用谁**，通常赢的是 IPv6——因为没有 NAT，多数情况下根本不需要打洞。

- **直连不等打洞**：拿到候选地址后立刻发 `HELLO`，打洞在后台进行；直连可用时握手就是一次往返，
  完全不用等打洞的超时窗口；
- 服务端从网卡枚举 `2000::/3` 的全局地址，不需要 STUN，也不依赖任何外部服务；
- 客户端同样枚举自己的 IPv6 并通告，所以服务端也能向它打洞（家用路由器的 IPv6 防火墙通常是**有状态**的：
  内网先发过包，回包就放行）；
- 如果路由器对 IPv6 入站是无状态丢弃，这条路径会失败，自动回落到 IPv4 打洞，不影响可用性；
- 通道建立后会固定在那条路径上，不会中途切换。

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

## 平台与架构

模组是**纯 Java 字节码**：没有原生库、没有 JNI、没有 `os.name` / `os.arch` 判断，
所以只要能跑 Fabric Loader ≥ 0.20.1 + Java 25，Windows / Linux / macOS、
x86_64 / aarch64 都可以，不需要为不同平台出不同的包。

（按平台编译的只有 Go 写的服务端转发器，CI 产出 Windows/Linux × amd64/arm64 四份二进制。）

## 许可证

本项目采用 **GNU Lesser General Public License v3.0**（`LGPL-3.0-only`）。

- [`LICENSE`](LICENSE) — LGPL 3.0 正文（附加许可条款）
- [`GPL-3.0.txt`](GPL-3.0.txt) — LGPL 3.0 以引用方式包含的 GPL 3.0 全文

LGPLv3 是"GPLv3 + 额外许可"的形式，其 §4(b) 要求随附一份 GPL 副本，所以两个文件一起才是完整条款
（详见 [`NOTICE`](NOTICE)）。`GPL-3.0.txt` 用这个文件名是故意的：许可证自动识别只认
`LICENSE` / `COPYING` 这类名字，仓库因此仍只显示一个 LGPL-3.0。

LGPL 允许把模组与 Minecraft 这类专有代码链接使用，同时对模组本身的修改保持开源要求：
如果你修改并分发本模组，需要以同样的许可证提供对应源码。

## 已知限制

- 打洞需要一次地址交换（原理上不可避免，见 `docs/RENDEZVOUS.md`）。地址交换走**可插拔的多传输
  层**：默认并行尝试 `mqtt://broker.emqx.io:1883`、`mqtt://test.mosquitto.org:1883`、
  `https://ntfy.sh`，任意一个通即可；也可以换成自建 mosquitto/ntfy，或用 `-peer` 完全关掉。
  它只传几条几百字节的密文，游戏数据一个字节都不经过。
- 对称型 NAT 打洞会失败，此时按设计**不尝试中转**，直接显示原版的连接失败界面。
  **CGNAT 本身不是问题**，只要端到端行为仍是锥形（`tuberl-check.exe` 一测便知），详见
  `docs/NAT-TRAVERSAL.md`。
- 动态公网 IP 没问题：服务端每 45 秒重查一次公网端点（`-refresh`），变了就立刻重新发布；
  客户端连续失败 3 次会自动重建路径。
- 服务端 `tuberld` 需要先启动（或重启后客户端重连），因为打洞是一次性的。
- 隧道不改变 Minecraft 的 `online-mode` 等任何服务端配置。
