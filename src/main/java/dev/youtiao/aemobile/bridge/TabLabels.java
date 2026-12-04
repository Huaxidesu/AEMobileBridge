package dev.youtiao.aemobile.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * TAB 文案与顺序的纯函数部分。
 *
 * <p>把「怎么拼名字」「怎么排序」从发包逻辑里拆出来，一是便于单独测试，
 * 二是这两条规则要同时用于 S38 与 {@code SU|TabUD} 两条下发路径 ——
 * 放在两处写就会出现「客户端装了 SU 和没装 SU 看到的不一样」。
 *
 * <p><b>为什么队伍名不拼进 S38</b>：1.7.10 的 {@code S38PacketPlayerListItem}
 * 读名字时按 32 <b>字符</b> 上限校验（{@code PacketBuffer.readStringFromBuffer(16)}
 * 被 NecroTempus 放到 32），超限在解码阶段抛异常、netty 直接关闭连接。
 * {@code §7[Huaxidesu's Team] Huaxidesu} 就超了 —— 正式服日志里的
 * {@code 40 > 32} 是这么来的。所以 S38 只写真实玩家名（BC 登录期已限制 ≤16 字符），
 * 长文案走 SU 自己的插件消息通道，那条不受此限制。
 */
final class TabLabels {

    /** 本服玩家名用白色 */
    static final String COLOR_SELF = "\u00a7f";
    /** 跨服玩家染灰 */
    static final String COLOR_REMOTE = "\u00a77";

    /**
     * 单条文案的字符上限（不是字节）。
     *
     * <p>{@code SU|TabUD} 是 JSON 插件消息，理论上可以很长，但没道理让一条 TAB 文案
     * 撑到几百字符：注册服名、组名都由管理员配置，写错了会把客户端列表撑歪。
     * 这里按可见字符截断，超出部分不显示。
     */
    static final int MAX_LABEL_CHARS = 200;

    /** S38 路径的字符上限：客户端按 32 校验，留一点余量 */
    static final int MAX_S38_CHARS = 32;

    private TabLabels() {}

    /**
     * 拼一条 TAB 文案：{@code §<队伍色>[组名] §<本服/跨服色>玩家名}。
     *
     * @param team      组名（纯文本，可为空）
     * @param teamColor 队伍颜色码字符，如 {@code "b"}；空则沿用玩家名的颜色
     * @param name      真实玩家名
     * @param remote    该玩家是否与观察者不在同一子服
     * @return 用于 {@code SU|TabUD} 的文案；组名为空时只剩玩家名
     */
    static String label(String team, String teamColor, String name, boolean remote) {
        String nameColor = remote ? COLOR_REMOTE : COLOR_SELF;
        StringBuilder sb = new StringBuilder(32);

        if (team != null && !team.isEmpty()) {
            String teamCode = sanitizeColor(teamColor);
            sb.append('\u00a7').append(teamCode.isEmpty() ? stripSection(nameColor) : teamCode);
            sb.append('[').append(sanitizeTeam(team)).append("] ");
            sb.append('\u00a7').append(stripSection(nameColor));
        } else {
            sb.append(nameColor);
        }
        sb.append(name == null ? "" : name);

        String out = sb.toString();
        return out.length() <= MAX_LABEL_CHARS ? out : out.substring(0, MAX_LABEL_CHARS);
    }

    /**
     * S38 路径用的名字：只有真实玩家名，不含颜色码与组名。
     *
     * <p>不加颜色码是刻意的：1.7.10 客户端拿这个字符串当 {@code playerInfoMap} 的键，
     * 加了颜色码键就变了，SU 的 {@code MessageUpdateTabName} 按真实名查不到，
     * 头像、隐身、AFK 一类判断全部失效。颜色由 {@code SU|TabUD} 负责。
     *
     * <p>超过 32 字符时截断 —— 正常玩家名 ≤16，走到这里说明上游给了异常值，
     * 宁可在 TAB 里短一点，也不要整条连接掉线。
     */
    static String s38Name(String name) {
        String out = name == null ? "" : name;
        return out.length() <= MAX_S38_CHARS ? out : out.substring(0, MAX_S38_CHARS);
    }

    /**
     * 排序：观察者所在子服的人在前，其他子服的在后，组内按名字。
     *
     * <p>结果会被写成 {@code SU|TabUD} 的 {@code order} 数组。客户端每帧按它重排，
     * 所以这里必须是全量顺序，不能只给前几个人。
     *
     * @param viewerServer 观察者所在子服名，空表示未知（此时按原顺序，不分组）
     * @param entries      待排序条目
     * @return 新列表，不修改入参
     */
    static List<Entry> order(String viewerServer, List<Entry> entries) {
        List<Entry> out = new ArrayList<Entry>(entries);
        if (viewerServer == null || viewerServer.isEmpty()) return out;
        Collections.sort(out, new Comparator<Entry>() {

            @Override
            public int compare(Entry a, Entry b) {
                boolean ra = !viewerServer.equals(a.server);
                boolean rb = !viewerServer.equals(b.server);
                if (ra != rb) return ra ? 1 : -1;
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    /** 一个待下发条目：真实名、所在子服、文案里的组名与颜色。 */
    static final class Entry {

        final String name;
        final String server;
        final String team;
        final String teamColor;

        Entry(String name, String server, String team, String teamColor) {
            this.name = name;
            this.server = server == null ? "" : server;
            this.team = team == null ? "" : team;
            this.teamColor = teamColor == null ? "" : teamColor;
        }
    }

    /** 颜色码只接受单个 0-9a-f 字符，其余一律当没有（防止把 {@code §k} 之类的带进来）。 */
    private static String sanitizeColor(String s) {
        if (s == null || s.isEmpty()) return "";
        char c = Character.toLowerCase(s.charAt(0));
        return "0123456789abcdef".indexOf(c) >= 0 ? String.valueOf(c) : "";
    }

    /** 组名里不允许出现换行与控制字符，避免把一行撑成两行。 */
    private static String sanitizeTeam(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u00a7' || c == '&') continue;
            if (c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String stripSection(String colored) {
        return colored.startsWith("\u00a7") ? colored.substring(1) : colored;
    }
}
