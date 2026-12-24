package dev.dsmnh.horizon.bridge;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.PlayerDisconnectEvent;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.event.ServerConnectedEvent;
import net.md_5.bungee.api.event.ServerConnectEvent;
import net.md_5.bungee.api.event.ServerSwitchEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.config.Configuration;
import net.md_5.bungee.config.ConfigurationProvider;
import net.md_5.bungee.config.YamlConfiguration;
import net.md_5.bungee.event.EventHandler;
import net.md_5.bungee.event.EventPriority;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * HorizonBridge：代理侧通用命令桥与 TAB 样式下发。
 *
 * <p>后端 mod 通过 127.0.0.1 的 JSON TCP 把「以某个玩家身份执行一条代理命令」的请求发过来，
 * 本插件用捕获型 CommandSender 执行，把命令返回的聊天原样回给 App —— 不发到公屏。
 *
 * <p>同时注册 ServerUtilities 的 {@code SU|TabHF} 信道，玩家进入子服时自动通过 BC 代理下发
 * 定制的对称 GTNH 风格 TAB Header/Footer，客户端无需修改配置、无需重启即可实时生效。
 */
public final class HorizonBridge extends Plugin implements Listener {

    public static final String TAB_CHANNEL = "SU|TabHF";

    /**
     * 缺省文案，**刻意保持中性**：真正的内容由子服 ServerUtilities 的
     * {@code tab.headerText} / {@code tab.footerText} 上报（op {@code tab_source}），
     * 或由本插件的 {@code config.yml} 覆盖。仓库与 release 里不放具体服务器的群号/口号。
     */
    private static final String DEFAULT_TAB_HEADER = "&b&l{ONLINE} &7位冒险者在线";
    private static final String DEFAULT_TAB_FOOTER = "&7本服: &b{SERVER}";

    private static final Gson GSON = new Gson();
    private static final String DEFAULT_SECRET = "aemobile-bridge";
    private static final int DEFAULT_PORT = 44445;
    private static final int DEFAULT_CAPTURE_MS = 800;

    private final Map<String, String> maintenanceTokens = new HashMap<>();
    private String maintenanceReasonFormat = MaintenanceReasons.DEFAULT_FORMAT;
    private MaintenanceGate maintenance;
    private ServerBindings serverBindings;
    private final ChatGuard chatGuard = new ChatGuard(this);
    private final Map<String, long[]> rate = new ConcurrentHashMap<String, long[]>();
    private final Set<String> offlinePermissions = new HashSet<String>();
    private final Set<String> allowedCommands = new HashSet<String>();
    private final List<String> prefixes = new ArrayList<String>();
    private volatile boolean running;
    private ServerSocket serverSocket;
    private String bind = "127.0.0.1";
    private String secret = DEFAULT_SECRET;
    private int port = DEFAULT_PORT;
    private int defaultCaptureMs = DEFAULT_CAPTURE_MS;

    private boolean tabEnabled = true;
    /** TAB 玩家列表跨服汇总；{@code tabListGlobal} 关闭时为 null。 */
    private TabRoster tabRoster;
    /** 是否把全代理玩家汇总到 TAB 列表里（本机 HexaCord 未实现 tab_list，只能自己做）。 */
    private boolean tabListGlobal = true;
    /** TAB 汇总的诊断日志开关，默认关闭，避免每 5 秒刷一行。 */
    private boolean tabListDebug;
    /** 下游 S38 拦截开关，默认关闭（BungeeCord 自己就会取消后端 S38）。 */
    private boolean tabListFilter;
    /**
     * 是否用 ServerUtilities 的 {@code SU|TabUD} 通道下发 TAB 文案与排序。
     *
     * <p>关掉后只显示真实玩家名（没有队伍名、没有跨服灰白区分），但不会掉线 ——
     * 这是出问题时的回滚开关。
     */
    private boolean tabUseSuDisplay = true;
    /** 给 TabRoster 读的诊断开关。 */
    boolean debugTab() {
        return tabListDebug;
    }

    /** 给 TabRoster 读：是否启用 SU 显示名通道。 */
    boolean useSuDisplay() {
        return tabUseSuDisplay;
    }

    /** 玩家进出子服的跨服播报。 */
    private final PresenceRelay presence = new PresenceRelay(this);
    /** 是否把玩家进出同步到其它子服。 */
    private boolean relayPresence = true;
    /** 跨服帧走的子通道名，必须与子服 AEMobileChat 的 relay.channel 一致。 */
    private String relayChannel = "gtnchat";
    /** 子服名 → 中文显示名，用于跨服播报的前缀。 */
    private final Map<String, String> serverDisplays = new HashMap<String, String>();
    /** 代理自己生成的播报用什么前缀（玩家进出没有具体子服归属）。 */
    private String proxyDisplay = "跨服";

    boolean relayPresence() {
        return relayPresence;
    }

    String relayChannel() {
        return relayChannel;
    }

    String proxyDisplayName() {
        return proxyDisplay;
    }

    /** 子服名对应的中文名，没配置时退回子服名本身。 */
    String serverDisplayName(String serverName) {
        if (serverName == null) return "";
        String v = serverDisplays.get(serverName);
        return v == null || v.isEmpty() ? serverName : v;
    }
    /** 进服后按这些毫秒数逐次下发，跨过 Forge 的 FML 握手窗口（握手期间自定义负载会被丢掉）。 */
    private int[] tabDelaysMs = {2500, 5000, 8000, 12000, 18000, 26000};
    private String tabHeader = DEFAULT_TAB_HEADER;
    private String tabFooter = DEFAULT_TAB_FOOTER;
    /** {@code tab_set} 下发的临时覆盖，只在内存里，BC 重启即失效。 */
    private volatile String tabHeaderOverride;
    private volatile String tabFooterOverride;
    /** 是否优先用子服 ServerUtilities 上报的文案（op {@code tab_source}）。 */
    private boolean tabPreferServerConfig = true;
    /**
     * 子服上报的 SU 文案：key 是 BC 里的子服名（{@code /server} 用的那个），
     * {@code ""} 表示没有填 server-name 的后端，视为全局缺省。
     * value[0]=header，value[1]=footer，单独为 null 表示该侧没配。
     */
    private final Map<String, String[]> suTabByServer = new ConcurrentHashMap<String, String[]>();

    /** 插件名从 AEMobileBridge 改为 HorizonBridge 后，首次启动沿用旧数据目录中的配置、密钥与状态。 */
    private void migrateLegacyDataFolder() {
        File current = getDataFolder();
        File legacy = new File(current.getParentFile(), "AEMobileBridge");
        if (legacy.equals(current) || !legacy.isDirectory()) return;
        try {
            String[] present = current.list();
            if (current.isDirectory() && present != null && present.length > 0) {
                getLogger().warning("Both legacy plugins/AEMobileBridge and plugins/HorizonBridge exist; using HorizonBridge and leaving legacy untouched.");
                return;
            }
            if (current.isDirectory()) java.nio.file.Files.deleteIfExists(current.toPath());
            java.nio.file.Files.move(legacy.toPath(), current.toPath());
            getLogger().info("Migrated legacy plugin data folder AEMobileBridge -> HorizonBridge.");
        } catch (java.io.IOException e) {
            getLogger().warning("Cannot migrate legacy plugins/AEMobileBridge automatically: " + e);
        }
    }

    @Override
    public void onEnable() {
        migrateLegacyDataFolder();
        loadConfig();
        maintenance = new MaintenanceGate(getDataFolder().toPath().resolve("maintenance.properties"),
                maintenanceTokens, secret, name -> {
                    ServerInfo server = getProxy().getServerInfo(name);
                    return server == null ? null : server.getName();
                }, getLogger());
        if (tabEnabled) {
            getProxy().registerChannel(TAB_CHANNEL);
        }
        getProxy().registerChannel(MaintenanceReasons.CHANNEL);
        if (tabListGlobal) {
            tabRoster = new TabRoster(this);
            tabRoster.start();
        }
        serverBindings = new ServerBindings(getDataFolder().toPath().resolve("server-bindings.properties"),
                getProxy()::getServerInfo, maintenance::isBlocked, getLogger());
        getProxy().getPluginManager().registerCommand(this, serverBindings.bindCommand());
        getProxy().getPluginManager().registerCommand(this, serverBindings.unbindCommand());
        getProxy().getPluginManager().registerListener(this, this);
        startServer();
        getLogger().info("HorizonBridge listening on " + bind + ":" + port
                + " commands=" + allowedCommands + " prefixes=" + prefixes
                + " tabEnabled=" + tabEnabled + " chatGuard=" + chatGuard.isEnabled());
    }

    @Override
    public void onDisable() {
        running = false;
        if (tabEnabled) {
            try {
                getProxy().unregisterChannel(TAB_CHANNEL);
            } catch (Throwable ignored) {
            }
        }
        try {
            getProxy().unregisterChannel(MaintenanceReasons.CHANNEL);
        } catch (Throwable ignored) {
        }
        try {
            getProxy().getPluginManager().unregisterCommands(this);
            getProxy().getPluginManager().unregisterListener(this);
        } catch (Throwable ignored) {
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Exception ignored) {
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onServerConnect(ServerConnectEvent event) {
        serverBindings.onConnect(event);
        maintenance.onConnect(event);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onServerSwitch(ServerSwitchEvent event) {
        maintenance.onSwitch(event.getPlayer());
    }

    /** AEMobileChat 在停服踢出前经后端子服连接上报本次理由；只更新已经激活的维护提示。 */
    @EventHandler
    public void onMaintenanceReason(PluginMessageEvent event) {
        if (!MaintenanceReasons.CHANNEL.equals(event.getTag())) return;
        if (!(event.getSender() instanceof Server)) return;
        event.setCancelled(true);
        String server = ((Server) event.getSender()).getInfo().getName();
        String reason = MaintenanceReasons.decodeReason(event.getData());
        if (reason == null) {
            getLogger().warning("Ignored invalid maintenance reason payload from " + server);
            return;
        }
        String message = MaintenanceReasons.renderMessage(maintenanceReasonFormat, reason);
        if (message == null) {
            getLogger().warning("Maintenance reason format is empty, contains control characters, or exceeds "
                    + MaintenanceReasons.MAX_MESSAGE_CHARS + " characters; keeping previous message.");
            return;
        }
        if (!maintenance.updateReasonMessage(server, message)) {
            // 未处于维护是正常情况（例如管理员直接调用 gtchat:kickall）；不做持久化、不开启维护。
            if (getProxy().getLogger().isLoggable(java.util.logging.Level.FINE)) {
                getLogger().fine("Ignored maintenance reason update from " + server + ": server is not under maintenance or message is unchanged invalid");
            }
        }
    }

    /**
     * 玩家连上子服：这里才知道他进了哪台服，用于区分首次进网络与服间切换。
     *
     * <p>用 {@code ServerConnectedEvent} 而不是 {@code ServerSwitchEvent}：后者在
     * 切换流程中途触发，此时 {@code getServer()} 可能还是旧的。
     */
    @EventHandler
    public void onServerConnectedForPresence(final ServerConnectedEvent event) {
        presence.onConnected(event.getPlayer(), event.getServer() == null ? null : event.getServer().getInfo());
    }

    /** 玩家断开：清掉 TAB 记录，避免下次同名重进时沿用旧状态。 */
    @EventHandler
    public void onDisconnect(PlayerDisconnectEvent event) {
        serverBindings.onDisconnect(event.getPlayer());
        if (tabRoster != null) tabRoster.forget(event.getPlayer());
        presence.onQuit(event.getPlayer());
    }

    // ------------------------------------------------------------ tab listener

    /**
     * 玩家登录完成时安装聊天守卫。玩家到代理的管道在此后不再重建，
     * 在这里注入可以保证之后所有聊天都经过守卫。
     */
    @EventHandler
    public void onPostLogin(final PostLoginEvent event) {
        serverBindings.onLogin(event.getPlayer());
        chatGuard.inject(event.getPlayer());
        if (tabRoster != null) tabRoster.takeOver(event.getPlayer());
    }

    /**
     * 玩家连上子服后按 {@link #tabDelaysMs} 逐次下发。
     *
     * <p>多次下发的原因：{@code ServerConnectedEvent} 触发时客户端还在跑 Forge 的 FML 握手
     * （本机实测握手在 <em>进服后 1 秒左右</em>完成，整合包越重越慢），握手期间的自定义负载
     * 会被客户端网络层直接丢弃，模组收不到 {@code ClientCustomPacketEvent}。因此采用一个
     * 递增的延迟阶梯反复下发，实际送达的那一次生效；负载只有几百字节，重复下发没有副作用。
     */
    @EventHandler
    public void onServerConnected(final ServerConnectedEvent event) {
        // 切服只重建代理到子服的管道，玩家到代理的连接不变；此处补充调用用于覆盖
        // 管道被其他插件重建的情况，重复注入由幂等检查拦下。
        chatGuard.inject(event.getPlayer());
        if (tabRoster != null && !tabListGlobal) {
            final ProxiedPlayer p = event.getPlayer();
            // 略等一会儿再推：此时 FML 握手尚未结束，太早发会被客户端丢弃。
            getProxy().getScheduler().schedule(this, new Runnable() {
                @Override
                public void run() {
                    if (!p.isConnected()) return;
                    try {
                        tabRoster.refreshAll();
                    } catch (Throwable ignored) {
                    }
                }
            }, 3000L, TimeUnit.MILLISECONDS);
        }
        if (!tabEnabled) return;
        final ProxiedPlayer player = event.getPlayer();
        final String serverName = event.getServer() != null && event.getServer().getInfo() != null
                ? event.getServer().getInfo().getName() : "";
        for (int i = 0; i < tabDelaysMs.length; i++) {
            final int attempt = i + 1;
            final int delay = tabDelaysMs[i];
            getProxy().getScheduler().schedule(this, new Runnable() {
                @Override
                public void run() {
                    if (!player.isConnected()) return;
                    // 切服后不再向旧连接发送
                    String current = player.getServer() != null && player.getServer().getInfo() != null
                            ? player.getServer().getInfo().getName() : "";
                    if (!serverName.isEmpty() && !serverName.equals(current)) return;
                    sendTabHeaderFooter(player, current, attempt);
                }
            }, delay, TimeUnit.MILLISECONDS);
        }
    }

    public void sendTabHeaderFooter(ProxiedPlayer player, String serverName) {
        sendTabHeaderFooter(player, serverName, 0);
    }

    private void sendTabHeaderFooter(ProxiedPlayer player, String serverName, int attempt) {
        try {
            // 优先级：tab_set 运行时覆盖 > 子服 SU 上报 > config.yml > 内置缺省
            String[] su = tabPreferServerConfig ? pickServerTab(serverName) : null;
            String rawHeader = tabHeaderOverride != null ? tabHeaderOverride
                    : (su != null && su[0] != null ? su[0] : tabHeader);
            String rawFooter = tabFooterOverride != null ? tabFooterOverride
                    : (su != null && su[1] != null ? su[1] : tabFooter);
            JsonObject json = new JsonObject();
            String h = expand(rawHeader, player, serverName);
            String f = expand(rawFooter, player, serverName);
            if (h.isEmpty() && f.isEmpty()) {
                // 两边都空时整包不发：客户端收到 {} 会把 hasServerData 置真、页眉页脚被清空
                getLogger().warning("tab header/footer is empty, skipped for " + player.getName());
                return;
            }
            // 两侧都写进 JSON（空串也算明确表达）：只写一边时客户端会把另一边解析成 null 并清空
            json.addProperty("header", h);
            json.addProperty("footer", f);
            byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
            player.sendData(TAB_CHANNEL, bytes);
            getLogger().log(java.util.logging.Level.FINE, "SU|TabHF -> " + player.getName()
                    + " (attempt " + attempt + ", " + bytes.length + "B)");
        } catch (Throwable t) {
            getLogger().warning("Failed to send " + TAB_CHANNEL + " to " + player.getName() + ": " + t);
        }
    }

    /**
     * 取该子服上报的 SU 文案：先按子服名精确匹配，再退到 {@code ""}（没填 server-name 的后端）。
     *
     * @return null 表示没有任何上报
     */
    private String[] pickServerTab(String serverName) {
        String[] exact = suTabByServer.get(serverName == null ? "" : serverName);
        if (exact != null) return exact;
        return suTabByServer.get("");
    }

    /**
     * 按端口反查 BC 子服名。用于 {@code tab_source}：后端只需要报告自己监听哪个端口，
     * 代理在 {@code servers:} 里找到同端口的条目就知道是谁，不必在每台后端手填子服名。
     *
     * @return 子服名；找不到返回空串（调用方会退回通配 key）
     */
    private String serverNameOfPort(int port) {
        try {
            for (ServerInfo info : getProxy().getServers().values()) {
                // getAddress() 在旧版 BC（本机 HexaCord v148）和新版里都在，新版只是标了 @Deprecated
                InetSocketAddress address = info.getAddress();
                if (address != null && address.getPort() == port) {
                    return info.getName();
                }
            }
        } catch (Throwable t) {
            getLogger().warning("tab_source: 按端口 " + port + " 反查子服名失败：" + t);
        }
        return "";
    }

    private static String expand(String text, ProxiedPlayer player, String serverName) {
        if (text == null) return "";
        return text
                .replace("{PLAYER}", player.getName())
                .replace("{SERVER}", serverName == null ? "" : serverName)
                .replace("{ONLINE}", String.valueOf(ProxyServer.getInstance().getOnlineCount()));
    }

    // ------------------------------------------------------------ config

    private void loadConfig() {
        try {
            File folder = getDataFolder();
            if (!folder.isDirectory() && !folder.mkdirs()) {
                getLogger().warning("cannot create " + folder);
            }
            File file = new File(folder, "config.yml");
            ConfigurationProvider provider = ConfigurationProvider.getProvider(YamlConfiguration.class);
            if (!file.isFile()) {
                Configuration defaults = new Configuration();
                defaults.set("bind", "127.0.0.1");
                defaults.set("port", DEFAULT_PORT);
                defaults.set("secret", DEFAULT_SECRET);
                defaults.set("capture-ms", DEFAULT_CAPTURE_MS);
                defaults.set("allow-commands", Arrays.asList("music"));
                defaults.set("prefixes", Arrays.asList("[肥猫电台]", "[AllMusic3]"));
                defaults.set("offline-permissions", Arrays.asList(
                        "allmusic.play", "allmusic.search", "allmusic.vote",
                        "allmusic.list", "allmusic.cancel", "allmusic.mute", "allmusic.push"));
                defaults.set("tab.enabled", true);
                defaults.set("tab.delays-ms", Arrays.asList(2500, 5000, 8000, 12000, 18000, 26000));
                defaults.set("tab.prefer-server-config", true);
                defaults.set("tab.header", DEFAULT_TAB_HEADER);
                defaults.set("tab.footer", DEFAULT_TAB_FOOTER);
                defaults.set("tab.global-list", true);
                defaults.set("tab.use-su-display", true);
                defaults.set("relay.presence", true);
                defaults.set("relay.channel", "gtnchat");
                defaults.set("relay.proxy-display", "跨服");
                // 子服名到中文名的映射，跨服播报的前缀取这里
                defaults.set("relay.server-display.tks", "天空树");
                defaults.set("relay.server-display.sjd", "世界岛");
                defaults.set("maintenance.reason-format", MaintenanceReasons.DEFAULT_FORMAT);
                ChatGuard.writeDefaults(defaults);
                provider.save(defaults, file);
            }
            Configuration c = provider.load(file);
            bind = c.getString("bind", "127.0.0.1");
            port = c.getInt("port", DEFAULT_PORT);
            secret = c.getString("secret", DEFAULT_SECRET);
            defaultCaptureMs = c.getInt("capture-ms", DEFAULT_CAPTURE_MS);
            allowedCommands.clear();
            for (String s : c.getStringList("allow-commands")) {
                if (s != null && !s.trim().isEmpty()) allowedCommands.add(s.trim().toLowerCase(Locale.ROOT));
            }
            if (allowedCommands.isEmpty()) allowedCommands.add("music");
            prefixes.clear();
            prefixes.addAll(c.getStringList("prefixes"));
            offlinePermissions.clear();
            offlinePermissions.addAll(c.getStringList("offline-permissions"));

            tabEnabled = c.getBoolean("tab.enabled", true);
            // 本机 HexaCord 没实现 tab_list：只解析配置、不实例化 Global/GlobalPing，
            // tabListHandler 恒为 ServerUnique，TAB 只显示当前子服的人。
            // 因此默认由本插件汇总全代理玩家，见 TabRoster。
            tabListGlobal = c.getBoolean("tab.global-list", true);
            tabListDebug = c.getBoolean("tab.debug", false);
            tabListFilter = c.getBoolean("tab.filter-backend", false);
            tabUseSuDisplay = c.getBoolean("tab.use-su-display", true);

            relayPresence = c.getBoolean("relay.presence", true);
            relayChannel = c.getString("relay.channel", "gtnchat");
            proxyDisplay = c.getString("relay.proxy-display", "跨服");
            serverDisplays.clear();
            Configuration displays = c.getSection("relay.server-display");
            for (String key : displays.getKeys()) {
                Object v = displays.get(key);
                if (v instanceof String && !((String) v).isEmpty()) {
                    serverDisplays.put(key, (String) v);
                }
            }
            tabDelaysMs = parseDelays(c.get("tab.delays-ms"));
            // 旧配置键 tab.delay-ms 保持兼容：只有一个值时视为唯一一次下发
            if (c.get("tab.delays-ms") == null && c.get("tab.delay-ms") != null) {
                tabDelaysMs = new int[]{Math.max(0, c.getInt("tab.delay-ms", 2500))};
            }
            tabPreferServerConfig = c.getBoolean("tab.prefer-server-config", true);
            tabHeader = c.getString("tab.header", DEFAULT_TAB_HEADER);
            tabFooter = c.getString("tab.footer", DEFAULT_TAB_FOOTER);
            chatGuard.configure(c);
            maintenanceReasonFormat = c.getString("maintenance.reason-format", MaintenanceReasons.DEFAULT_FORMAT);
            if (maintenanceReasonFormat == null || maintenanceReasonFormat.trim().isEmpty()) {
                maintenanceReasonFormat = MaintenanceReasons.DEFAULT_FORMAT;
            }
            Configuration tokens = c.getSection("maintenance.tokens");
            for (String name : tokens.getKeys()) {
                Object value = tokens.get(name);
                maintenanceTokens.put(name, value instanceof String ? (String) value : null);
            }
        } catch (Throwable t) {
            getLogger().warning("config load failed, using defaults: " + t);
            allowedCommands.add("music");
        }
    }

    private static int[] parseDelays(Object raw) {
        java.util.List<Integer> out = new ArrayList<Integer>();
        if (raw instanceof Iterable) {
            for (Object o : (Iterable<?>) raw) {
                if (o instanceof Number) out.add(Math.max(0, ((Number) o).intValue()));
                else if (o != null) {
                    try {
                        out.add(Math.max(0, Integer.parseInt(o.toString().trim())));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        if (out.isEmpty()) return new int[]{2500, 5000, 8000, 12000, 18000, 26000};
        int[] arr = new int[out.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = out.get(i);
        Arrays.sort(arr);
        return arr;
    }

    // ------------------------------------------------------------ server

    private void startServer() {
        running = true;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "HorizonBridge-accept");
        thread.setDaemon(true);
        thread.start();
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(bind, port));
        } catch (Throwable t) {
            getLogger().severe("cannot bind " + bind + ":" + port + " — " + t);
            return;
        }
        while (running) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (Throwable t) {
                if (running) getLogger().warning("accept failed: " + t);
                break;
            }
            Thread worker = new Thread(new ClientHandler(socket), "HorizonBridge-client");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private final class ClientHandler implements Runnable {
        private final Socket socket;

        ClientHandler(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                socket.setSoTimeout(12000);
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                PrintWriter writer = new PrintWriter(
                        new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
                String line = reader.readLine();
                if (line == null) return;
                JsonObject response = handle(line, socket.getInetAddress().isLoopbackAddress());
                writer.println(GSON.toJson(response));
            } catch (Throwable t) {
                getLogger().warning("request failed: " + t);
            } finally {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------ handle

    private JsonObject handle(String line, boolean loopback) {
        try {
            JsonObject req = new JsonParser().parse(line).getAsJsonObject();
            String op = str(req, "op").trim().toLowerCase(Locale.ROOT);

            if ("maintenance_set".equals(op) || "maintenance_status".equals(op)) {
                return maintenance.handle(op, req, loopback);
            }

            String givenSecret = str(req, "secret");
            if (secret != null && !secret.isEmpty() && !secret.equals(givenSecret)) {
                return error("BAD_SECRET");
            }

            if ("tab_sync".equals(op)) {
                int count = 0;
                for (ProxiedPlayer p : getProxy().getPlayers()) {
                    String sName = p.getServer() != null && p.getServer().getInfo() != null
                            ? p.getServer().getInfo().getName() : "";
                    sendTabHeaderFooter(p, sName, 0);
                    count++;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("synced", count);
                return out;
            }

            if ("tab_source".equals(op)) {
                // 后端 mod（AEMobile）读 ServerUtilities 的 tab.headerText/footerText 后上报，
                // 代理按子服缓存；这样文案的唯一来源就是服务端的 SU 配置，插件内不再硬编码。
                String server = str(req, "server").trim();
                // 后端不用手填子服名：它上报自己的 server-port，这里按端口反查 BC 里的名字。
                // 手填（或端口对不上）时才用上报值，仍然为空就落到通配 key，对所有子服生效。
                int sourcePort = req.has("port") ? req.get("port").getAsInt() : 0;
                if (server.isEmpty() && sourcePort > 0) {
                    String resolved = serverNameOfPort(sourcePort);
                    if (!resolved.isEmpty()) {
                        server = resolved;
                        getLogger().info("tab_source: port " + sourcePort + " -> backend '" + resolved + "'");
                    }
                }
                boolean hasH = req.has("header");
                boolean hasF = req.has("footer");
                String h = hasH ? str(req, "header") : null;
                String f = hasF ? str(req, "footer") : null;
                if (!hasH && !hasF) {
                    suTabByServer.remove(server);
                } else {
                    // 空串等价于「这一侧没配」，回退到 config.yml，而不是把客户端清空
                    suTabByServer.put(server, new String[]{
                            h == null || h.isEmpty() ? null : h,
                            f == null || f.isEmpty() ? null : f});
                    if (tabListDebug) {
                        getLogger().info("[tab_source] 缓存 '" + server + "' header="
                                + (h == null ? -1 : h.length()) + " footer=" + (f == null ? -1 : f.length()));
                    }
                }
                int count = 0;
                for (ProxiedPlayer p : getProxy().getPlayers()) {
                    String sName = p.getServer() != null && p.getServer().getInfo() != null
                            ? p.getServer().getInfo().getName() : "";
                    if (!server.isEmpty() && !server.equals(sName)) continue;
                    sendTabHeaderFooter(p, sName, 0);
                    count++;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("server", server);
                out.addProperty("synced", count);
                out.addProperty("header", h == null ? "" : h);
                out.addProperty("footer", f == null ? "" : f);
                return out;
            }

            if ("tab_teams".equals(op)) {
                // 子服上报「玩家名 → 组名\t颜色码」。队伍数据在子服的 ServerUtilities 里，
                // 代理是独立进程读不到，只能这样带过来。
                String server = str(req, "server").trim();
                int sourcePort = req.has("port") ? req.get("port").getAsInt() : 0;
                if (server.isEmpty() && sourcePort > 0) {
                    server = serverNameOfPort(sourcePort);
                }
                if (server.isEmpty()) {
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", false);
                    out.addProperty("error", "无法确定子服名");
                    return out;
                }
                Map<String, String> teams = new java.util.LinkedHashMap<String, String>();
                if (req.has("teams") && req.get("teams").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : req.getAsJsonObject("teams").entrySet()) {
                        String name = e.getKey();
                        String team = e.getValue() == null || e.getValue().isJsonNull()
                                ? "" : e.getValue().getAsString();
                        if (team != null && !team.isEmpty()) teams.put(name, team);
                    }
                }
                if (tabRoster != null) tabRoster.putTeams(server, teams);
                if (tabListDebug) {
                    getLogger().info("[tab_teams] '" + server + "' 收到 " + teams.size() + " 条: " + teams);
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("server", server);
                out.addProperty("count", teams.size());
                return out;
            }

            if ("tab_status".equals(op)) {
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("enabled", tabEnabled);
                JsonArray d = new JsonArray();
                for (int v : tabDelaysMs) d.add(new JsonPrimitive(v));
                out.add("delays", d);
                out.addProperty("preferServerConfig", tabPreferServerConfig);
                String[] def = tabPreferServerConfig ? pickServerTab("") : null;
                out.addProperty("header", tabHeaderOverride != null ? tabHeaderOverride
                        : (def != null && def[0] != null ? def[0] : tabHeader));
                out.addProperty("footer", tabFooterOverride != null ? tabFooterOverride
                        : (def != null && def[1] != null ? def[1] : tabFooter));
                out.addProperty("hasOverride", tabHeaderOverride != null || tabFooterOverride != null);
                JsonObject sources = new JsonObject();
                for (Map.Entry<String, String[]> e : suTabByServer.entrySet()) {
                    JsonObject one = new JsonObject();
                    one.addProperty("header", e.getValue()[0] == null ? "" : e.getValue()[0]);
                    one.addProperty("footer", e.getValue()[1] == null ? "" : e.getValue()[1]);
                    sources.add(e.getKey().isEmpty() ? "(default)" : e.getKey(), one);
                }
                out.add("serverSources", sources);
                return out;
            }

            if ("tab_set".equals(op)) {
                // 内存覆盖，用于在不重启 BC 的前提下验证文案；传空串表示清除覆盖
                if (req.has("header")) {
                    String h = str(req, "header");
                    tabHeaderOverride = h.isEmpty() ? null : h;
                }
                if (req.has("footer")) {
                    String f = str(req, "footer");
                    tabFooterOverride = f.isEmpty() ? null : f;
                }
                int count = 0;
                for (ProxiedPlayer p : getProxy().getPlayers()) {
                    String sName = p.getServer() != null && p.getServer().getInfo() != null
                            ? p.getServer().getInfo().getName() : "";
                    sendTabHeaderFooter(p, sName, 0);
                    count++;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("synced", count);
                out.addProperty("hasOverride", tabHeaderOverride != null || tabFooterOverride != null);
                return out;
            }

            if ("tab_probe".equals(op)) {
                // 故意发一段坏 JSON：客户端 ServerUtilities 解析失败会输出
                // "Failed to parse SU|TabHF packet" 警告 —— 客户端日志里出现这条，
                // 即说明信道连通，问题在文案或渲染而非投递。
                byte[] bad = ("{\"probe\":\"aemobile\"," + System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8);
                int count = 0;
                for (ProxiedPlayer p : getProxy().getPlayers()) {
                    p.sendData(TAB_CHANNEL, bad);
                    count++;
                }
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("probed", count);
                out.addProperty("payload", new String(bad, StandardCharsets.UTF_8));
                return out;
            }

            if ("chat_guard".equals(op)) {
                // 查询与运行时开关：只影响新注入的守卫与长度判断，已在管道中的守卫读同一份配置
                boolean change = req.has("enabled");
                Boolean value = change ? Boolean.valueOf(req.get("enabled").getAsBoolean()) : null;
                return chatGuard.status(change, value);
            }

            if (!op.isEmpty() && !"exec".equals(op)) return error("UNKNOWN_OP");

            String playerName = str(req, "player").trim();
            if (!playerName.matches("[A-Za-z0-9_]{1,16}")) return error("BAD_PLAYER");

            String limited = rateCheck(playerName);
            if (limited != null) return error(limited);

            String command = str(req, "command").trim();
            if (command.startsWith("/")) command = command.substring(1);
            if (command.isEmpty() || command.length() > 512
                    || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) {
                return error("BAD_COMMAND");
            }
            String root = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            if (!allowedCommands.contains(root)) return error("COMMAND_NOT_ALLOWED:" + root);

            int captureMs = req.has("captureMs") ? req.get("captureMs").getAsInt() : defaultCaptureMs;
            captureMs = Math.max(100, Math.min(10000, captureMs));

            ProxiedPlayer online = ProxyServer.getInstance().getPlayer(playerName);
            CaptureSender sender = new CaptureSender(online, playerName, offlinePermissions);
            boolean found = ProxyServer.getInstance().getPluginManager()
                    .dispatchCommand(sender, command);

            try {
                Thread.sleep(captureMs);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }

            JsonObject out = new JsonObject();
            out.addProperty("ok", found);
            out.addProperty("found", found);
            out.addProperty("online", online != null);
            if (!found) out.addProperty("error", "UNKNOWN_COMMAND");
            JsonArray arr = new JsonArray();
            for (String l : cleanLines(sender.lines())) arr.add(new JsonPrimitive(l));
            out.add("lines", arr);
            return out;
        } catch (Throwable t) {
            return error("EXCEPTION:" + t);
        }
    }

    private static JsonObject error(String message) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("found", false);
        out.addProperty("online", false);
        out.addProperty("error", message);
        out.add("lines", new JsonArray());
        return out;
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }

    private List<String> cleanLines(List<String> raw) {
        List<String> out = new ArrayList<String>();
        for (String l : raw) {
            if (l == null) continue;
            String s = l.replaceAll("§[0-9a-fk-orA-FK-OR]", "");
            for (String p : prefixes) {
                if (p != null && !p.isEmpty() && s.startsWith(p)) {
                    s = s.substring(p.length());
                    break;
                }
            }
            s = s.trim();
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /** 单玩家 1 秒一条、每分钟 30 条 */
    private String rateCheck(String player) {
        long now = System.currentTimeMillis();
        long[] st = rate.get(player);
        if (st == null) {
            st = new long[]{0L, 0L, now};
            rate.put(player, st);
        }
        synchronized (st) {
            if (now - st[2] >= 60000L) {
                st[2] = now;
                st[1] = 0L;
            }
            if (st[1] >= 30) return "RATE_LIMITED";
            if (now - st[0] < 1000L) return "RATE_LIMITED";
            st[0] = now;
            st[1]++;
        }
        return null;
    }
}
