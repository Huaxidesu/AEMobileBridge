package dev.dsmnh.horizon.bridge;

import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

public final class PresenceRelayTest {
    private static final List<String> recipients = new ArrayList<>();
    private static final List<byte[]> frames = new ArrayList<>();
    private static boolean queued;

    private static ProxiedPlayer player(boolean connected) {
        return (ProxiedPlayer) Proxy.newProxyInstance(ProxiedPlayer.class.getClassLoader(),
                new Class<?>[]{ProxiedPlayer.class}, (self, method, args) -> {
                    if (method.getName().equals("getName")) return "Alice";
                    if (method.getName().equals("isConnected")) return connected;
                    throw new AssertionError(method);
                });
    }

    private static ServerInfo server(String name, ProxiedPlayer... players) {
        return (ServerInfo) Proxy.newProxyInstance(ServerInfo.class.getClassLoader(),
                new Class<?>[]{ServerInfo.class}, (self, method, args) -> {
                    switch (method.getName()) {
                        case "getName": return name;
                        case "getPlayers": return Arrays.asList(players);
                        case "sendData":
                            recipients.add(name + ":" + args[0]);
                            frames.add((byte[]) args[1]);
                            queued |= args.length == 2 || (boolean) args[2];
                            return true;
                        default: throw new AssertionError(method);
                    }
                });
    }

    private static void expect(String display, String text, String... destinations) throws Exception {
        if (!recipients.equals(Arrays.asList(destinations))) throw new AssertionError(recipients);
        for (byte[] frame : frames) {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(frame));
            if (in.readInt() != 0x47544331 || in.readByte() != 1 || in.readByte() != 8
                    || !"proxy".equals(in.readUTF())) throw new AssertionError("GTC1 header");
            String actual = in.readUTF();
            if (!display.equals(actual)) throw new AssertionError("expected " + display + ", got " + actual);
            in.readLong();
            if (!text.equals(in.readUTF()) || in.available() != 0) throw new AssertionError(text);
        }
        recipients.clear();
        frames.clear();
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        HorizonBridge plugin = new HorizonBridge();
        Field field = HorizonBridge.class.getDeclaredField("serverDisplays");
        field.setAccessible(true);
        Map<String, String> displays = (Map<String, String>) field.get(plugin);
        displays.put("tks", "天空树");
        displays.put("sjd", "世界岛");
        ProxiedPlayer alice = player(true);
        ServerInfo tks = server("tks", alice);
        ServerInfo sjd = server("sjd", player(true), player(true));
        ServerInfo other = server("other", player(true));
        PresenceRelay relay = new PresenceRelay(plugin, () -> Arrays.asList(
                tks, sjd, other, server("empty"), server("offline", player(false))));

        relay.onConnected(alice, tks);
        relay.onConnected(alice, tks);
        expect("天空树", "§7Alice 加入了游戏", "sjd:gtnchat", "other:gtnchat");
        relay.onConnected(alice, sjd);
        expect("世界岛", "§7Alice 从 天空树 切换至 世界岛", "tks:gtnchat", "other:gtnchat");
        relay.onQuit(alice);
        relay.onQuit(alice);
        expect("世界岛", "§7Alice 离开了游戏", "tks:gtnchat", "other:gtnchat");
        relay.onConnected(alice, other);
        expect("other", "§7Alice 加入了游戏", "tks:gtnchat", "sjd:gtnchat");
        if (queued) throw new AssertionError("presence may be queued on an empty server");
        System.out.println("PresenceRelayTest OK");
    }
}
