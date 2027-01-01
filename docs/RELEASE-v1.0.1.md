# tuberl v1.0.1

## 界面

`p2p` 条目在连接时，标题会带上实际使用的路径：

```
正在连接至服务器… (IPv4 P2P)
正在连接至服务器… (IPv6 Direct)
正在连接至服务器… (IPv6 P2P)
```

只改 `p2p` 条目，`udp:` 和普通服务器保持原样。连接失败的界面和文案**回到原版**，不再有自定义提示。

## 修复

**`p2p:` 条目进多人游戏界面就能 ping，不用先手动进一次**

原版刷新服务器列表时只等一小会儿，而 `p2p:` 要先做 STUN、rendezvous 交换地址、打洞，
通常需要一两秒，于是第一次 ping 一律超时（显示"无法连接到服务器"），
只有手动进入过一次、隧道已经建好之后才恢复正常。

现在模组在游戏启动时就把所有 `p2p:` 条目的隧道在后台建起来，进界面时它已经就绪；
`udp:` 条目本来只绑 socket，一直是即时的。

**转发程序记录打洞是否被回应**

以前收到 PUNCH_ACK 直接丢弃，日志里看不出对端的 IPv4/IPv6 到底哪个通。
现在会记录 `punch ack from <地址>`（首次出现时记一次），连接请求那行也会同时列出对端的 IPv6。

## 新增

- `tcp:<密码>` 地址：向 rendezvous 查一次服务端的公网 IPv6，然后用**原版 TCP** 直接连它（端口沿用服务端通告的端口）。没有隧道、没有回环桥、没有额外加密，连接界面的标题显示 `(IPv6 Direct)`。

- `tuberld -version` 打印版本号（`tuberld 1.0.1`），启动日志第一行也带版本
- 日志里的地址一律打码

## 许可证

改为 **LGPL-3.0-only**：`LICENSE` 是 LGPL 3.0 正文，`GPL-3.0.txt` 是它按 §4(b) 要求
随附的 GPL 3.0 全文，`NOTICE` 说明两者关系。

## 包含内容

| 文件 | 说明 |
| --- | --- |
| `tuberl-1.0.1+mc26.3fabric.jar` | Fabric 26.3 客户端模组（Java 25） |
| `tuberl-1.0.1+mc1.21.11fabric.jar` | Fabric 1.21.11 客户端模组（Java 21），功能与上一行完全一致 |
| `tuberld-windows-amd64.exe` / `tuberld-windows-arm64.exe` | 服务端转发程序（Windows） |
| `tuberld-linux-amd64` / `tuberld-linux-arm64` | 服务端转发程序（Linux） |

## 服务端

```powershell
tuberld.exe -port 25565 -psk "自己的密码"
```

- `-port` 同时决定 UDP 监听端口和 TCP 目标端口；
- `-psk` 可选，不写就是只接受匿名直连；
- `-psk-only` 只接受带密钥的客户端；
- `-check-psk` 检查密码是否已被别人使用（退出码 0 空闲 / 3 占用）；
- `-log <文件>` 同时写日志，适合后台运行。

## 客户端

把对应版本的 jar 放进 `mods/`：26.3 用 Java 25，1.21.11 用 Java 21，都不需要 Fabric API。
服务器列表在 jar 内的 `tuberl.txt`，一行一个，没有引号时第一个冒号分隔名称和地址：

```
Minecraft服务器:p2p:你的密码
Minecraft服务器2:udp:1.2.3.4:1234
滑滑水:mc.huahuamc.cn
```

名称或地址本身含冒号时用英文双引号括起来（引号不会写进结果）：

```
"example:example":udp:1.2.3.4:1234
example:example:"3c3u.cn:25565"
"p2p:只想写地址"                 → 整行一段引号就是地址，名称用默认名
```

## 升级提示

服务端与客户端**都要更新**：MTU 与 KCP 规则两端必须一致。
