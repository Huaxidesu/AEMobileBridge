package dev.youtiao.aemobile.bridge;

import java.util.ArrayList;
import java.util.List;

/**
 * {@link TabLabels} 的单元测试。
 *
 * <p>沿用 {@link MaintenanceGateTest} 的做法：不引入测试框架，一个 {@code main}，
 * 用 {@code check} 断言，直接 {@code javac} + {@code java} 跑。
 *
 * <p>跑法（在 AEMobileBridge 目录）：
 * <pre>
 * javac -encoding UTF-8 -cp build/classes -d build/tests tests/TabLabelsTest.java
 * java -cp build/classes;build/tests dev.youtiao.aemobile.bridge.TabLabelsTest
 * </pre>
 */
public final class TabLabelsTest {

    private static int passed;

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        passed++;
    }

    private static void eq(String expected, String actual, String name) {
        if (!expected.equals(actual)) {
            throw new AssertionError(name + "：期望 [" + expected + "] 实际 [" + actual + "]");
        }
        passed++;
    }

    public static void main(String[] args) {
        labelWithTeam();
        labelWithTeamColor();
        labelNoTeam();
        labelTruncates();
        labelStripsControlChars();
        labelRejectsBadColor();
        labelVoltageBeforeName();
        s38NameIsPlain();
        s38NameTruncates();
        orderPutsViewerServerFirst();
        orderUnknownServerKeepsOrder();
        orderIsStableWithinGroup();
        s38NameKeepsPlainNameForPing();
        System.out.println("TabLabelsTest 全部通过：" + passed + " 项");
    }

    /**
     * 延迟刷新依赖「同名重发」：S38 的键就是这个名字，重发时客户端才认得出是同一条目。
     * 一旦名字被加工（加颜色码/组名），延迟更新会变成新建条目，表现为 0ms 或重复行。
     */
    private static void s38NameKeepsPlainNameForPing() {
        String plain = "Huaxidesu";
        eq(plain, TabLabels.s38Name(plain), "S38 名字可直接作延迟更新的键");
        check(!TabLabels.s38Name(plain).equals(TabLabels.label("深空矩阵", "b", "", plain, false)),
                "S38 名字与显示文案必须不同");
    }

    /**
     * 本服用队伍色，跨服整条灰化（连队伍名一起）。
     *
     * <p>跨服玩家保留队伍色会让「别人服的人」看起来和自己的队友一样，
     * 一眼分不清；验收要求是整条灰色，因此这里断言跨服时队伍码也被替换成 §7。
     */
    private static void labelWithTeam() {
        eq("\u00a7b[深空矩阵] \u00a7fHuaxidesu",
                TabLabels.label("深空矩阵", "b", "", "Huaxidesu", false), "本服 + 队伍色");
        eq("\u00a77[华溪岛] \u00a77Huaxidesu",
                TabLabels.label("华溪岛", "d", "", "Huaxidesu", true), "跨服队伍名也灰化");
    }

    /** 队伍没配颜色时，组名颜色跟随玩家名（本服白、跨服灰）。 */
    private static void labelWithTeamColor() {
        eq("\u00a7f[队伍] \u00a7fSteve", TabLabels.label("队伍", "", "", "Steve", false), "缺队伍色本服");
        eq("\u00a77[队伍] \u00a77Steve", TabLabels.label("队伍", "", "", "Steve", true), "缺队伍色跨服");
    }

    /** 没有队伍时不能出现空方括号。 */
    private static void labelNoTeam() {
        eq("\u00a7fSteve", TabLabels.label("", "b", "", "Steve", false), "无队伍本服");
        eq("\u00a77Steve", TabLabels.label(null, null, "", "Steve", true), "无队伍跨服");
    }

    /** 超长文案按字符截断，不允许无限长。 */
    private static void labelTruncates() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) sb.append('长');
        String out = TabLabels.label(sb.toString(), "b", "", "Steve", false);
        check(out.length() <= TabLabels.MAX_LABEL_CHARS, "超长文案被截断");
    }

    /** 组名里的换行与控制字符必须去掉，否则会把一行撑成两行。 */
    private static void labelStripsControlChars() {
        String out = TabLabels.label("坏\n队伍\t名", "b", "", "Steve", false);
        check(out.indexOf('\n') < 0 && out.indexOf('\t') < 0, "组名不含换行与制表符");
        check(out.contains("坏队伍"), "组名剩下可见字符");
    }

    /** 非法颜色码（含 §k 之类）一律当没有，避免把乱码带进 TAB。 */
    private static void labelRejectsBadColor() {
        eq("\u00a7f[队伍] \u00a7fSteve", TabLabels.label("队伍", "z", "", "Steve", false), "非法颜色码被忽略");
        eq("\u00a7f[队伍] \u00a7fSteve", TabLabels.label("队伍", "§k", "", "Steve", false), "带 § 的颜色码被忽略");
    }

    /**
     * 电压放在玩家名前、组名后，形如 {@code [HV]}，颜色用 GT 原生色。
     * 远端玩家的电压也灰化 —— 它反映的是那个人所在服的状态。
     */
    private static void labelVoltageBeforeName() {
        eq("\u00a7b[深空矩阵] \u00a7e[HV] \u00a7fHuaxidesu",
                TabLabels.label("深空矩阵", "b", "\u00a7eHV", "Huaxidesu", false), "本服电压在名前、色码在括号前");
        eq("\u00a77[HV] \u00a77Huaxidesu",
                TabLabels.label("", "", "\u00a7eHV", "Huaxidesu", true), "跨服电压灰化");
        eq("\u00a7fSteve", TabLabels.label("", "", "", "Steve", false), "无电压时不留空括号");
        // GT 高阶电压带下划线（§2§nUV），颜色码要整体提到括号前，不能只取第一个
        eq("\u00a7b[队] \u00a72\u00a7n[UV] \u00a7fSteve",
                TabLabels.label("队", "b", "\u00a72\u00a7nUV", "Steve", false), "带样式的电压码整体前置");
    }

    /** S38 只放真实名：不带颜色码、不带队伍名。 */
    private static void s38NameIsPlain() {
        eq("Huaxidesu", TabLabels.s38Name("Huaxidesu"), "S38 用真实名");
        check(TabLabels.s38Name("Huaxidesu").indexOf('\u00a7') < 0, "S38 名字不含颜色码");
    }

    /** S38 名字超 32 字符必须截断，否则客户端解码失败会掉线。 */
    private static void s38NameTruncates() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) sb.append('a');
        String out = TabLabels.s38Name(sb.toString());
        check(out.length() <= TabLabels.MAX_S38_CHARS, "S38 名字被截到 32 字符");
    }

    /** 本服玩家排前面，跨服的排后面。 */
    private static void orderPutsViewerServerFirst() {
        List<TabLabels.Entry> in = new ArrayList<TabLabels.Entry>();
        in.add(new TabLabels.Entry("Remote_A", "sjd", "远程队", "d"));
        in.add(new TabLabels.Entry("Local_B", "tks", "本服队", "b"));
        in.add(new TabLabels.Entry("Remote_C", "sjd", "远程队", "d"));
        in.add(new TabLabels.Entry("Local_A", "tks", "本服队", "b"));
        List<TabLabels.Entry> out = TabLabels.order("tks", in);
        eq("Local_A", out.get(0).name, "本服第一个");
        eq("Local_B", out.get(1).name, "本服第二个");
        eq("Remote_A", out.get(2).name, "跨服第一个");
        eq("Remote_C", out.get(3).name, "跨服第二个");
    }

    /** 不知道观察者在哪个服时，保持原顺序（不要乱排）。 */
    private static void orderUnknownServerKeepsOrder() {
        List<TabLabels.Entry> in = new ArrayList<TabLabels.Entry>();
        in.add(new TabLabels.Entry("B", "sjd", "", ""));
        in.add(new TabLabels.Entry("A", "tks", "", ""));
        List<TabLabels.Entry> out = TabLabels.order("", in);
        eq("B", out.get(0).name, "未知子服时保持原序 0");
        eq("A", out.get(1).name, "未知子服时保持原序 1");
    }

    /** 同组内按名字不区分大小写排序。 */
    private static void orderIsStableWithinGroup() {
        List<TabLabels.Entry> in = new ArrayList<TabLabels.Entry>();
        in.add(new TabLabels.Entry("bbb", "tks", "", ""));
        in.add(new TabLabels.Entry("AAA", "tks", "", ""));
        List<TabLabels.Entry> out = TabLabels.order("tks", in);
        eq("AAA", out.get(0).name, "组内按名字排序");
        eq("bbb", out.get(1).name, "组内按名字排序 2");
    }
}
