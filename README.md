# HorizonBridge

| 仓库 | 是什么 |
|---|---|
| [Horizon](https://github.com/Huaxidesu/Horizon) | 服务端 mod：AE 监控器、TCP 服务、图标导出命令 |
| [HorizonApp](https://github.com/Huaxidesu/HorizonApp) | 手机端 App：AE 监控、物品 / 流体 / 源质终端、公屏聊天 |
| [HorizonIcoOutput](https://github.com/Huaxidesu/HorizonIcoOutput) | 图标库维护包：导出、建库、出包脚本 |
| **[HorizonBridge](https://github.com/Huaxidesu/HorizonBridge)** | 代理插件（本仓库）：App 命令桥、TAB 样式下发、超长聊天守卫 |
| [HorizonChat](https://github.com/Huaxidesu/HorizonChat) | 聊天增强与跨服转发 mod：富文本格式化、跨服转发、成就公告 |

代理侧**通用命令桥**：后端 mod 把「以某个玩家身份执行一条代理命令」的请求发过来，本插件执行并把命令返回的聊天**只回给 App**，不发公屏。

目前 App 用它做 AllMusic 点歌（`/music`），但协议不绑定 music：以后要加其他代理命令（比如其它聊天/活动插件），把命令根加到 `allow-commands` 即可。

另外它也负责给 1.7.10 客户端下发 ServerUtilities 的现代 TAB 页眉页脚（`SU|TabHF` 信道），
玩家进子服时自动重发，客户端无需改配置。详见下文「TAB 样式下发」。

从 1.2.0 起还包含超长聊天守卫：玩家发出超过协议上限的聊天时，代理把内容拆成多条合法消息转发，
避免整条连接被关闭。详见下文「超长聊天守卫」。

## 部署

1. 把 `HorizonBridge.jar` 放进 BC 的 `plugins/`；
2. 重启 BungeeCord（或重载插件）；
3. 编辑 `plugins/HorizonBridge/config.yml`：

> 2.0.0 起插件名与主类改为 `HorizonBridge`，构建产物为 `HorizonBridge.jar`。首次启动会自动把旧 `plugins/AEMobileBridge/` 数据目录迁到 `plugins/HorizonBridge/`（包含配置、绑定、维护密钥与状态）；若两个目录同时存在，会保留旧目录并只用新目录，日志给出告警。业务端口、密钥与协议字段不变。

```yaml
bind: 127.0.0.1          # BC 和后端同机；分开部署时改 0.0.0.0 并加防火墙
port: 44445
secret: aemobile-bridge  # 必须和后端 AEMobile.cfg 的 [bridge] secret 一致
capture-ms: 800          # 默认收集窗口；搜歌这类异步命令由请求方传 captureMs=3500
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
  - allmusic.mute
  - allmusic.push
tab:
  enabled: true
  # 玩家进子服后按这些毫秒数逐次下发；FML 握手完成前的自定义负载会被客户端丢弃，因此需要重发
  delays-ms: [2500, 5000, 8000, 12000, 18000, 26000]
  # 优先用子服 ServerUtilities 上报的 tab.headerText/footerText（Horizon 3.5.1+ 会自动上报）
  prefer-server-config: true
  # 下面两项只是缺省/覆盖，内置默认值是中性的；真正的文案放在 SU 配置里
  header: "&b&l{ONLINE} &7位冒险者在线"    # 支持 \n 换行、& 颜色码
  footer: "&7本服: &b{SERVER}"
chat-guard:
  enabled: true
  # 单条消息的总长上限（UTF-16 字符数）；单段协议上限固定按 256 执行，与 GTNH 客户端 Hodgepodge 对齐。
  # 旧配置中的 enabled:false、split:false 会被忽略，max-length 小于 256 时按 256 生效。
  max-length: 500
  # 始终按 256 字符单段拆分；notify 控制是否向发送者提示。
  split: true
  # 是否向发送者提示处理结果
  notify: true
```

## 协议

TCP 一行一个 JSON：

```json
{"op":"exec","secret":"aemobile-bridge","player":"Steve","command":"music search 晴天","captureMs":3500}
```

返回：

```json
{"ok":true,"found":true,"online":false,"lines":["正在排队搜歌","搜索结果","1->晴天 | ..."]}
```

- `player` 必须是 `[A-Za-z0-9_]{1,16}`；
- `command` 去掉开头的 `/`，根命令必须在 `allow-commands` 里；
- `captureMs` 是命令返回后继续收集聊天的时间（100–10000ms）；
- 命令不存在：`ok:false, found:false, error:"UNKNOWN_COMMAND"`；
- 单玩家 1 秒 1 条、每分钟 30 条。

除 `exec` 外还有几个运维用的 op（同样要带 `secret`）：

| op | 作用 | 返回 |
|---|---|---|
| `tab_source` | **后端上报**：Horizon 把本服 `serverutilities.cfg` 的 `tab.headerText/footerText` 发上来，带 `port`（本服 `server.properties` 端口）由代理反查子服名，也可直接传 `server` 指定；不带 `header`/`footer` 表示清除该缓存 | `{"ok":true,"server":"mgl","synced":N}` |
| `tab_sync` | 立刻给所有在线玩家重发一次页眉页脚 | `{"ok":true,"synced":N}` |
| `tab_status` | 查看开关、下发档位、当前生效的文案，以及各子服上报的原文 | `{"ok":true,"enabled":true,"delays":[...],"header":"...","footer":"...","hasOverride":false,"serverSources":{...}}` |
| `tab_set` | 临时覆盖文案，可传 `header` / `footer`；**只在内存里**，BC 重启失效，传空串表示清除 | `{"ok":true,"synced":N,"hasOverride":true}` |
| `tab_probe` | 故意发一段坏 JSON，客户端会打印 `Failed to parse SU|TabHF packet`，用来确认信道是否连通 | `{"ok":true,"probed":N,"payload":"..."}` |
| `chat_guard` | 查看超长聊天守卫的配置与计数；带 `"enabled":true/false` 时同时修改开关（只在内存，BC 重启失效） | `{"ok":true,"enabled":true,"maxLength":500,"split":true,"notify":true,"overLong":0,"splitMessages":0,"segments":0,"truncated":0,"rejectedCommands":0}` |

## 默认子服绑定

| 命令 | 效果 |
|---|---|
| `/bind sjd` | 将 `sjd` 设为自己的默认子服，下次登录时生效。再次绑定会替换原设置 |
| `/unbind` | 清除自己的绑定，下次登录恢复代理原有选服规则 |

子服名称取自 BC 的 `servers` 配置，大小写不敏感，按 BC 中的规范名保存。玩家只能绑定自己有权进入的子服。绑定只影响首次连接，玩家在线时仍可正常切服。显式设置的 `forced_hosts` 入口保留指定的子服。普通入口在绑定目标被移除、进入权限被撤回或目标正在维护时沿用代理原有选服规则。绑定子服连接失败时，由 BC 按自身配置处理回退。

绑定按玩家 UUID 保存在插件数据目录的 `server-bindings.properties` 中。同一代理的多个入口共享绑定，重启后自动恢复。多个独立代理各自保存。文件损坏或不可读时，代理沿用原有选服规则，绑定命令会提示存储不可用。

## 子服维护联动

在代理的 Bridge 配置中，按 BC 子服名配置独立密钥。未配置时，现有登录和切服行为保持原样。

```yaml
maintenance:
  # 子服在停服踢出前上报动态理由时使用；{reason} 替换为纯文字理由，& 颜色码只在此模板中生效
  reason-format: "【计划维护】{reason}"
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

HorizonChat 1.11.0 及以上的 `gtchat:kickall` / `essentials:kickall` 在踢出前经玩家连接发送 `aemobile:maintenance`：1 字节版本、1 字节操作 `1=update_reason`、2 字节 UTF-8 长度、至多 160 字符的纯文字理由。代理仅接受已注册子服连接发来的合法负载，只更新**当前已处于维护状态**的子服提示并持久化新提示；未维护时不开启维护、不改固定提示，解除维护时随状态一起清除。旧配置无需手工添加 `reason-format`，缺省使用上面的模板；也可用 `/horizonchat reload` 前先重启代理使新配置生效。最终提示最多 256 字符，模板非法或超长时保持原提示并记录告警。

## TAB 样式下发

**文案只有一个来源：子服 ServerUtilities 的 `tab.headerText` / `tab.footerText`。**

- Horizon 3.5.1+ 在玩家登录时反射读本服 `ServerUtilitiesConfig.tab.headerText/footerText`，
  通过 `tab_source` 上报给代理；内容没变不重复发。代理按子服缓存，玩家进服时下发。
- **不用在每台后端填子服名**（3.5.2+）：后端上报自己 `server.properties` 的 `server-port`，
  代理在 `servers:` 里按端口反查（如 25588 → `mgl`），命中时日志输出
  `tab_source: port 25588 -> backend 'mgl'`。端口未命中时退回手填的 `server`，仍未命中则对所有子服生效。
- 生效优先级：`tab_set` 运行时覆盖 → 子服上报值 → `config.yml` 的 `tab.header/footer` → 内置中性文案。
- 内置默认值刻意保持中性（只有 `{ONLINE}` / `{SERVER}`），仓库和 release 里不写具体服务器的
  群号或口号；要改文案请改 SU 配置，改完下一次有人登录就会上报（或手动发一次 `tab_source`）。
- 插件注册 `SU|TabHF` 信道，向 ServerUtilities 发 `{"header":"...","footer":"..."}`（UTF-8 JSON，
  `\n` 换行、`&` 颜色码由客户端转 `§`），文案里的 `{PLAYER}` / `{SERVER}` / `{ONLINE}` 会替换成当前值。
- `ServerConnectedEvent` 触发时客户端还在跑 FML 握手，握手期间的自定义负载会被客户端丢弃，
  所以按 `delays-ms` 阶梯重发；切服或断线后自动停止，不会向旧连接发送。
- **客户端要求**：GTNH 整合包自带的 ServerUtilities，外加 [Horizon](https://github.com/Huaxidesu/Horizon)
  3.5.0+ 的后备钩子（3.6.1 起还会自动处理下述冲突）。

## 跨服玩家列表

按 TAB 只看到当前子服的人，是因为本机使用的 HexaCord 分支**没有实现 `tab_list` 配置** ——
配置能解析，但没有任何代码实例化 `Global` / `GlobalPing`，`tabListHandler` 恒为
`ServerUnique`。改 `config.yml` 的 `tab_list` 无效。

插件自己接管列表（`TabRoster`，`tab.global-list` 默认开），分两条通道下发：

| 通道 | 放什么 | 为什么分开 |
|---|---|---|
| S38 玩家列表包 | **真实玩家名**，不含颜色码、不含队伍名 | 1.7.10 客户端按 32 **字符**校验名字，超限在解码阶段抛异常、netty 关闭连接；而且客户端拿这个字符串当玩家表键，塞颜色码会让 SU 按真实名做的判断全部失效 |
| `SU|TabUD`（插件消息） | 显示文案（`§队伍色[组名] §f/§7玩家名`）与排序数组 | ServerUtilities 自己的通道，客户端 `ModernTabRenderer` **优先**采用它，且每帧按 `sort` 的 `order` 重排。JSON 消息，不受 32 字符限制 |

要解决的问题：本机 HexaCord 分支**没有实现 `tab_list` 配置** —— 配置能解析，但没有任何
代码实例化 `Global` / `GlobalPing`，`tabListHandler` 恒为 `ServerUnique`。改 `config.yml`
的 `tab_list` 无效。

实现要点：

- **接管 `tabListHandler`**：`ServerUnique.onUpdate()` 会自己发裸名字条目，那些键第三方
  删不掉，会留下无颜色无队伍名的残影。换成空实现的 `TabList` 子类后列表完全由插件负责。
- **一个包一个条目**：协议 < 47 的 `write` 只取 `items[0]`，多条目会被静默丢弃。
- **只发差量**：S38 每条只在玩家首次出现时发一次；`SU|TabUD` 的 `update` 只带变化的文案，
  `sort` 每轮全量（客户端要按完整顺序排）。
- **延迟每轮重发**：协议 < 47 的编码只写「名字 + 在线标记 + ping」，客户端按名字查到
  已有条目时只更新 `responseTime`、不重建条目，所以同名重发正好等于「只改延迟」。
- **排序**：观察者所在子服的人在前，其他子服在后，组内按名字。
- **配色**：本服队伍名用队伍色、电压用 GT 原生色、玩家名白色；**跨服整条灰化**
  （队伍名、电压、玩家名全部 `§7`），否则别人服的玩家看起来和自己的队友一样。

队伍与电压数据在子服里，代理读不到，由 Horizon 3.7.2+ 通过 `tab_teams` 上报
（`玩家名 → 组名 \t 队伍色 \t 电压`）。上报是变更驱动的，玩家进出会立刻触发。

### 电压的显示形式

电压放在组名之后、玩家名之前，形如 `§e[HV]`。**颜色码必须位于方括号之前**：
写成 `[§eHV]` 时「`[`」会继承上一个颜色、只有「`HV]`」是彩色的，看上去像括号被染色。
GT 高阶电压带样式（如 `§2§nUV` 是绿色下划线），`leadingColor` 会把开头连续的
样式码整体前置。

客户端没装 ServerUtilities 时只显示真实玩家名（没有队伍名、没有灰白区分），**不会掉线**。
`tab.use-su-display: false` 可强制走这条降级路径，作为回滚开关。

**启用本功能时不要再装 BungeeTabListPlus**，两者会抢同一个列表。

## 玩家进出播报

`PresenceRelay` 在代理侧维护「玩家当前在哪台子服」，据此区分三种情况，而不是笼统报一句
「加入了游戏」：

| 情况 | 播报 |
|---|---|
| 首次进网络 | `玩家 加入了游戏` |
| 服间切换 | `玩家 从 A 切换至 B` |
| 离开网络 | `玩家 离开了游戏` |

只投递给**有在线玩家**的其它子服。空服不发：BungeeCord 会把包缓存到有人进服才投递，
那时通知已经过时了。

子服名到中文名的映射写在 `relay.server-display`，播报前缀取它（`tks → 天空树`）：

```yaml
relay:
  presence: true
  channel: gtnchat
  proxy-display: 跨服
  server-display:
    tks: 天空树
    sjd: 世界岛
```

### TAB 重叠 / 页眉页脚不显示排查

按 TAB 出现**两份列表叠在一起**，或页眉页脚不显示，本质都是三方抢同一个渲染事件
（`RenderGameOverlayEvent.Pre` 的 `PLAYER_LIST`）：

| 参与方 | 行为 |
|---|---|
| NecroTempus 的 PlayerTab | `PlayerTabEnabled=true` 时每帧先 `setCanceled(true)` 再自己画一份（无页眉页脚） |
| Horizon `TabOverlayHook`（3.5.0+） | 事件被抢占时撤销 cancel，直接调 SU 的 `ModernTabRenderer.render()` |
| ServerUtilities mixin | 画带页眉页脚的现代 TAB |

- NecroTempus 与 Horizon 钩子同时在场 → Necro 画一份、SU 画一份 = **重叠**；
- 只有 NecroTempus 在场（没装 Horizon）→ SU 的渲染器永远执行不到 = **页眉页脚不显示**。
- **修复**：客户端 `config/NecroTempusConfig.cfg` 里 `B:PlayerTab=false`；
  Horizon **3.6.1+** 客户端检测到 SU 时会在启动阶段自动停用它（日志搜
  `检测到 NecroTempus 的 PlayerTab 已开启`），配置文件丢了也不会复发。
- `BetterPingDisplay` 是同类冲突：在同一事件里 cancel 后整份重画原版 TAB，直接覆盖 SU 的渲染，
  移除或禁用即可。
- 排查这类问题先对比「正常的实例」和「异常的实例」的 mods 哈希与 `config/` 差异，不要急于修改代码。
  实际案例：玩家导出包与测试实例的 mods 完全一致（含同 sha256 的 Horizon 客户端包），
  唯一差异是导出包缺 `NecroTempusConfig.cfg`、开关走默认 `true`，于是只有导出包重叠。

## 超长聊天守卫

1.7.10 客户端发出超过 100 个 UTF-16 单元的聊天时，代理会直接关闭整条连接，玩家表现为「连接已丢失」，
服务端日志只有一句 `lost connection: Disconnected`。原因是 `UpstreamBridge.handle(Chat)` 在构造
`ChatEvent` **之前**执行长度校验，超限抛出 `IllegalArgumentException`，`HandlerBoss.exceptionCaught`
随即断开连接。

这个位置决定了可选的实现方式：

| 位置 | 能否阻止断线 | 原因 |
|---|---|---|
| 代理管道（本插件，`inbound-boss` 之前） | 能 | 校验发生在更靠后的处理器里，此处可以改写消息 |
| 子服 Forge 模组（含 HorizonChat） | 不能 | 代理在转发之前就断开了，子服收不到这条消息 |
| 代理插件监听 `ChatEvent` | 不能 | 校验在事件构造之前 |

**做法是拆分，不是改走自定义通道。** 每段都是合法的 `C01PacketChatMessage`，子服的禁言、过滤、
聊天记录以及其他模组的 `ServerChatEvent` 全部照常生效。改走自定义负载通道（如 HorizonChat 的
`gtnchat` 信道）可以做到内容无损，但会绕过 `NetHandlerPlayServer.processChatMessage` 的全部治理逻辑，
被禁言的玩家只需改用长消息即可发言。

行为说明：

- 单段上限统一为 **256 字符**，与 GTNH 客户端 Hodgepodge `longerSentMessages=true` 对齐；1.7.10 子服需同时安装放宽 `C01PacketChatMessage` 上限到 256 的 HorizonChat 服务端包。
- 总长超过 `chat-guard.max-length` 的部分截断，不会发送。
- 超长消息始终拆成多条发送；旧配置中的 `split: false` 会被忽略。
- 以 `/` 开头的消息不拆分：拆开后第二段起会被子服当作普通聊天执行。这类消息不转发，
  并向发送者输出「命令超过 N 字符，未发送」。
- 拆分按 UTF-16 单元进行，末位是高位代理字符时回退一位，不会切出孤立的代理字符（emoji 每个占两个单元）。
- 拆分后除首段外的各段不以 `/` 开头：代理会把 `/` 开头的消息交给 `dispatchCommand` 执行，
  玩家可以在超长消息的切分点后植入命令。遇到这种情况会向前收窄切点（内容不变），
  连续斜杠占满整段时才把一个斜杠换成全角。
- 发送者会收到一条提示（`chat-guard.notify: false` 可关闭）。其他玩家看到的是连续的 N 条消息，
  **目前不会合并回一条**；需要合并时再考虑代理与子服协同的方案。

### 长度上限由客户端配置决定

客户端能发出多少字，由客户端自己的配置决定，代理无法改变；代理侧只能决定「收到后怎么处理」。

| 位置 | 配置项 | 作用 |
|---|---|---|
| 客户端 | `config/hodgepodge.cfg` → `tweaks.B:longerSentMessages` | GTNH 默认 `true`。Hodgepodge 的 `MixinC01PacketChatMessage_LongerMessages` 把 `C01PacketChatMessage` 构造器的截断值由原版 100 改成 **256**，`false` 时回到原版 100。GTNH 2.9.0 的该项是布尔值，**只有这两档**，没有可填数字的选项 |
| 子服 | `config/gtnchat/config.yml` → `chat.max-length` | 数字，默认 256。HorizonChat 在服务端成型聊天时按此截断。客户端上的同名文件只影响单机：实测改成 2000 后代理仍然只收到 256 字符，限制来自上表的 Hodgepodge 项。调到小于单段长度时该段会被截掉 |
| 代理 | `plugins/HorizonBridge/config.yml` → `chat-guard.max-length` | 数字，默认 500。总长超过此值的部分不发送 |

三者关系：

- 客户端上限（100 或 256）先起作用。超出的字符在客户端就被截掉，到不了代理，代理也补不回来。
  想让玩家发更长的内容，只能改客户端：`B:longerSentMessages=true`（256）已是 GTNH 提供的最大值。
- `chat-guard.max-length` 只在小于实际消息长度时生效，最小按 256 执行。GTNH 默认客户端上限为 256，
  256 字符以内整条发送，257–500 字符按 256 拆成多段，超过 500 的部分截断。默认 500 为总长留出余量。
- `chat-guard.max-length` 最小按 256 生效，不能再调到 200；需要更严格限制时由上游聊天治理处理。
- `chat.max-length` 应不小于 256，否则子服会在 HorizonChat 成型时再截一次。

生效方式：改客户端配置后重启客户端；改 `chat-guard.max-length` 后重启代理。
实测 120、256 字符整条送达；257 字符拆为 256+1，300 字符拆为 256+44，500 字符拆为 256+244。

排查与验证：

1. 服务端启动日志出现 `chatGuard=true` 表示配置已加载；
2. 玩家登录后发一条 120 或 256 字符的聊天，应正常发出且不掉线；超过 256 字符时按 256 分段；
3. 通过 `chat_guard` op 查看计数：`overLong` 为超长消息数，`splitMessages` 为拆分次数，
   `segments` 为总段数，`rejectedCommands` 为被拒绝的超长命令数；
4. 若计数未增长，说明玩家连接的管道里没有装上守卫，检查日志中是否有 `聊天守卫注入失败`。

长消息保护始终启用，旧配置中的 `chat-guard.enabled: false` 或 `chat-guard.split: false` 会被忽略；`chat-guard.max-length` 至少按 256 生效，`notify` 仍可关闭分条提示。

## 离线玩家

- 用虚拟 `CommandSender`（名字 = 请求里的玩家名）执行，权限按 `offline-permissions` 放行。
- 具体命令的行为由目标插件决定。以 AllMusic 为例：`help/search/list/vote/cancel/mute` 离线可用；
  `select`/`music <id>` 需要服务器**有音乐会话**（AllMusic 客户端在线），否则 AllMusic 自己返回
  “没有播放的玩家”，App 会转成友好提示。

## 构建

需要 Java 8 和 BC 的 API jar（默认取本机 HexaCord）：

```powershell
$env:JAVA_HOME="D:/Library/DevelopmentKit/Java/Zulu/zulu8"
./build.ps1
```

产物：`HorizonBridge.jar`，复制到 BC `plugins/`。
