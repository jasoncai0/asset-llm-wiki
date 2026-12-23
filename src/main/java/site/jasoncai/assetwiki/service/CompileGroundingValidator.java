package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Component;
import site.jasoncai.assetwiki.domain.FactType;
import site.jasoncai.assetwiki.llm.WikiLlmModels;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 编译期通用确定性 Grounding 校验器（纯内存，在事务外执行）：
 * 1. 校验 LLM 输出的 primaryColorHex 是否在原文真实出现（防止幻觉改色）；
 * 2. 剔除指向不存在 slug 的幻觉关系边，保持图谱干净；
 * 3. 从原文确定性抽取多类带原文证据片段的结构化事实（色值、带单位数值规格、日期条款、禁用红线），落入 asset_fact_claim。
 */
@Component
public class CompileGroundingValidator {

    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("#[0-9A-Fa-f]{6}");
    private static final Pattern NUMERIC_SPEC_PATTERN = Pattern.compile(
            "(?i)(?:[¥￥]\\s*\\d+(?:\\.\\d+)?|\\b\\d+(?:\\.\\d+)?\\s*(?:ml|l|g|kg|mm|cm|px|pt|元|%))");
    private static final Pattern DATE_RULE_PATTERN = Pattern.compile("\\b(20\\d{2}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\\d|3[01]))\\b");
    private static final Pattern FORBIDDEN_RULE_PATTERN = Pattern.compile("(?:严禁|禁止|不得|禁用)[^。；;\\n]{2,40}");

    public record GroundedFactDraft(
            FactType factType,
            String factKey,
            String factValue,
            String normalizedValue,
            String evidenceSpan
    ) {
    }

    public record ValidatedResult(
            WikiLlmModels.WikiCompileResult result,
            List<String> groundingWarnings,
            List<GroundedFactDraft> extractedFacts
    ) {
    }

    public ValidatedResult validate(String rawText,
                                    WikiLlmModels.WikiCompileResult compiled,
                                    Set<String> validTenantSlugs) {
        List<String> warnings = new ArrayList<>();
        Set<String> rawColors = extractHexColors(rawText);

        String checkedColor = compiled.primaryColorHex() == null ? "" : compiled.primaryColorHex().trim().toUpperCase(Locale.ROOT);
        if (!checkedColor.isEmpty() && !rawColors.isEmpty() && !rawColors.contains(checkedColor)) {
            String fallbackColor = rawColors.iterator().next();
            warnings.add("编译输出主色 " + checkedColor + " 未在原文出现，已确定性回正为原文色值 " + fallbackColor);
            checkedColor = fallbackColor;
        }

        List<WikiLlmModels.CompiledEdgeDraft> cleanEdges = new ArrayList<>();
        if (compiled.edges() != null) {
            for (WikiLlmModels.CompiledEdgeDraft edge : compiled.edges()) {
                if (edge == null || edge.targetSlug() == null || edge.targetSlug().isBlank()) {
                    continue;
                }
                if (validTenantSlugs != null && !validTenantSlugs.contains(edge.targetSlug())) {
                    warnings.add("已丢弃编译幻觉边：目标 slug=" + edge.targetSlug() + " 在当前租户中不存在");
                    continue;
                }
                cleanEdges.add(edge);
            }
        }

        List<GroundedFactDraft> facts = extractGroundedFacts(rawText);

        WikiLlmModels.WikiCompileResult sanitized = new WikiLlmModels.WikiCompileResult(
                compiled.providerUsed(),
                compiled.l0Summary(),
                checkedColor,
                compiled.l1Outline(),
                compiled.l2CompiledMd(),
                cleanEdges,
                compiled.contradictionNotes(),
                compiled.promptCacheHitTokens()
        );
        return new ValidatedResult(sanitized, warnings, facts);
    }

    public List<GroundedFactDraft> extractGroundedFacts(String rawText) {
        List<GroundedFactDraft> facts = new ArrayList<>();
        if (rawText == null || rawText.isBlank()) {
            return facts;
        }
        Set<String> dedup = new LinkedHashSet<>();

        // 1. COLOR_HEX
        Matcher cm = HEX_COLOR_PATTERN.matcher(rawText);
        while (cm.find() && facts.size() < 40) {
            String val = cm.group().toUpperCase(Locale.ROOT);
            if (dedup.add("1:primary_color:" + val)) {
                facts.add(new GroundedFactDraft(FactType.COLOR_HEX, "primary_color", val, val,
                        excerpt(rawText, cm.start(), cm.end())));
            }
        }

        // 2. NUMERIC_SPEC (容量/重量/尺寸/价格/百分比)
        Matcher nm = NUMERIC_SPEC_PATTERN.matcher(rawText);
        while (nm.find() && facts.size() < 40) {
            String rawVal = nm.group().trim();
            String norm = rawVal.replaceAll("\\s+", "").toLowerCase(Locale.ROOT).replace("￥", "¥");
            String key = classifyNumericKey(norm);
            if (dedup.add("2:" + key + ":" + norm)) {
                facts.add(new GroundedFactDraft(FactType.NUMERIC_SPEC, key, rawVal, norm,
                        excerpt(rawText, nm.start(), nm.end())));
            }
        }

        // 3. DATE_RULE
        Matcher dm = DATE_RULE_PATTERN.matcher(rawText);
        while (dm.find() && facts.size() < 40) {
            String dateVal = dm.group(1);
            if (dedup.add("3:date_rule:" + dateVal)) {
                facts.add(new GroundedFactDraft(FactType.DATE_RULE, "date_rule", dateVal, dateVal,
                        excerpt(rawText, dm.start(), dm.end())));
            }
        }

        // 4. FORBIDDEN_TERM
        Matcher fm = FORBIDDEN_RULE_PATTERN.matcher(rawText);
        while (fm.find() && facts.size() < 40) {
            String clause = fm.group().trim();
            String norm = clause.replaceAll("\\s+", "");
            if (dedup.add("4:forbidden_rule:" + norm)) {
                facts.add(new GroundedFactDraft(FactType.FORBIDDEN_TERM, "forbidden_rule", clause, norm,
                        excerpt(rawText, fm.start(), fm.end())));
            }
        }
        return facts;
    }

    private static String classifyNumericKey(String norm) {
        if (norm.startsWith("¥") || norm.endsWith("元")) return "price_spec";
        if (norm.endsWith("ml") || norm.endsWith("l")) return "volume_spec";
        if (norm.endsWith("kg") || norm.endsWith("g")) return "weight_spec";
        if (norm.endsWith("px") || norm.endsWith("pt") || norm.endsWith("mm") || norm.endsWith("cm")) return "dimension_spec";
        if (norm.endsWith("%")) return "ratio_spec";
        return "numeric_spec";
    }

    private static String excerpt(String text, int start, int end) {
        int s = Math.max(0, start - 24);
        int e = Math.min(text.length(), end + 24);
        String span = text.substring(s, e).replace('\n', ' ').trim();
        return span.length() > 240 ? span.substring(0, 240) : span;
    }

    private Set<String> extractHexColors(String text) {
        Set<String> colors = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return colors;
        }
        Matcher m = HEX_COLOR_PATTERN.matcher(text);
        while (m.find()) {
            colors.add(m.group().toUpperCase(Locale.ROOT));
        }
        return colors;
    }
}
