package site.jasoncai.assetwiki.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 事实指纹工具：对核心结构化事实（主色 HEX）与规范化后的 L1 大纲计算 SHA-256。
 * 仅当指纹发生实质变化时才触发多跳级联 STALE 传播，避免纯排版/空白微调引发重编风暴。
 */
public final class FactFingerprintUtils {

    private FactFingerprintUtils() {
    }

    public static String compute(String primaryColorHex, String l1Outline) {
        String normColor = primaryColorHex == null ? "" : primaryColorHex.trim().toUpperCase(Locale.ROOT);
        String normOutline = l1Outline == null
                ? ""
                : l1Outline.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        String payload = normColor + "|" + normOutline;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            return "0".repeat(64);
        }
    }
}
