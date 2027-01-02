## tuberl v1.2.0

### 自建信令，不再依赖公共 MQTT

`tuberld` 新增 `-signal-port`：

```powershell
tuberld.exe -port-udp 26000 -port-mc 26000 -psk potatoserver -signal-port 7000
```

- 这个端口只跑**原始 TCP 帧**（4 字节长度前缀 + 单行 ASCII），全程没有 HTTP，可以穿过带 DPI 的 TCP 隧道；
- 加了它就**不再连接** `broker.emqx.io` / `test.mosquitto.org` / `ntfy.sh`；
- 转发的是密文：topic = `sha256("tuberl-topic-v1|" + psk)`，负载 AES-GCM，信令服务器读不到地址。

### 客户端地址写法

```
p2p:{1.2.3.4:7000}{example.com:7000}
```

- 大括号里是自建信令服务器的 `host:port`，可以写多个，**先响应的为准**；
- `p2p:<密码>` 的旧写法保留，仍然走公共 MQTT / ntfy；
- 自建信令的密码来自 `-Dtuberl.psk=密码` 或 `tuberl.cfg` 里的 `psk: 密码`，都不写则用固定占位值；
- `udp:` / `tcp:` / 裸 `host:port` 等写法不受影响。
`tuberld` 还会读当前目录里与自己同名的文本文件（忽略后缀、排除自己），
只有恰好一个匹配文件时才把内容拆成参数拼在命令行后面；数量不是 1、不是文本、或参数非法时，
行为和没加这个功能一致（非法参数照常报错退出 2）。

### 其它

- 版本号 1.2.0，模组构建仍是 26.3 与 1.21.11 两个；
- release 附四个平台工具压缩包（`tuberl-tools-<os>-<arch>.zip`）。
