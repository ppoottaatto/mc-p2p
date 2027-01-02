## tuberl v1.1.0

项目从 `mc-p2p` 改名为 `Tuberl`，这一版把名字和功能一起改了。

### 改名

| 旧 | 新 |
| --- | --- |
| 仓库 `mc-p2p` | `tuberl`（旧地址自动跳转） |
| `mckcp.exe` | `tuberld.exe` |
| `mkclient` / `mcping` / `mcecho` / `mcrtt` / `mkprobe` / `mkcheck` | `tuberl-client` / `tuberl-ping` / `tuberl-echo` / `tuberl-rtt` / `tuberl-probe` / `tuberl-check` |
| Java 包 `mckcp.*` | `tuberl.*` |
| 模组 id `mc-p2p` | `tuberl` |
| 服务器列表文件 `mc-p2p.txt` | `tuberl.txt` |
| 环境变量 `MCKCP_PSK` | `TUBERL_PSK` |

### 端口参数

`tuberld` 新增三个参数，`-port` 保留为默认值来源：

- `-port-udp <端口>`：对外 UDP 端口；
- `-port-mc <端口>`：Minecraft 服务器 TCP 端口；
- `-port-tcp <端口>`：额外监听 TCP 并原样转发（不传就不监听 TCP）。

例：

```powershell
tuberld.exe -port-udp 25566                      # UDP 25566 -> MC 25565，不监听 TCP
tuberld.exe -port 25566 -port-mc 25567           # UDP 25566 -> MC 25567
tuberld.exe -port-udp 25566 -port-tcp 25565      # 隧道 + 原版 TCP 直连并存
```

### 玩家真实 IP（可选，默认关闭）

新增 `-proxy-protocol`：打开后隧道在连到 Minecraft 服务器时先写一行 PROXY protocol，
把玩家地址交给服务端。地址由客户端自己 STUN 探测后放进 HELLO（隧道看不到——frpc 会改写源地址）。

- 服务端需要配合：Paper/Leaf 里把 `proxies.proxy-protocol` 设为 `true`；
- 打开后所有连接都必须带这个头，所以服务端不要继续接受别的来源直连；
- 客户端 STUN 结果缓存 5 分钟，只有一次连接会多一个往返；STUN 全部失败时退回普通转发。

### 原版写法自动选路

这一版把“填地址”的行为改得更省事：

- **纯 `host[:port]`**（和原版写法一样，不写端口按 25565）：立刻开始 UDP 隧道，
  50 毫秒后再发起原版 TCP 连接，**哪条先连上就用哪条**；
  连接界面的状态文字后面会标出实际生效的协议，例如 `正在连接到服务器… (UDP)` 或 `(TCP)`。
- `tcp:host:port`：只用原版 TCP，不额外显示括号。
- `udp:host[:port]`：只用 UDP 隧道，不额外显示括号（不写端口按 25565）。
- `tcp:<密码>`：rendezvous 查服务端公网 IPv6 后原版 TCP 直连（靠写法与 `tcp:host:port` 区分）。
- `p2p:<密码>`：双向打洞，行为不变。

这样服务端只开隧道、或只开 TCP、或两个都开时，都不用再手动选协议。

### 兼容性

- HELLO 只在末尾追加可选字段，旧客户端连新服务端、新客户端连旧服务端都能用；
- 老版本客户端不报地址，服务端就按 `127.0.0.1` 处理，和以前一致。

