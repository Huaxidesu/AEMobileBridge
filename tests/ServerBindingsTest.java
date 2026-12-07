package dev.dsmnh.horizon.bridge;

import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.config.ListenerInfo;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.PendingConnection;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.ServerConnectEvent;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

public final class ServerBindingsTest {
    private static final Logger LOGGER = Logger.getLogger("binding-test");
    private static final UUID ALICE = UUID.randomUUID();
    private static final Map<String, ServerInfo> SERVERS = new HashMap<>();
    private static final Set<String> MAINTENANCE = new HashSet<>();
    private static final Set<String> RESTRICTED = new HashSet<>();
    private static final List<String> MESSAGES = new ArrayList<>();

    private static int passed;

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        passed++;
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static ServerInfo server(String name) {
        return proxy(ServerInfo.class, (self, method, args) -> {
            if (method.getName().equals("getName")) return name;
            if (method.getName().equals("canAccess")) return !RESTRICTED.contains(name);
            return null;
        });
    }

    private static ProxiedPlayer player(UUID id, boolean forced, Server current) {
        ListenerInfo listener = new ListenerInfo(new InetSocketAddress(25565), "test", 10, 10,
                Arrays.asList("tks", "sjd"), !forced,
                forced ? Collections.singletonMap("route.test", "tks") : Collections.emptyMap(),
                "SERVER", false, false, 25565, false);
        PendingConnection pending = proxy(PendingConnection.class, (self, method, args) -> {
            if (method.getName().equals("getListener")) return listener;
            if (method.getName().equals("getVirtualHost")) return InetSocketAddress.createUnresolved("route.test", 25565);
            return null;
        });
        return proxy(ProxiedPlayer.class, (self, method, args) -> {
            switch (method.getName()) {
                case "getUniqueId": return id;
                case "getPendingConnection": return pending;
                case "getServer": return current;
                case "sendMessage": MESSAGES.add(BaseComponent.toPlainText((BaseComponent[]) args[0])); return null;
                default: return null;
            }
        });
    }

    private static ServerBindings load(Path file) {
        return new ServerBindings(file, name -> SERVERS.get(name.toLowerCase(Locale.ROOT)),
                MAINTENANCE::contains, LOGGER);
    }

    private static void route(ServerBindings bindings, ProxiedPlayer player, boolean cancelled, String expected) {
        ServerConnectEvent event = new ServerConnectEvent(player, SERVERS.get("tks"));
        event.setCancelled(cancelled);
        bindings.onConnect(event);
        check(expected.equals(event.getTarget().getName()), "expected target " + expected);
        check(event.isCancelled() == cancelled, "preserve cancellation");
    }

    private static void login(ServerBindings bindings, ProxiedPlayer player, String expected) {
        bindings.onLogin(player);
        route(bindings, player, false, expected);
    }

    public static void main(String[] args) throws Exception {
        SERVERS.put("tks", server("tks"));
        SERVERS.put("sjd", server("sjd"));
        SERVERS.put("mgl", server("mgl"));
        Path dir = Files.createTempDirectory("horizon-server-bindings-");
        Path file = dir.resolve("bindings.properties");
        Path backup = dir.resolve("previous.properties");
        try {
            verify(file, backup);
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(backup);
            Files.delete(dir);
        }
        System.out.println("ServerBindingsTest 全部通过：" + passed + " 项");
    }

    private static void verify(Path file, Path backup) throws Exception {
        ProxiedPlayer alice = player(ALICE, false, null);
        ProxiedPlayer other = player(UUID.randomUUID(), false, null);
        ServerBindings bindings = load(file);
        login(bindings, alice, "tks");
        bindings.bindCommand().execute(alice, new String[]{"SJD"});
        bindings.bindCommand().execute(other, new String[]{"mgl"});
        login(bindings, alice, "sjd");
        route(bindings, alice, false, "tks");
        login(bindings, other, "mgl");
        bindings = load(file);
        login(bindings, player(ALICE, false, null), "sjd");
        login(bindings, player(ALICE, true, null), "tks");
        login(bindings, player(ALICE, false, proxy(Server.class, (self, method, args) -> null)), "tks");
        bindings.onLogin(alice);
        route(bindings, alice, true, "tks");
        route(bindings, alice, false, "tks");
        bindings.onLogin(alice);
        bindings.onDisconnect(alice);
        route(bindings, alice, false, "tks");

        MAINTENANCE.add("sjd");
        login(bindings, alice, "tks");
        MAINTENANCE.clear();
        ServerInfo removed = SERVERS.remove("sjd");
        login(bindings, alice, "tks");
        SERVERS.put("sjd", removed);
        RESTRICTED.add("sjd");
        login(bindings, alice, "tks");
        RESTRICTED.add("mgl");
        bindings.bindCommand().execute(alice, new String[]{"mgl"});
        RESTRICTED.clear();
        bindings.bindCommand().execute(alice, new String[]{"missing"});
        bindings.bindCommand().execute(alice, new String[0]);
        bindings.bindCommand().execute(alice, new String[]{"mgl", "extra"});
        bindings.unbindCommand().execute(alice, new String[]{"extra"});
        login(bindings, alice, "sjd");

        CommandSender console = proxy(CommandSender.class, (self, method, args) -> {
            if (method.getName().equals("sendMessage")) MESSAGES.add(BaseComponent.toPlainText((BaseComponent[]) args[0]));
            return null;
        });
        int delivered = MESSAGES.size();
        bindings.bindCommand().execute(console, new String[]{"tks"});
        bindings.unbindCommand().execute(console, new String[0]);
        check(MESSAGES.size() == delivered + 2, "non-player commands provide feedback");

        Files.move(file, backup);
        Files.createDirectory(file);
        bindings.bindCommand().execute(alice, new String[]{"mgl"});
        bindings.unbindCommand().execute(alice, new String[0]);
        login(bindings, alice, "sjd");
        Files.delete(file);
        Files.move(backup, file);

        bindings.bindCommand().execute(alice, new String[]{"mgl"});
        bindings = load(file);
        login(bindings, alice, "mgl");
        bindings.unbindCommand().execute(other, new String[0]);
        bindings.unbindCommand().execute(other, new String[0]);
        bindings = load(file);
        login(bindings, other, "tks");
        login(bindings, alice, "mgl");
        byte[] corrupt = "bad-uuid=sjd".getBytes("UTF-8");
        Files.write(file, corrupt);
        bindings = load(file);
        bindings.bindCommand().execute(alice, new String[]{"sjd"});
        login(bindings, alice, "tks");
        check(Arrays.equals(corrupt, Files.readAllBytes(file)), "preserve malformed store");
    }
}
