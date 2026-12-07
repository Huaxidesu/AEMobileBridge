package dev.dsmnh.horizon.bridge;

import com.google.gson.JsonObject;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.ServerConnectEvent;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;
import java.util.stream.Stream;

public final class MaintenanceGateTest {
    private static final String TOKEN = "testing-key-0123456789-abcdefghij";
    private static final String OTHER = "other-key-0123456789-abcdefghijkl";
    private static final String LEGACY = "legacy-key-0123456789-abcdefghijkl";
    private static final String MESSAGE = "【计划维护】请稍后重连";
    private static final String RECOVERY = "【计划维护】暂时无法确认该子服的开放状态，请稍后重连。";
    private static final Logger LOGGER = Logger.getLogger("test");

    private static int passed;

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        passed++;
    }

    private static JsonObject request(String server, String token, boolean active) {
        JsonObject req = new JsonObject();
        req.addProperty("server", server);
        req.addProperty("token", token);
        req.addProperty("active", active);
        if (active) req.addProperty("message", MESSAGE);
        return req;
    }

    private static void expectError(JsonObject reply, String code) {
        check(!reply.get("ok").getAsBoolean() && reply.has("error")
                && code.equals(reply.get("error").getAsString()), "expected " + code + " but got " + reply);
    }

    private static String resolveServerName(String request) {
        String name = request.toLowerCase(Locale.ROOT);
        return "missing".equals(name) ? null : name;
    }

    private static MaintenanceGate gate(Path file, Map<String, String> tokens) {
        return new MaintenanceGate(file, tokens, LEGACY, MaintenanceGateTest::resolveServerName, LOGGER);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static ServerInfo serverInfo(String name) {
        return proxy(ServerInfo.class, (o, m, a) -> "getName".equals(m.getName()) ? name : null);
    }

    private static ProxiedPlayer player(String current, List<String> deliveries) {
        Server server = current == null ? null : proxy(Server.class, (o, m, a) ->
                "getInfo".equals(m.getName()) ? serverInfo(current) : null);
        return proxy(ProxiedPlayer.class, (o, m, a) -> {
            if (m.getName().equals("getServer")) return server;
            if (m.getName().equals("disconnect") || m.getName().equals("sendMessage")) {
                deliveries.add(m.getName() + ":" + BaseComponent.toPlainText((BaseComponent[]) a[0]));
            }
            return null;
        });
    }

    private static void checkRoute(MaintenanceGate gate, String target, String current,
                                   String blockedMessage, boolean previouslyCancelled) {
        List<String> deliveries = new ArrayList<>();
        ServerConnectEvent event = new ServerConnectEvent(player(current, deliveries), serverInfo(target));
        event.setCancelled(previouslyCancelled);
        gate.onConnect(event);
        check(event.isCancelled() == (blockedMessage != null || previouslyCancelled), "route cancellation: " + target);
        if (blockedMessage != null && !previouslyCancelled) {
            check(deliveries.size() == 1 && deliveries.get(0).equals(
                    (current == null ? "disconnect:" : "sendMessage:") + blockedMessage), "route maintenance message");
        } else {
            check(deliveries.isEmpty(), "unaffected connection");
        }
    }

    private static void checkAttached(MaintenanceGate gate, String target, String blockedMessage) {
        List<String> deliveries = new ArrayList<>();
        gate.onSwitch(player(target, deliveries));
        if (blockedMessage == null) {
            check(deliveries.isEmpty(), "unaffected attached connection: " + target);
        } else {
            check(deliveries.size() == 1 && deliveries.get(0).equals("disconnect:" + blockedMessage),
                    "late attachment receives maintenance disconnect");
        }
    }

    private static void checkFailedClear(MaintenanceGate gate, Path file) throws Exception {
        Path previous = file.resolveSibling("previous.properties");
        Files.move(file, previous);
        Files.createDirectory(file);
        try {
            expectError(gate.handle("maintenance_set", request("tks", TOKEN, false), true), "MAINTENANCE_STORAGE_ERROR");
            checkRoute(gate, "tks", null, MESSAGE, false);
            try (Stream<Path> paths = Files.list(file.getParent())) {
                check(paths.count() == 2, "failed clear leaves no transient file");
            }
        } finally {
            Files.delete(file);
            Files.move(previous, file);
        }
    }

    private static void testRoutingAndStorage(Path file, Map<String, String> tokens) throws Exception {
        MaintenanceGate gate = gate(file, tokens);
        checkRoute(gate, "tks", null, null, false);
        expectError(gate.handle("maintenance_set", request("tks", OTHER, true), true), "MAINTENANCE_DENIED");
        expectError(gate.handle("maintenance_set", request("lobby", TOKEN, true), true), "MAINTENANCE_DENIED");
        expectError(gate.handle("maintenance_set", request("tks", TOKEN, true), false), "MAINTENANCE_LOCAL_ONLY");
        JsonObject invalid = request("tks", TOKEN, false);
        invalid.addProperty("active", "true");
        expectError(gate.handle("maintenance_set", invalid, true), "BAD_MAINTENANCE_ACTIVE");

        JsonObject set = gate.handle("maintenance_set", request("TKS", TOKEN, true), true);
        check(set.get("ok").getAsBoolean() && set.get("active").getAsBoolean(), "activation confirmed");
        check("TKS".equals(set.get("server").getAsString()), "reply preserves requested server name");
        checkRoute(gate, "tks", null, MESSAGE, false);
        checkRoute(gate, "tks", "sjd", MESSAGE, false);
        checkRoute(gate, "tks", "sjd", MESSAGE, true);
        checkRoute(gate, "sjd", null, null, false);
        checkAttached(gate, "tks", MESSAGE);
        checkAttached(gate, "sjd", null);

        gate = gate(file, tokens);
        JsonObject status = gate.handle("maintenance_status", request("tks", TOKEN, false), true);
        check(status.get("active").getAsBoolean(), "state survives restart");
        checkRoute(gate, "tks", null, MESSAGE, false);
        checkFailedClear(gate, file);
        gate = gate(file, tokens);
        checkRoute(gate, "tks", null, MESSAGE, false);
        JsonObject clear = gate.handle("maintenance_set", request("tks", TOKEN, false), true);
        check(clear.get("ok").getAsBoolean() && !clear.get("active").getAsBoolean(), "reopen confirmed");
        checkRoute(gate(file, tokens), "tks", null, null, false);

        Files.write(file, "tks=\\u00ZZ\n".getBytes(StandardCharsets.UTF_8));
        gate = gate(file, tokens);
        expectError(gate.handle("maintenance_status", request("tks", TOKEN, false), true), "MAINTENANCE_STORAGE_ERROR");
        checkRoute(gate, "tks", null, RECOVERY, false);
        checkRoute(gate, "sjd", "lobby", RECOVERY, false);
        checkRoute(gate, "lobby", null, null, false);
    }

    private static void testConflictingTokens(Path file) {
        Map<String, String> tokens = new HashMap<>();
        tokens.put("tks", TOKEN);
        tokens.put("sjd", TOKEN);
        tokens.put("lobby", LEGACY);
        tokens.put("other", OTHER);
        MaintenanceGate gate = gate(file, tokens);
        expectError(gate.handle("maintenance_status", request("tks", TOKEN, false), true), "MAINTENANCE_DENIED");
        expectError(gate.handle("maintenance_status", request("sjd", TOKEN, false), true), "MAINTENANCE_DENIED");
        expectError(gate.handle("maintenance_status", request("lobby", LEGACY, false), true), "MAINTENANCE_DENIED");
        check(gate.handle("maintenance_status", request("other", OTHER, false), true).get("ok").getAsBoolean(),
                "unique token remains enabled");
    }

    public static void main(String[] args) throws Exception {
        Path file = Files.createTempDirectory("maintenance-test").resolve("maintenance.properties");
        try {
            testConflictingTokens(file);
            Map<String, String> tokens = new HashMap<>();
            tokens.put("TkS", TOKEN);
            tokens.put("sjd", OTHER);
            testRoutingAndStorage(file, tokens);
        } finally {
            Files.deleteIfExists(file);
            Files.delete(file.getParent());
        }
        System.out.println("MaintenanceGateTest 全部通过：" + passed + " 项");
    }
}
