package dev.youtiao.aemobile.bridge;

import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.protocol.packet.PlayerListItem;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;

/**
 * 跨服 TAB 玩家列表。
 *
 * <p><b>要解决的三个问题</b>：本机 HexaCord 分支没有实现 {@code tab_list} 配置
 * （{@code tabListHandler} 恒为 {@code ServerUnique}，TAB 只显示当前子服的人）；
 * 跨服玩家要有区分色；名字前要带 ServerUtilities 的队伍组名。
 *
 * <p><b>1.7.10 的协议约束（反编译确认，决定了整个实现方式）</b>：
 * {@code PlayerListItem.write} 在协议 &lt; 47 的分支里只取 {@code items[0]} 的
 * {@code displayName} 写进包（走 {@code Item.access$000 → displayName}），
 * {@code username} 根本不参与编码。客户端
 * {@code NetHandlerPlayClient.handlePlayerListItem} 拿这同一个字符串作
 * {@code playerInfoMap} 的键，然后原样当 TAB 里显示的文字。
 *
 * <p>因此「条目键」和「显示文本」在 1.7.10 上是同一个值，无法分离。直接把内容写进去：
 * <ul>
 *   <li>内容一变，键就变 —— 旧键的条目不会自动消失，会一直叠加；
 *       实测 TAB 条目从 2 条涨到 4 条；</li>
 *   <li>BungeeCord 自己（{@code Global.onPingChange}、{@code ServerUnique.onUpdate}）
 *       还用裸名字发包，键与我们的对不上，也会各自新建一条。</li>
 * </ul>
 *
 * <p>所以这里的做法是：<b>每轮先按「上一轮发给这个观察者的原文」删除，再按新文本添加</b>。
 * 记录按观察者分开存 —— 本服与跨服玩家的着色不同，各人看到的文本并不一样。
 */
final class TabRoster {

    /** 刷新间隔。 */
    private static final long REFRESH_MS = 3000L;

    /** 本服玩家用原色，跨服玩家用灰色。 */
    private static final String COLOR_SELF = "\u00a7f";
    private static final String COLOR_REMOTE = "\u00a77";

    private final AEMobileBridge plugin;

    /** 玩家 UUID → 条目 UUID，保持稳定（同一玩家每轮同一个 UUID）。 */
    private final ConcurrentMap<UUID, UUID> entryIds = new ConcurrentHashMap<UUID, UUID>();

    /**
     * 观察者名 → （条目 UUID → 上一轮发给他的显示文本）。
     *
     * <p>要按观察者分开记，是因为本服玩家不染色、跨服玩家染灰，
     * 同一个人在不同观察者眼里的文本不同，删除时必须用各自那一份。
     */
    private final ConcurrentMap<String, Map<UUID, String>> shownTo =
            new ConcurrentHashMap<String, Map<UUID, String>>();

    /** 各子服上报的「玩家名 → 组名」；队伍数据在子服 scoreboard 里，代理读不到。 */
    private final ConcurrentMap<String, Map<String, String>> teamsByServer =
            new ConcurrentHashMap<String, Map<String, String>>();

    TabRoster(AEMobileBridge plugin) {
        this.plugin = plugin;
    }

    /**
     * 把玩家的 {@code tabListHandler} 换成不写列表的占位实现。
     *
     * <p>必须这么做：默认的 {@code ServerUnique.onUpdate()} 会自己 {@code sendPacket}
     * 一份「裸名字」条目给客户端（{@code DownstreamBridge} 随后才用 {@code CancelSendSignal}
     * 取消原始转发）。那些条目的键是纯玩家名，我们并不知道它们发过什么，因此永远删不掉，
     * 表现为 TAB 里一直挂着一条没有颜色、没有组名的残影。
     *
     * <p>换成 {@link SilentTabList} 后，后端列表不再流到客户端，列表完全由本类负责。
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

    /** 在 {@code UserConnection} 里找 {@code TabList} 类型的字段，按类型匹配避免字段改名失效。 */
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
        }, REFRESH_MS, REFRESH_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** 记录某个子服上报的组名表。 */
    void putTeams(String server, Map<String, String> teams) {
        if (server == null) return;
        if (teams == null) {
            teamsByServer.remove(server);
        } else {
            teamsByServer.put(server, teams);
        }
    }

    /** 重新汇总并向所有在线玩家推送列表。 */
    void refreshAll() {
        Collection<ProxiedPlayer> online = ProxyServer.getInstance().getPlayers();
        if (online.isEmpty()) return;

        for (ProxiedPlayer target : online) {
            if (!entryIds.containsKey(target.getUniqueId())) {
                entryIds.put(target.getUniqueId(), UUID.randomUUID());
            }
        }

        // 已下线的玩家：清掉它的记录，避免键盘残留
        for (UUID id : entryIds.keySet()) {
            boolean online2 = false;
            for (ProxiedPlayer t : online) {
                if (t.getUniqueId().equals(id)) {
                    online2 = true;
                    break;
                }
            }
            if (!online2) entryIds.remove(id);
        }

        for (ProxiedPlayer viewer : online) {
            String viewerServer = serverOf(viewer);
            Map<UUID, String> prev = shownTo.get(viewer.getName());
            if (prev == null) {
                prev = new ConcurrentHashMap<UUID, String>();
                shownTo.put(viewer.getName(), prev);
            }
            try {
                // 先删上一轮发过的（按各自的原文），再发新的
                for (Map.Entry<UUID, String> e : prev.entrySet()) {
                    sendRemove(viewer, e.getKey(), e.getValue());
                }

                // 排序：本服玩家在前、跨服在后（与原 BungeeTabListPlus 的
                // "server viewer-first" 一致），同组内按名字排，保证位置稳定不乱跳。
                List<ProxiedPlayer> ordered = new ArrayList<ProxiedPlayer>(online);
                java.util.Collections.sort(ordered, new java.util.Comparator<ProxiedPlayer>() {

                    @Override
                    public int compare(ProxiedPlayer a, ProxiedPlayer b) {
                        boolean ra = !viewerServer.equals(serverOf(a));
                        boolean rb = !viewerServer.equals(serverOf(b));
                        if (ra != rb) return ra ? 1 : -1;
                        return a.getName().compareToIgnoreCase(b.getName());
                    }
                });

                List<PlayerListItem.Item> items = new ArrayList<PlayerListItem.Item>(online.size());
                for (ProxiedPlayer target : ordered) {
                    UUID entryId = entryIds.get(target.getUniqueId());
                    if (entryId == null) continue;
                    String label = label(viewerServer, target);
                    PlayerListItem.Item item = new PlayerListItem.Item();
                    item.setUuid(entryId);
                    item.setGamemode(0);
                    item.setPing(target.getPing());
                    // username 在 1.7.10 不进包，但仍设成同一个值，便于工具与日志辨认
                    item.setUsername(label);
                    item.setDisplayName(label);
                    items.add(item);
                }
                if (!items.isEmpty()) {
                    // 1.7.10 的 write 只取 items[0]（`aload_0; iconst_0; aaload`），
                    // 一个包带多个条目时后面的会被静默丢弃 —— 实测「发出 2 条、客户端只见 1 条」。
                    // 所以每个条目单独一个包。
                    for (PlayerListItem.Item one : items) {
                        PlayerListItem add = new PlayerListItem();
                        add.setAction(PlayerListItem.Action.ADD_PLAYER);
                        add.setItems(new PlayerListItem.Item[]{one});
                        viewer.unsafe().sendPacket(add);
                    }
                }

                // 记下这一轮实际发给他的文本
                prev.clear();
                for (ProxiedPlayer target : online) {
                    UUID entryId = entryIds.get(target.getUniqueId());
                    if (entryId != null) prev.put(entryId, label(viewerServer, target));
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.FINE, "TAB 下发失败：" + viewer.getName(), t);
            }
        }

        if (plugin.debugTab()) {
            StringBuilder sb = new StringBuilder("[TabRoster] 已向 " + online.size() + " 名玩家推送；");
            for (ProxiedPlayer viewer : online) {
                sb.append(' ').append(viewer.getName()).append('(').append(serverOf(viewer)).append(")=");
                Map<UUID, String> m = shownTo.get(viewer.getName());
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

    private void sendRemove(ProxiedPlayer viewer, UUID entryId, String text) {
        PlayerListItem.Item item = new PlayerListItem.Item();
        item.setUuid(entryId);
        item.setUsername(text);
        item.setDisplayName(text);
        PlayerListItem packet = new PlayerListItem();
        packet.setAction(PlayerListItem.Action.REMOVE_PLAYER);
        packet.setItems(new PlayerListItem.Item[]{item});
        viewer.unsafe().sendPacket(packet);
    }

    /**
     * 组装一个条目的显示名：{@code [组名] 玩家名}。
     *
     * <p>组名用所属队伍的颜色渲染（与服务端聊天里一致），玩家名按所在子服着色 ——
     * 本服原色、跨服灰色。组名颜色取自子服上报的 {@code TeamInfo.color}，
     * 拿不到时退回「本服/跨服」那套颜色。
     */
    private String label(String viewerServer, ProxiedPlayer target) {
        String targetServer = serverOf(target);
        boolean remote = !viewerServer.isEmpty() && !viewerServer.equals(targetServer);
        StringBuilder sb = new StringBuilder();

        String[] team = teamOf(targetServer, target.getName());
        if (team != null && !team[0].isEmpty()) {
            // 组名颜色优先；队伍没有颜色时跟随本服/跨服配色
            String teamColor = team[1];
            sb.append(teamColor.isEmpty()
                    ? (remote ? COLOR_REMOTE : COLOR_SELF)
                    : "\u00a7" + teamColor);
            sb.append('[').append(toSection(team[0])).append("] ");
        }

        sb.append(remote ? COLOR_REMOTE : COLOR_SELF);
        sb.append(target.getName());
        return sb.toString();
    }

    /** @return {组名, 颜色码字符}；没有则 null */
    private String[] teamOf(String server, String playerName) {
        if (server == null || playerName == null) return null;
        Map<String, String> teams = teamsByServer.get(server);
        if (teams == null) return null;
        String v = teams.get(playerName);
        if (v == null) return null;
        int tab = v.indexOf('\t');
        if (tab < 0) return new String[]{v, ""};
        return new String[]{v.substring(0, tab), v.substring(tab + 1)};
    }

    /** {@code &a} → {@code §a}；已经是 {@code §} 的原样保留。 */
    private static String toSection(String s) {
        if (s == null) return "";
        return s.replace('&', '\u00a7');
    }

    private static String serverOf(ProxiedPlayer p) {
        return p.getServer() != null && p.getServer().getInfo() != null
                ? p.getServer().getInfo().getName() : "";
    }
}
