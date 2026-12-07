package dev.dsmnh.horizon.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.protocol.packet.PlayerListItem;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;

/**
 * 跨服 TAB 玩家列表。
 *
 * <p><b>要解决的问题</b>：本机 HexaCord 分支没有实现 {@code tab_list} 配置
 * （{@code tabListHandler} 恒为 {@code ServerUnique}，TAB 只显示当前子服的人）；
 * 需要显示全代理玩家，队伍名按队伍色、本服在上跨服在下、跨服染灰。
 *
 * <p><b>为什么分两条通道下发</b>：
 * <ol>
 *   <li><b>S38 只写真实玩家名</b>。1.7.10 的 {@code S38PacketPlayerListItem} 读名字按
 *       32 <b>字符</b> 上限校验，超限在解码阶段抛异常、netty 关闭连接（正式服日志的
 *       {@code 40 > 32}）。而且客户端拿这个字符串当 {@code playerInfoMap} 的键，
 *       写成带颜色码的长串会让 SU 按真实名做的判断全部失效。</li>
 *   <li><b>文案与顺序走 {@code SU|TabUD}</b>。这是 ServerUtilities 自己的通道，
 *       客户端 {@code TabDisplayHandler} 收下后在 {@code ModernTabRenderer} 里
 *       <em>优先</em>使用（{@code getDisplayName} 命中就不再走 scoreboard），
 *       并按 {@code sort} 的 {@code order} 每帧重排。JSON 插件消息，不受 32 字符限制。</li>
 * </ol>
 *
 * <p><b>为什么需要接管 {@code tabListHandler}</b>：默认的 {@code ServerUnique.onUpdate()}
 * 会自行写入仅含玩家名的条目，本类无从获知这些键，无法移除，列表会残留无队伍名的条目。
 *
 * <p><b>客户端没装 SU 时</b>：只显示 S38 的真实名（没有队伍名、没有灰白区分），
 * 不再退回把队伍名拼进 S38 的做法，该做法会导致客户端断开连接。
 */
final class TabRoster {

    /**
     * 缺省刷新间隔，用于补齐延迟变化与遗漏的上下线。
     *
     * <p>2 秒是延迟显示与开销之间的折中：每轮每人一个短包（名字 + ping，约 20 字节），
     * 10 人在线时每秒约 10 个包。原版后端同样每 20 tick 刷新一次延迟，量级相当。
     */
    static final int DEFAULT_REFRESH_MS = 2000;

    /** ServerUtilities 的 TAB 显示名/排序通道。 */
    static final String SU_DISPLAY_CHANNEL = "SU|TabUD";

    /** SU 的 modid，用来判断客户端装没装它。 */
    private static final String SU_MODID = "serverutilities";

    private final HorizonBridge plugin;

    /** 各子服上报的「玩家名 → 组名\t颜色」。队伍在子服里，代理读不到。 */
    private final ConcurrentMap<String, Map<String, String>> teamsByServer =
            new ConcurrentHashMap<String, Map<String, String>>();

    /** 观察者名 → 上一轮实际下发的文案，只发差量。 */
    private final ConcurrentMap<String, Map<String, String>> sentTo =
            new ConcurrentHashMap<String, Map<String, String>>();

    /** 名单刷新间隔，取自配置项 {@code tab.labels.refresh-ms}。 */
    private final long refreshMs;

    TabRoster(HorizonBridge plugin) {
        this(plugin, DEFAULT_REFRESH_MS);
    }

    TabRoster(HorizonBridge plugin, int refreshMs) {
        this.plugin = plugin;
        this.refreshMs = Math.max(500, refreshMs);
    }

    void start() {
        ProxyServer.getInstance().getScheduler().schedule(plugin, new Runnable() {
            @Override
            public void run() {
                try {
                    refreshAll();
                } catch (Throwable t) {
                    plugin.getLogger().warning("TAB 列表刷新失败: " + t);
                }
            }
        }, refreshMs, refreshMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** 记录某个子服上报的队伍表。 */
    void putTeams(String server, Map<String, String> teams) {
        if (server == null) return;
        if (teams == null) {
            teamsByServer.remove(server);
        } else {
            teamsByServer.put(server, teams);
        }
    }

    /**
     * 把玩家的 {@code tabListHandler} 换成不写列表的占位实现。
     *
     * <p>必须在 {@code PostLoginEvent} 里替换：此时 {@code UpstreamBridge} 的构造已跑完
     * （它调用过旧的 {@code onConnect()}），所以替换后要由本类自己补一次全量下发。
     */
    void takeOver(ProxiedPlayer player) {
        try {
            Field field = findTabListField(player.getClass());
            if (field == null) {
                plugin.getLogger().warning("找不到 tabListHandler 字段，TAB 跨服不可用");
                return;
            }
            field.setAccessible(true);
            Object current = field.get(player);
            if (current instanceof SilentTabList) return;
            field.set(player, new SilentTabList(player));
            if (plugin.debugTab()) {
                plugin.getLogger().info("[TabRoster] 已接管 " + player.getName() + " 的 tabListHandler");
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("接管 tabListHandler 失败：" + player.getName() + " " + t);
        }
    }

    private static Field findTabListField(Class<?> type) {
        for (Class<?> t = type; t != null && t != Object.class; t = t.getSuperclass()) {
            for (Field f : t.getDeclaredFields()) {
                if (net.md_5.bungee.tab.TabList.class.isAssignableFrom(f.getType())) return f;
            }
        }
        return null;
    }

    /** 什么都不发的列表处理器：列表内容完全交给 {@link TabRoster}。 */
    static final class SilentTabList extends net.md_5.bungee.tab.TabList {

        SilentTabList(ProxiedPlayer player) {
            super(player);
        }

        @Override
        public void onUpdate(PlayerListItem packet) {}

        @Override
        public void onPingChange(int ping) {}

        @Override
        public void onServerChange() {}

        @Override
        public void onConnect() {}

        @Override
        public void onDisconnect() {}
    }

    /** 玩家下线时清掉它的记录。 */
    void forget(ProxiedPlayer player) {
        if (player == null) return;
        sentTo.remove(player.getName());
    }

    /** 重新汇总并向所有在线玩家推送。 */
    void refreshAll() {
        Collection<ProxiedPlayer> online = ProxyServer.getInstance().getPlayers();
        if (online.isEmpty()) {
            sentTo.clear();
            return;
        }

        List<TabLabels.Entry> all = new ArrayList<TabLabels.Entry>(online.size());
        for (ProxiedPlayer target : online) {
            String server = serverOf(target);
            String[] team = teamOf(server, target.getName());
            all.add(new TabLabels.Entry(target.getName(), server, team[0], team[1]));
        }

        for (ProxiedPlayer viewer : online) {
            try {
                pushTo(viewer, all, online);
            } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "TAB 下发失败：" + viewer.getName(), t);
            }
        }

        if (plugin.debugTab()) {
            StringBuilder sb = new StringBuilder("[TabRoster] 已向 " + online.size() + " 名玩家推送；");
            for (ProxiedPlayer viewer : online) {
                sb.append(' ').append(viewer.getName()).append('(').append(serverOf(viewer)).append(")=");
                Map<String, String> m = sentTo.get(viewer.getName());
                if (m == null || m.isEmpty()) {
                    sb.append("空");
                } else {
                    sb.append('[');
                    boolean first = true;
                    for (String v : m.values()) {
                        if (!first) sb.append(" | ");
                        sb.append(v);
                        first = false;
                    }
                    sb.append(']');
                }
            }
            plugin.getLogger().info(sb.toString());
        }
    }

    private void pushTo(ProxiedPlayer viewer, List<TabLabels.Entry> all, Collection<ProxiedPlayer> online) {
        String viewerServer = serverOf(viewer);
        List<TabLabels.Entry> ordered = TabLabels.order(viewerServer, all);
        boolean useSu = plugin.useSuDisplay() && hasServerUtilities(viewer);
        if (plugin.debugTab()) {
            plugin.getLogger().info("[TabRoster] " + viewer.getName() + " useSu=" + useSu
                    + " suEnabled=" + plugin.useSuDisplay()
                    + " modList=" + (viewer.getModList() == null ? "null" : viewer.getModList().size()));
        }

        // 1. S38：只放真实名。新玩家首次出现时加；已在列表里的每轮重发一次以刷新延迟。
        //
        // 延迟必须每轮重发：协议 < 47 的 write 只写「名字 + 在线标记 + ping」三项，
        // 客户端 handlePlayerListItem 在 map 里查到同名条目时只更新 responseTime，
        // 不会重建条目 —— 所以重发同名包正好就是「更新延迟」，且不影响列表顺序。
        // 曾因只在首次发一次、且 ping 硬编码 0，表现为所有人后面永远显示 0ms。
        Map<String, String> prev = sentTo.get(viewer.getName());
        if (prev == null) {
            prev = new ConcurrentHashMap<String, String>();
            sentTo.put(viewer.getName(), prev);
        }
        Map<String, Integer> pings = new LinkedHashMap<String, Integer>();
        Map<String, UUID> ids = new LinkedHashMap<String, UUID>();
        for (ProxiedPlayer p : online) {
            pings.put(p.getName(), Integer.valueOf(p.getPing()));
            ids.put(p.getName(), p.getUniqueId());
        }
        for (TabLabels.Entry e : ordered) {
            Integer ping = pings.get(e.name);
            if (ping == null) continue;
            if (!prev.containsKey(e.name)) {
                UUID id = ids.get(e.name);
                if (id != null) sendAdd(viewer, id, e.name, ping.intValue());
            } else {
                sendLatency(viewer, e.name, ping.intValue());
            }
        }
        // 已离线的人从客户端列表里摘掉
        List<String> gone = new ArrayList<String>();
        for (String name : prev.keySet()) {
            boolean still = false;
            for (TabLabels.Entry e : all) {
                if (e.name.equals(name)) {
                    still = true;
                    break;
                }
            }
            if (!still) gone.add(name);
        }
        for (String name : gone) sendRemove(viewer, name);

        // 2. SU|TabUD：文案 + 顺序。没有 SU 的客户端只做到上一步。
        Map<String, String> now = new ConcurrentHashMap<String, String>();
        if (useSu) {
            JsonObject update = new JsonObject();
            JsonObject players = new JsonObject();
            for (TabLabels.Entry e : ordered) {
                boolean remote = !viewerServer.isEmpty() && !viewerServer.equals(e.server);
                String voltage = voltageOf(e.server, e.name);
                String label = TabLabels.label(e.team, e.teamColor, voltage, e.name, remote);
                now.put(e.name, label);
                if (!label.equals(prev.get(e.name))) {
                    JsonObject one = new JsonObject();
                    one.addProperty("displayName", label);
                    players.add(e.name, one);
                }
            }
            if (players.entrySet().size() > 0) {
                update.addProperty("action", "update");
                update.add("players", players);
                sendSu(viewer, update);
            }
            if (!gone.isEmpty()) {
                JsonObject remove = new JsonObject();
                remove.addProperty("action", "remove");
                JsonArray arr = new JsonArray();
                for (String name : gone) arr.add(new com.google.gson.JsonPrimitive(name));
                remove.add("players", arr);
                sendSu(viewer, remove);
            }
            JsonObject sort = new JsonObject();
            sort.addProperty("action", "sort");
            JsonArray order = new JsonArray();
            for (TabLabels.Entry e : ordered) order.add(new com.google.gson.JsonPrimitive(e.name));
            sort.add("order", order);
            sendSu(viewer, sort);
        }

        prev.clear();
        prev.putAll(now.isEmpty() ? labelOnly(viewerServer, ordered) : now);
    }

    /** 没有 SU 时也要记住「已经发过谁」，否则每轮都会重发 S38。 */
    private static Map<String, String> labelOnly(String viewerServer, List<TabLabels.Entry> ordered) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        for (TabLabels.Entry e : ordered) m.put(e.name, e.name);
        return m;
    }

    private void sendAdd(ProxiedPlayer viewer, UUID id, String name, int ping) {
        PlayerListItem.Item item = new PlayerListItem.Item();
        item.setUuid(id);
        item.setUsername(TabLabels.s38Name(name));
        item.setDisplayName(TabLabels.s38Name(name));
        item.setGamemode(0);
        item.setPing(ping);
        PlayerListItem packet = new PlayerListItem();
        packet.setAction(PlayerListItem.Action.ADD_PLAYER);
        packet.setItems(new PlayerListItem.Item[]{item});
        viewer.unsafe().sendPacket(packet);
    }

    /**
     * 刷新某个条目的延迟。
     *
     * <p>协议 < 47 的编码只写「名字 + 在线标记 + ping」，不看 {@code action}；
     * 客户端按名字查到已有条目后只更新 {@code responseTime}，不会重建条目，
     * 因此重发同名包就等于「只改延迟」，列表顺序与显示名都不受影响。
     */
    private void sendLatency(ProxiedPlayer viewer, String name, int ping) {
        PlayerListItem.Item item = new PlayerListItem.Item();
        item.setUsername(TabLabels.s38Name(name));
        item.setDisplayName(TabLabels.s38Name(name));
        item.setPing(ping);
        PlayerListItem packet = new PlayerListItem();
        packet.setAction(PlayerListItem.Action.UPDATE_LATENCY);
        packet.setItems(new PlayerListItem.Item[]{item});
        viewer.unsafe().sendPacket(packet);
    }

    private void sendRemove(ProxiedPlayer viewer, String name) {
        PlayerListItem.Item item = new PlayerListItem.Item();
        item.setUsername(TabLabels.s38Name(name));
        item.setDisplayName(TabLabels.s38Name(name));
        PlayerListItem packet = new PlayerListItem();
        packet.setAction(PlayerListItem.Action.REMOVE_PLAYER);
        packet.setItems(new PlayerListItem.Item[]{item});
        viewer.unsafe().sendPacket(packet);
    }

    private void sendSu(ProxiedPlayer viewer, JsonObject json) {
        try {
            viewer.sendData(SU_DISPLAY_CHANNEL, json.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "SU|TabUD 下发失败：" + viewer.getName(), t);
        }
    }

    /** 客户端是否装了 ServerUtilities：BC 在登录期记下了 FML 模组列表。 */
    private static boolean hasServerUtilities(ProxiedPlayer player) {
        try {
            Map<String, String> mods = player.getModList();
            if (mods == null || mods.isEmpty()) return false;
            for (String id : mods.keySet()) {
                if (SU_MODID.equalsIgnoreCase(id)) return true;
            }
        } catch (Throwable ignored) {
            // 取不到就当没装，走降级路径
        }
        return false;
    }

    private static int suCount(Collection<ProxiedPlayer> online) {
        int n = 0;
        for (ProxiedPlayer p : online) {
            if (hasServerUtilities(p)) n++;
        }
        return n;
    }

    /**
     * 取某个玩家在该子服的组名与队伍颜色。
     *
     * <p>子服上报的值格式是 {@code 组名 \t 颜色码 \t 电压}，这里只取前两段。
     */
    private String[] teamOf(String server, String playerName) {
        if (server == null || playerName == null) return new String[]{"", ""};
        Map<String, String> teams = teamsByServer.get(server);
        if (teams == null) return new String[]{"", ""};
        String v = teams.get(playerName);
        if (v == null) return new String[]{"", ""};
        String[] parts = v.split("\t", -1);
        String team = parts.length > 0 ? parts[0] : "";
        String color = parts.length > 1 ? parts[1] : "";
        return new String[]{team, color};
    }

    /**
     * 取某个玩家在该子服的电压标签（带颜色码）。
     *
     * <p>子服上报格式是 {@code 组名 \t 颜色码 \t 电压}，电压是第三段。
     */
    private String voltageOf(String server, String playerName) {
        if (server == null || playerName == null) return "";
        Map<String, String> teams = teamsByServer.get(server);
        if (teams == null) return "";
        String v = teams.get(playerName);
        if (v == null) return "";
        String[] parts = v.split("\t", -1);
        return parts.length > 2 ? parts[2] : "";
    }

    /** 去掉 {@code §x} 颜色码，用于把远端电压灰化。 */
    private static String stripColors(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u00a7' && i + 1 < s.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String serverOf(ProxiedPlayer p) {
        return p.getServer() != null && p.getServer().getInfo() != null
                ? p.getServer().getInfo().getName() : "";
    }
}
