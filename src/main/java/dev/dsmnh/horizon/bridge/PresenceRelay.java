package dev.dsmnh.horizon.bridge;

import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;

import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 玩家进出子服的跨服播报。
 *
 * <p><b>为什么由代理生成而不是子服</b>：子服的进出事件只知道「有人进来/离开」，
 * 不知道他是从哪个服切过来的。代理在 {@code ServerSwitchEvent} 里能拿到前后两个服，
 * 因此可以区分三种情况：首次进网络、服间切换、离开网络。三种的文案不同，
 * 混成一句会让玩家看到「加入了游戏」却其实只是切服。
 *
 * <p><b>投递范围</b>：只发给「需要知道这件事」的子服 —— 即除事件发生服以外的其它服。
 * 事件发生服自己已经有原版进出提示，再发一遍就是重复。
 *
 * <p><b>不缓存离线玩家</b>：没有玩家的子服不发，避免空服玩家稍后进服时收到一串历史通知。
 */
final class PresenceRelay {

    /** 玩家当前所在子服，用于判断是首次进网络还是切服。 */
    private final ConcurrentMap<String, String> lastServer = new ConcurrentHashMap<String, String>();

    private final HorizonBridge plugin;
    private final Supplier<Iterable<ServerInfo>> servers;

    PresenceRelay(HorizonBridge plugin) {
        this(plugin, () -> ProxyServer.getInstance().getServers().values());
    }

    PresenceRelay(HorizonBridge plugin, Supplier<Iterable<ServerInfo>> servers) {
        this.plugin = plugin;
        this.servers = servers;
    }

    /** 玩家连上某个子服：首次进网络或服间切换。 */
    void onConnected(ProxiedPlayer player, ServerInfo target) {
        if (player == null || target == null) return;
        String name = player.getName();
        String previous = lastServer.put(name, target.getName());

        String text;
        if (previous == null) {
            // 首次进网络：其它服看到「加入了游戏」
            text = "\u00a77" + name + " 加入了游戏";
        } else if (previous.equals(target.getName())) {
            // 同服重连（断线重进），不播
            return;
        } else {
            text = "\u00a77" + name + " 从 " + displayOf(previous) + " 切换至 " + displayOf(target.getName());
        }
        broadcastExcept(target.getName(), text);
    }

    /** 玩家离开网络。 */
    void onQuit(ProxiedPlayer player) {
        if (player == null) return;
        String name = player.getName();
        String previous = lastServer.remove(name);
        if (previous == null) return;
        broadcastExcept(previous, "\u00a77" + name + " 离开了游戏");
    }

    /**
     * 把一条播报投递到除 {@code except} 之外的子服。
     *
     * <p>走 BungeeCord 的 {@code Forward} 子通道，与 AEMobileChat 的跨服帧同一条路。
     * 没有玩家的子服跳过 —— 包会被代理缓存到有人进服才发，那已经过时了。
     */
    private void broadcastExcept(String except, String text) {
        if (!plugin.relayPresence()) return;
        String channel = plugin.relayChannel();
        if (channel == null || channel.isEmpty()) return;

        // 排除的子服即事件发生服：进入或切换时为目标服，退出时为最后所在服。
        byte[] frame = buildFrame(displayOf(except), text);
        if (frame == null) return;

        for (ServerInfo info : servers.get()) {
            if (info.getName().equals(except)) continue;
            boolean hasPlayers = false;
            for (ProxiedPlayer p : info.getPlayers()) {
                if (p.isConnected()) {
                    hasPlayers = true;
                    break;
                }
            }
            if (!hasPlayers) continue;
            try {
                info.sendData(channel, frame);
            } catch (Throwable t) {
                plugin.getLogger().fine("进出播报投递失败 " + info.getName() + ": " + t);
            }
        }
    }

    /**
     * 构造 AEMobileChat 的 {@code TYPE_BROADCAST} 帧。
     *
     * <p>帧格式与 {@code ChatRelay.Out} 一致：{@code GTC1 + 协议 + 类型 + 来源id + 来源显示名
     * + 序号 + 载荷}。代理没有模组的类，只能在这里按格式手写。协议号写 1 ——
     * 这是「帧结构版本」，跨服广播从 1.4.2 起就存在，子服读到协议 1 一定认。
     */
    private byte[] buildFrame(String sourceDisplay, String text) {
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(96);
            java.io.DataOutputStream out = new java.io.DataOutputStream(bos);
            out.write(new byte[] { 'G', 'T', 'C', '1' });
            out.writeByte(1);                          // relay.protocol
            out.writeByte(8);                          // TYPE_BROADCAST
            out.writeUTF("proxy");                     // 来源 id：代理没有 server.id
            out.writeUTF(sourceDisplay);               // 接收端以事件发生服的显示名为前缀
            out.writeLong(System.nanoTime());          // 序号，仅用于去重
            out.writeUTF(text);
            out.flush();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 子服名 → 中文显示名；没有配置时退回子服名。 */
    private String displayOf(String serverName) {
        return plugin.serverDisplayName(serverName);
    }
}
