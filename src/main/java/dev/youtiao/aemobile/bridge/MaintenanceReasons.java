package dev.youtiao.aemobile.bridge;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** 停服踢出理由上报协议与代理侧提示模板。只处理后端在维护期间上报的 update_reason。 */
final class MaintenanceReasons {

    static final String CHANNEL = "aemobile:maintenance";
    static final int VERSION = 1;
    static final int OP_UPDATE_REASON = 1;
    static final int MAX_REASON_CHARS = 160;
    static final int MAX_MESSAGE_CHARS = 256;
    static final String DEFAULT_FORMAT = "【计划维护】{reason}";

    private MaintenanceReasons() {}

    /** 解析失败返回 null；不抛异常、不记录原始负载。 */
    static String decodeReason(byte[] data) {
        if (data == null || data.length < 4 || data.length > 4 + MAX_REASON_CHARS * 4) return null;
        ByteBuffer buffer = ByteBuffer.wrap(data);
        if ((buffer.get() & 0xff) != VERSION || (buffer.get() & 0xff) != OP_UPDATE_REASON) return null;
        int length = buffer.getShort() & 0xffff;
        if (length <= 0 || length != buffer.remaining()) return null;
        byte[] text = new byte[length];
        buffer.get(text);
        final String reason;
        try {
            reason = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(text)).toString();
        } catch (CharacterCodingException invalid) {
            return null;
        }
        if (reason.isEmpty() || reason.length() > MAX_REASON_CHARS || reason.trim().isEmpty()) return null;
        for (int i = 0; i < reason.length(); i++) {
            char c = reason.charAt(i);
            if (Character.isISOControl(c) || c == '\u00a7') return null;
        }
        return reason;
    }

    /** 只规范化模板自己的 &/§ 格式码，把理由原文作为普通文字插入一次，不解析理由里的格式码或占位符。 */
    static String renderMessage(String template, String reason) {
        if (reason == null || reason.trim().isEmpty() || reason.length() > MAX_REASON_CHARS) return null;
        for (int r = 0; r < reason.length(); r++) {
            if (Character.isISOControl(reason.charAt(r)) || reason.charAt(r) == '\u00a7') return null;
        }
        if (template == null || template.trim().isEmpty()) template = DEFAULT_FORMAT;
        StringBuilder out = new StringBuilder(template.length() + reason.length());
        int i = 0;
        while (i < template.length()) {
            char c = template.charAt(i);
            if (c == '{' && template.startsWith("{reason}", i)) {
                out.append(reason);
                i += "{reason}".length();
                continue;
            }
            if (Character.isISOControl(c)) return null;
            if ((c == '&' || c == '\u00a7') && i + 1 < template.length() && isCode(template.charAt(i + 1))) {
                out.append('\u00a7').append(Character.toLowerCase(template.charAt(i + 1)));
                i += 2;
                continue;
            }
            out.append(c);
            i++;
        }
        String rendered = out.toString();
        if (rendered.trim().isEmpty() || rendered.length() > MAX_MESSAGE_CHARS) return null;
        for (int j = 0; j < rendered.length(); j++) {
            if (Character.isISOControl(rendered.charAt(j))) return null;
        }
        return rendered;
    }

    private static boolean isCode(char c) {
        char low = Character.toLowerCase(c);
        return low >= '0' && low <= '9' || low >= 'a' && low <= 'f'
                || low == 'k' || low == 'l' || low == 'm' || low == 'n' || low == 'o' || low == 'r';
    }
}
