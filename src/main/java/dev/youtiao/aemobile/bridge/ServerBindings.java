package dev.youtiao.aemobile.bridge;

import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.PendingConnection;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.event.ServerConnectEvent;
import net.md_5.bungee.api.plugin.Command;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

final class ServerBindings {
    private static final String STORAGE_ERROR = "暂时无法保存子服绑定，请联系管理员。";

    private final Path file;
    private final Function<String, ServerInfo> resolveServer;
    private final Predicate<String> isUnderMaintenance;
    private final Logger logger;
    // HexaCord v148 没有连接原因字段。按连接对象记录，避免同一 UUID 的旧连接影响重连。
    private final Set<ProxiedPlayer> initialConnections = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<ProxiedPlayer, Boolean>()));
    private final boolean storageAvailable;
    private volatile Map<UUID, String> bindings;

    ServerBindings(Path file, Function<String, ServerInfo> resolveServer,
                   Predicate<String> isUnderMaintenance, Logger logger) {
        this.file = file;
        this.resolveServer = resolveServer;
        this.isUnderMaintenance = isUnderMaintenance;
        this.logger = logger;
        Map<UUID, String> loaded;
        boolean available;
        try {
            loaded = readBindings();
            available = true;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            logger.log(Level.WARNING, "Cannot load server bindings; using the proxy's original routing", e);
            loaded = Collections.emptyMap();
            available = false;
        }
        bindings = loaded;
        storageAvailable = available;
    }

    void onLogin(ProxiedPlayer player) {
        if (bindings.containsKey(player.getUniqueId())) initialConnections.add(player);
    }

    void onDisconnect(ProxiedPlayer player) {
        initialConnections.remove(player);
    }

    void onConnect(ServerConnectEvent event) {
        ProxiedPlayer player = event.getPlayer();
        // 首次尝试即消费标记，让代理在连接失败时继续使用自己的回退流程。
        if (!initialConnections.remove(player) || event.isCancelled() || event.getTarget() == null
                || player.getServer() != null) return;
        String name = bindings.get(player.getUniqueId());
        if (name == null || hasForcedHost(player.getPendingConnection())) return;
        ServerInfo target = resolveServer.apply(name);
        if (target != null && target.canAccess(player) && !isUnderMaintenance.test(target.getName())) {
            event.setTarget(target);
        }
    }

    private boolean hasForcedHost(PendingConnection connection) {
        InetSocketAddress host = connection.getVirtualHost();
        if (host == null) return false;
        String forced = connection.getListener().getForcedHosts().get(host.getHostString());
        return forced != null && resolveServer.apply(forced) != null;
    }

    Command bindCommand() {
        return new BindingCommand("bind", true);
    }

    Command unbindCommand() {
        return new BindingCommand("unbind", false);
    }

    private final class BindingCommand extends Command {
        private final boolean bind;

        BindingCommand(String name, boolean bind) {
            super(name);
            this.bind = bind;
        }

        @Override
        public void execute(CommandSender sender, String[] args) {
            if (!(sender instanceof ProxiedPlayer)) {
                reply(sender, "请在游戏内使用此命令。");
                return;
            }
            ProxiedPlayer player = (ProxiedPlayer) sender;
            if (args.length != (bind ? 1 : 0)) {
                reply(player, bind ? "用法：/bind <子服名称>" : "用法：/unbind");
                return;
            }
            if (!storageAvailable) {
                reply(player, STORAGE_ERROR);
                return;
            }
            String name = null;
            if (bind) {
                ServerInfo target = resolveServer.apply(args[0]);
                if (target == null) {
                    reply(player, "未找到该子服，请检查 BC 中的子服名称。");
                    return;
                }
                if (!target.canAccess(player)) {
                    reply(player, "你没有进入该子服的权限。");
                    return;
                }
                name = target.getName();
            }
            try {
                boolean changed = update(player.getUniqueId(), name);
                if (bind) {
                    reply(player, "已将 " + name + " 设为默认子服，下次登录时生效。");
                } else if (changed) {
                    reply(player, "已解除默认子服绑定，下次登录由代理按原规则选服。");
                } else {
                    reply(player, "你尚未绑定默认子服。");
                }
            } catch (IOException | SecurityException e) {
                logger.log(Level.WARNING, "Cannot save server bindings", e);
                reply(player, STORAGE_ERROR);
            }
        }
    }

    private static void reply(CommandSender sender, String message) {
        sender.sendMessage(new BaseComponent[]{new TextComponent(message)});
    }

    private Map<UUID, String> readBindings() throws IOException {
        if (Files.notExists(file)) return Collections.emptyMap();
        Properties entries = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            entries.load(input);
        }
        Map<UUID, String> restored = new HashMap<>();
        for (String key : entries.stringPropertyNames()) {
            UUID id = UUID.fromString(key);
            String name = entries.getProperty(key);
            if (!id.toString().equalsIgnoreCase(key) || name.trim().isEmpty()
                    || name.chars().anyMatch(Character::isISOControl) || restored.put(id, name) != null) {
                throw new IOException("Invalid server binding entry");
            }
        }
        return restored;
    }

    private synchronized boolean update(UUID id, String name) throws IOException {
        if (Objects.equals(bindings.get(id), name)) return false;
        Map<UUID, String> next = new HashMap<>(bindings);
        if (name == null) next.remove(id);
        else next.put(id, name);

        Properties entries = new Properties();
        next.forEach((playerId, server) -> entries.setProperty(playerId.toString(), server));
        Path temp = Files.createTempFile(file.getParent(), "server-bindings-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                entries.store(Channels.newOutputStream(channel), "AEMobileBridge default servers");
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | SecurityException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException | SecurityException cleanupError) {
                e.addSuppressed(cleanupError);
            }
            throw e;
        }
        bindings = next;
        return true;
    }
}
