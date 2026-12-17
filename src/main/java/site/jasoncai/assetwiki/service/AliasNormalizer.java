package site.jasoncai.assetwiki.service;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/**
 * 别名规范化：只改匹配键，不改展示原文。
 * NFKC -> 小写 -> 去括号注释 -> 去标点 -> 折叠空白；空串、停用词、长度 < 2 的别名丢弃。
 */
public final class AliasNormalizer {

    private static final Set<String> STOP_WORDS = Set.of(
            "品牌", "公司", "集团", "官方", "旗舰店", "studio", "brand", "company", "group"
    );

    private AliasNormalizer() {
    }

    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String n = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
        n = n.replaceAll("[\\(（\\[【][^\\)）\\]】]*[\\)）\\]】]", " ");
        n = n.replaceAll("[^\\p{L}\\p{N}\\s]", " ");
        n = n.replaceAll("\\s+", " ").trim();
        if (n.length() < 2 || STOP_WORDS.contains(n)) {
            return "";
        }
        return n;
    }

    /** 生成别名匹配 probe：query 规范化后的紧凑子串、词项与整体，最多 400 个。 */
    public static java.util.List<String> probes(String normalizedQuery) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return java.util.List.of();
        }
        String compact = normalizedQuery.replace(" ", "");
        int maxLen = Math.min(8, compact.length());
        for (int len = 2; len <= maxLen; len++) {
            for (int i = 0; i + len <= compact.length(); i++) {
                out.add(compact.substring(i, i + len));
                if (out.size() >= 380) {
                    break;
                }
            }
            if (out.size() >= 380) {
                break;
            }
        }
        for (String token : normalizedQuery.split(" ")) {
            if (token.length() >= 2) {
                out.add(token);
            }
        }
        if (normalizedQuery.length() <= 128) {
            out.add(normalizedQuery);
            out.add(compact);
        }
        java.util.List<String> result = new java.util.ArrayList<>(out);
        return result.size() > 400 ? result.subList(0, 400) : result;
    }
}
