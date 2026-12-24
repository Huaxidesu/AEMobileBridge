# HorizonBridge

运行在 BungeeCord / HexaCord 代理端的通用命令桥与连接增强插件。后端模组可请求代理解析或执行白名单命令，并把结果定向返回给 HorizonApp。

## 功能

- 通用代理命令桥，支持异步命令输出收集。
- 向 1.7.10 客户端阶梯下发 ServerUtilities 现代 TAB 页眉、页脚及跨服名单。
- 玩家默认子服绑定：`/bind <子服>` 与 `/unbind`。
- 超长聊天守卫：按协议上限拆分长消息，避免连接断开。
- 维护状态联动：显示维护提示，停服踢出时可更新本次维护理由。
- 玩家进出与跨服提醒文案配置。

## 部署

1. 将 `HorizonBridge.jar` 放入代理的 `plugins/`。
2. 重启代理。
3. 编辑 `plugins/HorizonBridge/config.yml`。

主要配置组包括代理命令桥地址与允许命令、TAB 文案与重发延迟、`chat-guard`、`maintenance` 子服维护密钥与理由模板，以及玩家进出播报和默认子服绑定。

> 插件名已迁移为 HorizonBridge。首次启动会把旧插件数据目录迁移到 `plugins/HorizonBridge/`；新旧目录同时存在时使用新目录并输出告警。协议端口与配置字段保持兼容。

## 维护提示

维护密钥按子服分别配置，支持启用、解除、读取状态以及动态更新维护理由。控制字符、颜色注入与超过协议上限的文本会被拒绝，无效输入保持原提示并记录告警。

## 构建

需要 Java 8 与 BungeeCord 兼容 API，执行 `./build.ps1`，产物为 `HorizonBridge.jar`。

## 许可
MIT。
