# HorizonBridge

BungeeCord 代理侧通用命令桥：接收「以某个玩家身份执行一条代理命令」的请求，执行后把命令返回的
聊天**只回给请求方**，不发公屏。请求方通过 `allow-commands` 限定可执行的命令根，协议不绑定具体业务。

同时提供三项代理侧能力：ServerUtilities 现代 TAB 页眉页脚阶梯下发、超长聊天守卫、
可选的子服清单上报钩子。本仓库是 AEMobileBridge 的 Horizon 新开发线，包名统一
`dev.dsmnh.horizon.bridge`；旧线仓库保持独立维护。

## 部署

1. 把 `HorizonBridge.jar` 放进代理的 `plugins/`；
2. 重启代理（或重载插件）；
3. 编辑 `plugins/HorizonBridge/config.yml`：

```yaml
bind: 127.0.0.1          # 代理与请求方同机；分开部署时改 0.0.0.0 并配好防火墙
port: 44445
secret: horizon-bridge   # 与请求方配置保持一致，生产环境必须更换
capture-ms: 800          # 默认收集窗口；异步命令由请求方传 captureMs
allow-commands:
  - music
offline-permissions:
  - allmusic.play
  - allmusic.search
  - allmusic.vote
  - allmusic.list
  - allmusic.cancel
tab:
  enabled: true
  delays-ms: [2500, 5000, 8000, 12000, 18000, 26000]
  prefer-server-config: true
  header: "&b&l{ONLINE} &7位冒险者在线"
  footer: "&7本服: &b{SERVER}"
chat-guard:
  enabled: true
  max-length: 500
  split: true
  notify: true
node-plane:
  enabled: false         # 见「子服清单上报钩子」
  host: 127.0.0.1
  port: 44443
  transport: http
  path: /node/report
  timeout-ms: 2000
```

`node-plane` 默认停用，不影响命令桥独立运行。

## 协议

TCP 一行一个 JSON：

```json
{"op":"exec","secret":"horizon-bridge","player":"Steve","command":"music search 晴天","captureMs":3500}
```

返回：

```json
{"ok":true,"found":true,"online":false,"lines":["正在排队搜歌","搜索结果"]}
```

- `player` 必须是 `[A-Za-z0-9_]{1,16}`；
- `command` 去掉开头的 `/`，根命令必须在 `allow-commands` 里；
- `captureMs` 是命令返回后继续收集聊天的时间（100–10000ms）；
- 命令不存在返回 `ok:false, found:false, error:"UNKNOWN_COMMAND"`；
- 单玩家 1 秒 1 条、每分钟 30 条。

运维 op（同样需带 `secret`）：

| op | 作用 |
|---|---|
| `tab_source` | 子服模组上报 `tab.headerText/footerText`，带 `port` 由代理反查子服名；不带 `header`/`footer` 表示清除缓存 |
| `tab_sync` | 立刻向所有在线玩家重发页眉页脚 |
| `tab_status` | 查看开关、下发档位、当前生效文案与各子服上报原文 |
| `tab_set` | 临时覆盖文案（仅内存，代理重启失效），传空串清除 |
| `tab_probe` | 发送一段坏 JSON，用于确认 `SU\|TabHF` 信道是否连通 |
| `chat_guard` | 查看守卫配置与计数；带 `enabled` 可运行时切换开关 |

## TAB 样式下发

文案优先级：`tab_set` 运行时覆盖 → 子服上报值 → `config.yml` 的 `tab.header/footer` → 内置中性文案。
插件注册 `SU|TabHF` 信道发送 UTF-8 JSON，`{PLAYER}` / `{SERVER}` / `{ONLINE}` 会替换为当前值。
`ServerConnectedEvent` 触发时客户端仍在 FML 握手，自定义负载会被丢弃，因此按 `delays-ms` 阶梯重发；
切服或断线后停止向旧连接发送。

按 TAB 出现两份列表叠加或页眉页脚不显示，原因是三方争抢 `RenderGameOverlayEvent.Pre` 的
`PLAYER_LIST`：

| 参与方 | 行为 |
|---|---|
| NecroTempus 的 PlayerTab | 每帧先 `setCanceled(true)` 再自绘一份（无页眉页脚） |
| 子服模组 `TabOverlayHook` | 事件被抢占时撤销 cancel，调用 SU 的 `ModernTabRenderer.render()` |
| ServerUtilities mixin | 绘制带页眉页脚的现代 TAB |

处理方式：客户端关闭 `NecroTempusConfig.cfg` 的 `B:PlayerTab`；`BetterPingDisplay` 属同类冲突，
移除或禁用即可。排查时先对比正常与异常实例的模组哈希与 `config/` 差异。

## 超长聊天守卫

1.7.10 客户端发出超过协议上限的聊天时，代理在构造 `ChatEvent` **之前**执行长度校验并断开连接。
因此只有代理管道（`inbound-boss` 之前）能改写消息；子服 Forge 模组与监听 `ChatEvent` 的插件都无法阻止断线。

做法是**拆分而非改走自定义通道**：每段都是合法的 `C01PacketChatMessage`，子服的禁言、过滤与
`ServerChatEvent` 全部照常生效。改走自定义负载通道虽可内容无损，却会绕过
`NetHandlerPlayServer.processChatMessage` 的治理逻辑。

- 上限按客户端协议版本判定：1.11（协议 315）起 256 字符，之前 100；
- 总长超过 `chat-guard.max-length` 的部分截断；`split: false` 时只截断到协议上限；
- 以 `/` 开头的消息不拆分，直接拒绝并提示；拆分点会避开以 `/` 开头的后续段；
- 按 UTF-16 单元切分，末位为高位代理字符时回退一位。

客户端实际可发送长度由自身的 `hodgepodge.cfg`（`tweaks.B:longerSentMessages`）决定，代理无法改变：

| 位置 | 配置项 | 作用 |
|---|---|---|
| 客户端 | `config/hodgepodge.cfg` | GTNH 默认 `true`（256 字符），`false` 时回到原版 100 |
| 子服 | `config/dsmnhchat/config.yml` → `chat.max-length` | 默认 256，成型聊天时截断；应大于单段长度 |
| 代理 | `plugins/HorizonBridge/config.yml` → `chat-guard.max-length` | 默认 500，超出部分不发送 |

`chat-guard.enabled: false` 可快速回滚到旧行为。

## 子服清单上报钩子

`node-plane` 是可停用的运维钩子，启用后把代理 `servers:` 中的子服清单以 JSON 上报到配置的
HTTP 端点或 TCP 地址。**它不实现 Horizon 协议的帧编解码、鉴权与节点注册**，也不占用节点身份；
节点注册由各子服的 HorizonModServer 完成，协议契约中也没有对应的代理侧 op。
上报在守护线程执行，失败只记录日志，不影响命令桥运行。若要让代理成为协议内节点，
需先在 HorizonProtocol 契约中登记对应通道，本仓库不私自扩展。

## 离线玩家

以虚拟 `CommandSender`（名字取请求的玩家名）执行，权限按 `offline-permissions` 放行。
具体命令行为由目标插件决定：以 AllMusic 为例，`help/search/list/vote/cancel/mute` 离线可用，
`select`/`music <id>` 需要在线音乐会话。

## 构建

需要 Java 8 与 BungeeCord API jar（通过 `BC_API_JAR` 指定，未设置时取常见本机路径）：

```powershell
$env:JAVA_HOME = "<Java 8 安装目录>"
$env:BC_API_JAR = "<BungeeCord API jar>"
./build.ps1
```

产物 `HorizonBridge.jar`，复制到代理 `plugins/`。脚本每次构建使用独立的 `build/classes-*`
输出目录，不递归清理旧产物。
