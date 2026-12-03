# Nbox 1.0.0 订阅兼容

按计划书 §6，对照 [Sub-Store `1028246`](https://github.com/sub-store-org/Sub-Store/tree/1028246d7207bd37c68fd3dba262e5a70ea9781b/backend/src)：预处理、逐条解析、字段标准化、sing-box 输出及测试样例。此处为 Kotlin 独立实现，未嵌入 Sub-Store 代码、后端、脚本或中间模型。

- 明文或 Base64、Clash/Mihomo YAML 和行内节点、Surge/Loon/QX 节点区块继续走同一个导入路径；只提取节点。错误 HTML、无可用节点不保存；部分失败时保留已有节点。
- Shadowrocket 的旧式 VMess/VLESS 分享、WireGuard 分享、Mihomo 和 Loon peer 字段映射、Hysteria UDP 参数、Hysteria2 端口范围和跳跃间隔均纳入样例。
- sing-box 原生节点直接保留原生语义，WireGuard 等 endpoint 与普通 outbound 分开。统一由锁定的官方内核校验；不把不支持的能力降级成其他协议或不安全的设置。
- 不承诺 Sub-Store 所有格式、所有插件和跨平台输出都等价。例如 SOCKS-over-TLS、Surge 独立 WireGuard 区段引用、非 UDP Hysteria 1、XHTTP、特定证书指纹格式等需要锁定内核与原格式语义可对齐后才能映射。
