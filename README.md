> **停止开发声明**
> 本分支是已停止开发的旧 Horizon 实现，仅作历史存档与最低限度参考。
> 代码质量低下，仅供最低限度参考；请勿继续修复、扩展、合并进主分支或用于部署。
> 当前开发与维护请查看本仓库主分支。

# HorizonBridge

BungeeCord 代理侧通用命令桥：接收「以某个玩家身份执行一条代理命令」的请求，执行后把命令返回的
聊天**只回给请求方**，不发公屏。请求方通过 `allow-commands` 限定可执行的命令根，协议不绑定具体业务。

同时提供 ServerUtilities 现代 TAB 页眉页脚阶梯下发、跨服 TAB 玩家列表与玩家进出播报、
子服维护联动、默认子服绑定、超长聊天守卫，以及可选的子服清单上报钩子。本仓库是
AEMobileBridge 的 Horizon 新开发线，包名统一 `dev.dsmnh.horizon.bridge`；旧线仓库保持独立维护。

## 部署

1. 把 `HorizonBridge.jar` 放进代理的 `plugins/`；
2. 重启代理（或重载插件）；
3. 编辑 `plugins/HorizonBridge/config.yml`：

```yaml
bind:
  host: 127.0.0.1        # 监听地址；分开部署时改 0.0.0.0 并配好防火墙
  enabled: true          # 注册 /bind、/unbind 并改写首次连接目标
port: 44445
secret: horizon-bridge   # 与请求方配置保持一致，生产环境必须更换
capture-ms: 800          # 默认收集窗口；异步命令由请求方传 captureMs
allow-commands:
  - music
prefixes:
  - "[肥猫电台]"
  - "[AllMusic3]"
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
  global-list: true      # 接管跨服 TAB 玩家列表，见「跨服玩家列表」
  use-su-display: true   # 用 SU|TabUD 下发文案与排序；false 时只显示真实名
  labels:
    refresh-ms: 2000                        # 名单刷新间隔
    team-template: "§{color}[{team}] "      # {color} 为颜色码字符，{team} 为组名
    voltage-template: "{code}[{voltage}] "  # {code} 为样式码，{voltage} 为电压文本
relay:
  presence: true         # 玩家进出播报，见「玩家进出播报」
  channel: gtnchat
  proxy-display: 跨服
  server-display:
    tks: 天空树
    sjd: 世界岛
maintenance:
  enabled: true          # 总开关，关闭时不拦截连接、不响应维护 op
  tokens: {}             # <子服名>: <32-128 位独立密钥>，见「子服维护联动」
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

缺键一律取内置缺省值，因此现有 `config.yml` 不写新增键也能正常启动；
`maintenance.enabled`、`bind.enabled`、`tab.global-list`、`tab.use-su-display`
均为可回滚的开关。`node-plane` 默认停用，不影响命令桥独立运行。

`bind` 同时支持旧配置的标量写法 `bind: 127.0.0.1`，此时按监听地址解析且绑定功能保持启用；
需要关闭绑定功能时改用上面的段式写法并设 `bind.enabled: false`。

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
| `tab_teams` | 子服模组上报队伍表（玩家名 → 组名、队伍色、电压），供 TAB 名单按队伍色显示 |
| `tab_sync` | 立刻向所有在线玩家重发页眉页脚 |
| `tab_status` | 查看开关、下发档位、当前生效文案与各子服上报原文 |
| `tab_set` | 临时覆盖文案（仅内存，代理重启失效），传空串清除 |
| `tab_probe` | 发送一段坏 JSON，用于确认 `SU\|TabHF` 信道是否连通 |
| `chat_guard` | 查看守卫配置与计数；带 `enabled` 可运行时切换开关 |
| `maintenance_set` | 设置或解除指定子服的维护状态，见「子服维护联动」 |
| `maintenance_status` | 查看指定子服的维护状态，见「子服维护联动」 |

维护相关的两个 op 只接受回环地址，并使用与点歌 `secret` 独立的子服密钥。

## 默认子服绑定

| 命令 | 效果 |
|---|---|
| `/bind sjd` | 将 `sjd` 设为自己的默认子服，下次登录时生效。再次绑定会替换原设置 |
| `/unbind` | 清除自己的绑定，下次登录恢复代理原有选服规则 |

子服名称取自 BC 的 `servers` 配置，大小写不敏感，按 BC 中的规范名保存。玩家只能绑定自己有权进入的子服。绑定只影响首次连接，玩家在线时仍可正常切服。显式设置的 `forced_hosts` 入口保留指定的子服。普通入口在绑定目标被移除、进入权限被撤回或目标正在维护时沿用代理原有选服规则。绑定子服连接失败时，由 BC 按自身配置处理回退。

绑定按玩家 UUID 保存在插件数据目录的 `server-bindings.properties` 中。同一代理的多个入口共享绑定，重启后自动恢复。多个独立代理各自保存。文件损坏或不可读时，代理沿用原有选服规则，绑定命令会提示存储不可用。

`bind.enabled: false` 时 `/bind`、`/unbind` 不注册，首次连接也不改写目标。

## 子服维护联动

在代理的 Bridge 配置中，按 BC 子服名配置独立密钥。未配置时，现有登录和切服行为保持原样。

```yaml
maintenance:
  enabled: true
  tokens:
    tks: "<替换为该子服独立生成的随机密钥>"
```

密钥使用 32–128 个 ASCII 字母、数字、下划线或连字符。同机的 AutoSaveRestart 通过回环地址访问 Bridge 的现有 JSONL 监听。维护接口专用密钥与点歌的 `secret` 独立，每个子服使用不同的密钥。

| op | 字段 | 作用 |
|---|---|---|
| `maintenance_set` | `server`、`token`、`active`（布尔值），可选 `message` | 设置或解除指定子服的维护状态 |
| `maintenance_status` | `server`、`token` | 查看指定子服的维护状态 |

成功返回 `ok: true`、`server` 和 `active`。启用维护时可传一行最多 256 个 UTF-16 代码单元的提示。维护状态先写入插件数据目录内的 `maintenance.properties`，再对外生效。备份文件时应包含该状态文件。首次连接维护子服的玩家在断开界面收到提示，维护已开启时，从其他子服发起切换的玩家保留原连接并在聊天栏收到提示。若维护在切换途中才开启，HexaCord v148 可能已释放旧连接，此时玩家会收到维护提示并断开。

维护状态在代理进程重启后恢复。异常断电后的状态取决于文件系统持久化。若状态文件无法读取或解析，代理会拦截已配置维护密钥的子服，其他子服仍正常处理连接。请恢复有效的 `maintenance.properties` 备份后重启代理。

`maintenance.enabled: false` 时不拦截任何连接，维护 op 返回 `ok:false, error:"MAINTENANCE_DISABLED"`，状态文件不再读取。

## TAB 样式下发

文案优先级：`tab_set` 运行时覆盖 → 子服上报值 → `config.yml` 的 `tab.header/footer` → 内置中性文案。
插件注册 `SU|TabHF` 信道发送 UTF-8 JSON，`{PLAYER}` / `{SERVER}` / `{ONLINE}` 会替换为当前值。
`ServerConnectedEvent` 触发时客户端仍在 FML 握手，自定义负载会被丢弃，因此按 `delays-ms` 阶梯重发；
切服或断线后停止向旧连接发送。

### TAB 重叠 / 页眉页脚不显示排查

按 TAB 出现两份列表叠加或页眉页脚不显示，原因是三方争抢 `RenderGameOverlayEvent.Pre` 的
`PLAYER_LIST`：

| 参与方 | 行为 |
|---|---|
| NecroTempus 的 PlayerTab | 每帧先 `setCanceled(true)` 再自绘一份（无页眉页脚） |
| 子服模组 `TabOverlayHook` | 事件被抢占时撤销 cancel，调用 SU 的 `ModernTabRenderer.render()` |
| ServerUtilities mixin | 绘制带页眉页脚的现代 TAB |

处理方式：客户端关闭 `NecroTempusConfig.cfg` 的 `B:PlayerTab`；`BetterPingDisplay` 属同类冲突，
移除或禁用即可。排查时先对比正常与异常实例的模组哈希与 `config/` 差异。

## 跨服玩家列表

按 TAB 只看到当前子服的人，原因是本机使用的 HexaCord 分支**没有实现 `tab_list` 配置** ——
配置能解析，但没有任何代码实例化 `Global` / `GlobalPing`，`tabListHandler` 恒为
`ServerUnique`。修改代理 `config.yml` 的 `tab_list` 无效。

插件自行接管列表（`TabRoster`，配置项 `tab.global-list`，默认启用），分两条通道下发：

| 通道 | 放什么 | 为什么分开 |
|---|---|---|
| S38 玩家列表包 | **真实玩家名**，不含颜色码、不含队伍名 | 1.7.10 客户端按 32 **字符**校验名字，超限在解码阶段抛异常、netty 关闭连接；客户端同时以该字符串作为玩家表键，写入颜色码会使 ServerUtilities 按真实名执行的判断全部失效 |
| `SU\|TabUD`（插件消息） | 显示文案（`§队伍色[组名] §e[HV] §f/§7玩家名`）与排序数组 | ServerUtilities 自有通道，客户端 `ModernTabRenderer` 优先采用，并按 `sort` 的 `order` 每帧重排；JSON 消息不受 32 字符限制 |

实现要点：

- **接管 `tabListHandler`**：`ServerUnique.onUpdate()` 会自行写入仅含玩家名的条目，本插件无从获知
  这些键，无法移除，列表会残留无队伍名的条目。替换为空实现的 `TabList` 子类后列表完全由插件负责。
- **一个包一个条目**：协议 < 47 的编码只取 `items[0]`，多条目会被静默丢弃。
- **只发差量**：S38 条目只在玩家首次出现时发送；`SU|TabUD` 的 `update` 只带变化的文案，
  `sort` 每轮全量（客户端按完整顺序重排）。
- **延迟每轮重发**：协议 < 47 的编码只写「名字 + 在线标记 + ping」，客户端按名字查到已有条目时
  只更新 `responseTime`、不重建条目，因此同名重发正好等于只更新延迟。
- **排序**：观察者所在子服的人在前，其他子服在后，组内按名字。
- **配色**：本服队伍名使用队伍色，电压使用 GT 原生色，玩家名白色；跨服整条灰化
  （队伍名、电压、玩家名全部 `§7`），否则其他子服的玩家与自己的队友无法区分。

队伍与电压数据位于子服，代理无法读取，由子服模组（HorizonModServer）通过 `tab_teams` 上报
（`玩家名 → 组名 \t 队伍色 \t 电压`）。上报由变更驱动，玩家进出会立即触发。

### 电压的显示形式

电压位于组名之后、玩家名之前，形如 `§e[HV]`。颜色码必须位于方括号之前：写成 `[§eHV]` 时
左括号会继承上一个颜色、只有 `HV]` 带颜色，表现为括号被染色。GT 高阶电压带样式
（如 `§2§nUV` 为绿色下划线），`leadingColor` 会把开头连续的样式码整体前置。

### 文案模板与刷新间隔

两条文案段的格式可通过 `tab.labels` 调整，缺省值与内置格式一致：

| 配置项 | 缺省值 | 占位符 |
|---|---|---|
| `tab.labels.team-template` | `§{color}[{team}] ` | `{color}` 颜色码字符、`{team}` 组名 |
| `tab.labels.voltage-template` | `{code}[{voltage}] ` | `{code}` 样式码、`{voltage}` 电压文本 |
| `tab.labels.refresh-ms` | `2000` | 名单刷新间隔，下限 500ms |

模板使用 `§` 原生颜色码；模板缺少对应占位符时保持内置格式，避免误配置丢失整段内容。

客户端未安装 ServerUtilities 时只显示真实玩家名（没有队伍名、没有灰白区分），**不会断开连接**。
`tab.use-su-display: false` 可强制走该降级路径，作为回滚开关。

启用本功能时不应再安装 BungeeTabListPlus，两者会争用同一个列表。

## 玩家进出播报

`PresenceRelay` 在代理侧维护「玩家当前所在子服」，据此区分三种情况，而非统一播报加入游戏：

| 情况 | 播报 |
|---|---|
| 首次进网络 | `玩家 加入了游戏` |
| 服间切换 | `玩家 从 A 切换至 B` |
| 离开网络 | `玩家 离开了游戏` |

只投递给**有在线玩家**的其它子服。空服不发送：BungeeCord 会把包缓存到有人进服才投递，
此时通知已经过期。

子服名到中文名的映射写在 `relay.server-display`，播报前缀取该映射：

```yaml
relay:
  presence: true
  channel: gtnchat
  proxy-display: 跨服
  server-display:
    tks: 天空树
    sjd: 世界岛
```

`relay.channel` 必须与子服聊天模组（HorizonChat）的 `relay.channel` 一致；
`relay.proxy-display` 是代理自身生成播报时使用的来源显示名。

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

## 测试

```powershell
pwsh -File tests/run.ps1
```

脚本用 Java 8 编译全部源码与测试（classpath 为 BC API jar，gson 已包含在其中），
随后依次执行三个测试主类，任一失败即返回非零退出码：

| 测试 | 覆盖范围 |
|---|---|
| `MaintenanceGateTest` | 维护状态持久化、独立密钥校验、首次连接与切服拦截、存储异常后的拦截行为 |
| `ServerBindingsTest` | `/bind`、`/unbind`、首次连接改向、维护与权限过滤、存储损坏时的回退 |
| `TabLabelsTest` | 文案拼接、跨服灰化、电压前置、截断与控制字符清理、排序规则 |
