package dev.youtiao.aemobile.bridge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.ServerConnectEvent;

import java.io.IOException;
import java.io.Reader;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

final class MaintenanceGate {
    private static final String DEFAULT_MESSAGE = "【计划维护】该子服暂时关闭，请稍后重连。";
    private static final String STORAGE_MESSAGE = "【计划维护】暂时无法确认该子服的开放状态，请稍后重连。";

    private final Path file;
    private final Map<String, String> tokens = new HashMap<>();
    private final Set<String> configuredServers;
    private final Function<String, String> resolveServerName;
    private final Logger logger;
    private final boolean storageAvailable;
    private volatile Map<String, String> closed;

    MaintenanceGate(Path file, Map<String, String> configuredTokens, String legacySecret,
                    Function<String, String> resolveServerName, Logger logger) {
        this.file = file;
        this.resolveServerName = resolveServerName;
        this.logger = logger;
        configuredServers = registerTokens(configuredTokens, legacySecret);
        Map<String, String> restored = new HashMap<>();
        boolean loaded = false;
        try {
            Properties entries = new Properties();
            if (!Files.notExists(file)) {
                try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    entries.load(reader);
                }
            }
            for (String server : entries.stringPropertyNames()) {
                String reason = entries.getProperty(server);
                if (!validMessage(reason)) throw new IOException("invalid maintenance message");
                String name = stateKey(server);
                if (name.equals(server)) restored.put(name, reason);
                else restored.putIfAbsent(name, reason);
            }
            loaded = true;
        } catch (IOException | IllegalArgumentException | SecurityException e) {
            logger.severe("Cannot load maintenance state; configured targets remain closed: "
                    + e.getClass().getSimpleName());
        }
        storageAvailable = loaded;
        closed = loaded ? restored : Collections.emptyMap();
    }

    private Set<String> registerTokens(Map<String, String> configuredTokens, String legacySecret) {
        Map<String, Integer> names = new HashMap<>();
        Map<String, Integer> usage = new HashMap<>();
        for (Map.Entry<String, String> entry : configuredTokens.entrySet()) {
            names.merge(stateKey(entry.getKey()), 1, Integer::sum);
            if (entry.getValue() != null) usage.merge(entry.getValue(), 1, Integer::sum);
        }
        for (Map.Entry<String, String> entry : configuredTokens.entrySet()) {
            String name = stateKey(entry.getKey());
            String token = entry.getValue();
            if (token == null || !token.matches("[A-Za-z0-9_-]{32,128}")) {
                logger.warning("Invalid maintenance token for server " + name);
            } else if (token.equals(legacySecret) || usage.get(token) > 1 || names.get(name) > 1) {
                logger.warning("Conflicting maintenance token configuration for server " + name);
            } else {
                tokens.put(name, token);
            }
        }
        return Collections.unmodifiableSet(names.keySet());
    }

    private String stateKey(String server) {
        String name = resolveServerName.apply(server);
        return name == null ? server : name;
    }

    String blockedMessage(String name) {
        if (!storageAvailable) return configuredServers.contains(name) ? STORAGE_MESSAGE : null;
        return closed.get(name);
    }

    boolean isBlocked(String name) {
        return blockedMessage(name) != null;
    }

    void onConnect(ServerConnectEvent event) {
        if (event.isCancelled() || event.getTarget() == null) return;
        String message = blockedMessage(event.getTarget().getName());
        if (message == null) return;
        event.setCancelled(true);
        if (event.getPlayer().getServer() == null) {
            event.getPlayer().disconnect(TextComponent.fromLegacyText(message));
        } else {
            event.getPlayer().sendMessage(TextComponent.fromLegacyText(message));
        }
    }

    void onSwitch(ProxiedPlayer player) {
        // HexaCord v148 此时已切换到目标子服。若维护在连接途中启用，只断开本次接入的玩家。
        Server server = player.getServer();
        if (server == null) return;
        String message = blockedMessage(server.getInfo().getName());
        if (message != null) player.disconnect(TextComponent.fromLegacyText(message));
    }

    synchronized JsonObject handle(String op, JsonObject request, boolean loopback) {
        if (!loopback) return error("MAINTENANCE_LOCAL_ONLY");
        String requested = string(request.get("server"));
        String server = requested == null ? null : resolveServerName.apply(requested);
        String token = string(request.get("token"));
        String expected = tokens.get(server == null ? requested : server);
        if (expected == null || token == null || !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            return error("MAINTENANCE_DENIED");
        }
        if (server == null) return error("UNKNOWN_SERVER");
        if (!storageAvailable) return error("MAINTENANCE_STORAGE_ERROR");
        if ("maintenance_set".equals(op)) {
            JsonElement active = request.get("active");
            if (active == null || !active.isJsonPrimitive() || !active.getAsJsonPrimitive().isBoolean()) {
                return error("BAD_MAINTENANCE_ACTIVE");
            }
            Map<String, String> next = new HashMap<>(closed);
            if (active.getAsBoolean()) {
                String message = request.has("message") ? string(request.get("message")) : DEFAULT_MESSAGE;
                if (!validMessage(message)) return error("BAD_MAINTENANCE_MESSAGE");
                next.put(server, message);
            } else {
                next.remove(server);
            }
            if (!next.equals(closed)) {
                try {
                    persist(next);
                } catch (IOException | SecurityException e) {
                    logger.warning("Cannot write maintenance state: " + e.getClass().getSimpleName());
                    return error("MAINTENANCE_STORAGE_ERROR");
                }
                closed = next;
                logger.info("Maintenance " + server + " active=" + active.getAsBoolean());
            }
        }
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.addProperty("server", requested);
        response.addProperty("active", closed.containsKey(server));
        return response;
    }

    /**
     * 更新已处于维护状态的子服的动态提示。只由经校验的后端子服连接调用，不使用维护 token。
     * 未维护、非法的消息或持久化失败均不改内存状态，返回 false。
     */
    synchronized boolean updateReasonMessage(String serverName, String message) {
        if (!storageAvailable || !validMessage(message)) return false;
        String key = stateKey(serverName);
        String previous = closed.get(key);
        if (previous == null) return false;
        if (previous.equals(message)) return true;
        Map<String, String> next = new HashMap<>(closed);
        next.put(key, message);
        try {
            persist(next);
        } catch (IOException | SecurityException e) {
            logger.warning("Cannot write updated maintenance reason: " + e.getClass().getSimpleName());
            return false;
        }
        closed = next;
        logger.info("Maintenance reason updated for " + key);
        return true;
    }

    private void persist(Map<String, String> next) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), "maintenance-", ".tmp");
        try {
            Properties entries = new Properties();
            entries.putAll(next);
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                // Properties 会转义非 ASCII 字符，所写内容可由原有 UTF-8 读取路径恢复。
                entries.store(Channels.newOutputStream(channel), "AEMobileBridge maintenance state");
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
    }

    private static boolean validMessage(String message) {
        return message != null && !message.trim().isEmpty() && message.length() <= 256
                && message.chars().noneMatch(Character::isISOControl);
    }

    private static String string(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private static JsonObject error(String code) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", false);
        response.addProperty("error", code);
        return response;
    }
}
