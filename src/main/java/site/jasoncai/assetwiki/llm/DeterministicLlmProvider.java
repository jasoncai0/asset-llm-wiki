package site.jasoncai.assetwiki.llm;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-API-key deterministic compiler & reasoning fallback engine.
 * Enables offline integration tests and instant Console walkthroughs when DEEPSEEK_API_KEY is not yet configured.
 */
@Component
public class DeterministicLlmProvider implements LlmProvider {

    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("#[0-9A-Fa-f]{6}");
    private static final Pattern WIKILINK_PATTERN = Pattern.compile("\\[\\[([a-zA-Z0-9_-]+)]]");

    @Override
    public String providerCode() {
        return "deterministic";
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String statusDescription() {
        return "Deterministic Local Compiler Ready (零外部依赖确定性编译/推理引擎)";
    }

    @Override
    public WikiLlmModels.WikiCompileResult compileAsset(WikiLlmModels.WikiCompileContext context) {
        String raw = context.rawText() != null ? context.rawText().trim() : "";
        String extractedHex = extractFirstHex(raw);

        List<String> lines = raw.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .toList();

        String firstSentence = lines.isEmpty() ? context.title() : lines.getFirst();
        if (firstSentence.length() > 96) {
            firstSentence = firstSentence.substring(0, 96) + "...";
        }
        String l0Summary = "[" + context.assetType() + "] " + firstSentence
                + (extractedHex.isEmpty() ? "" : " (主色 " + extractedHex + ")");

        List<WikiLlmModels.CompiledEdgeDraft> edges = new ArrayList<>();
        List<String> contradictions = new ArrayList<>();
        Set<String> linkedSlugs = new LinkedHashSet<>();

        // 1. Explicit [[slug]] references in raw markdown
        Matcher wlMatcher = WIKILINK_PATTERN.matcher(raw);
        while (wlMatcher.find()) {
            String targetSlug = wlMatcher.group(1);
            if (!targetSlug.equals(context.slug())) {
                linkedSlugs.add(targetSlug);
            }
        }

        // 2. Entity & Contradiction resolution against existing catalog peers
        for (WikiLlmModels.CatalogPeerSummary peer : context.existingCatalog()) {
            if (peer.nodeId() == context.nodeId()) {
                continue;
            }
            boolean mentioned = linkedSlugs.contains(peer.slug())
                    || raw.contains(peer.slug())
                    || (peer.title() != null && peer.title().length() >= 3 && raw.contains(peer.title()));

            // Brand / Spec color contradiction check
            if (!extractedHex.isEmpty()
                    && peer.primaryColorHex() != null
                    && !peer.primaryColorHex().isBlank()
                    && !extractedHex.equalsIgnoreCase(peer.primaryColorHex())
                    && context.assetType().equals(peer.assetType())) {
                String conflictMsg = String.format(
                        "参数冲突：新资产《%s》定义主色为 %s，与存量同类型资产《%s》(%s) 的主色 %s 矛盾，下游引用素材需重编译确认",
                        context.title(), extractedHex, peer.title(), peer.slug(), peer.primaryColorHex());
                contradictions.add(conflictMsg);
                edges.add(new WikiLlmModels.CompiledEdgeDraft(
                        peer.slug(),
                        "CONTRADICTS",
                        "主色定义冲突: " + extractedHex + " vs " + peer.primaryColorHex()
                ));
                linkedSlugs.add(peer.slug());
                continue;
            }

            if (mentioned) {
                boolean isUpgrade = (context.title().contains("v2") || context.title().contains("新版") || raw.contains("替代"))
                        && peer.title().contains("v1");
                edges.add(new WikiLlmModels.CompiledEdgeDraft(
                        peer.slug(),
                        isUpgrade ? "SUPERSEDES" : "REFERENCES",
                        isUpgrade ? "新版本规范升级引用" : "编译识别语义关联资产"
                ));
                linkedSlugs.add(peer.slug());
            }
        }

        // Build L1 Outline
        StringBuilder l1 = new StringBuilder();
        l1.append("- 资产标识：`").append(context.slug()).append("`（类型：").append(context.assetType()).append("）\n");
        if (!extractedHex.isEmpty()) {
            l1.append("- 提取核心视觉色值：`").append(extractedHex).append("`\n");
        }
        int bulletCount = 0;
        for (String line : lines) {
            if (bulletCount >= 3) {
                break;
            }
            String clean = line.replaceFirst("^[-*•\\d.]+\\s*", "");
            l1.append("- 核心事实：").append(clean.length() > 110 ? clean.substring(0, 110) + "..." : clean).append("\n");
            bulletCount++;
        }
        if (!linkedSlugs.isEmpty()) {
            l1.append("- 关联知识节点：");
            l1.append(linkedSlugs.stream().map(s -> "[[" + s + "]]").reduce((a, b) -> a + ", " + b).orElse(""));
            l1.append("\n");
        }

        // Build L2 Compiled Wiki Markdown
        StringBuilder l2 = new StringBuilder();
        l2.append("# ").append(context.title()).append("\n\n");
        l2.append("> 编译来源：`").append(context.rawSourceName()).append("` ｜ 标识：`").append(context.slug()).append("`\n\n");
        if (!contradictions.isEmpty()) {
            l2.append("## 治理与冲突告警 (Compile-Time Lint)\n");
            for (String c : contradictions) {
                l2.append("- **告警**：").append(c).append("\n");
            }
            l2.append("\n");
        }
        l2.append("## 核心编译要点 (L1 Digest)\n").append(l1).append("\n");
        l2.append("## 结构化编译正文 (L2 Knowledge Body)\n").append(raw).append("\n");
        if (!edges.isEmpty()) {
            l2.append("\n## 双向知识图谱链接\n");
            for (WikiLlmModels.CompiledEdgeDraft e : edges) {
                l2.append("- `").append(e.linkType()).append("` -> [[").append(e.targetSlug()).append("]]：")
                        .append(e.relationNote()).append("\n");
            }
        }

        return new WikiLlmModels.WikiCompileResult(
                "deterministic",
                l0Summary.length() > 500 ? l0Summary.substring(0, 500) : l0Summary,
                extractedHex,
                l1.toString().trim(),
                l2.toString().trim(),
                edges,
                contradictions,
                0
        );
    }

    @Override
    public WikiLlmModels.WikiQueryAnswer answerWithContext(WikiLlmModels.WikiQueryPrompt prompt) {
        List<String> cited = new ArrayList<>();
        StringBuilder md = new StringBuilder();
        md.append("### 基于渐进式资产上下文（L0 -> L1 -> L2）的执行结论\n\n");
        md.append("**任务目标**：").append(prompt.question()).append("\n\n");

        if (!prompt.activeAlerts().isEmpty()) {
            md.append("#### 资产健康度与冲突风险提示\n");
            for (String alert : prompt.activeAlerts()) {
                md.append("- ").append(alert).append("\n");
            }
            md.append("\n");
        }

        md.append("#### 召回与采纳的资产依据\n");
        for (WikiLlmModels.ProgressiveContextSlice slice : prompt.contextSlices()) {
            if ("L1".equals(slice.loadedTier()) || "L2".equals(slice.loadedTier())) {
                cited.add(slice.slug());
                md.append("- **[[").append(slice.slug()).append("]] ").append(slice.title())
                        .append("**（加载层级：`").append(slice.loadedTier())
                        .append("`，状态：`").append(slice.compileStatus()).append("`）\n");
                String preview = slice.content().lines()
                        .filter(l -> !l.isBlank() && !l.startsWith("#"))
                        .limit(3)
                        .reduce((a, b) -> a + "；" + b)
                        .orElse(slice.content());
                if (preview.length() > 180) {
                    preview = preview.substring(0, 180) + "...";
                }
                md.append("  > 关键约束摘录：").append(preview).append("\n");
            }
        }

        if (cited.isEmpty() && !prompt.contextSlices().isEmpty()) {
            WikiLlmModels.ProgressiveContextSlice first = prompt.contextSlices().getFirst();
            cited.add(first.slug());
            md.append("- **[[").append(first.slug()).append("]] ").append(first.title()).append("**：`")
                    .append(first.content()).append("`\n");
        }

        md.append("\n#### 综合产出方案\n");
        md.append("1. **视觉与规范对齐**：严格采用最新编译激活的品牌规范与角色设定参数，规避已标记 `CONTRADICTS` 或 `STALE` 的旧版参数。\n");
        md.append("2. **资产复用路径**：直接引用 ").append(cited.stream().map(s -> "[[" + s + "]]").reduce((a, b) -> a + "、" + b).orElse("当前空间资产"))
                .append("，确保生成产物与上游资产树保持双向 `DERIVED_FROM` 溯源链路。\n");
        md.append("3. **沉淀复利建议**：可将本方案一键回写为 `AGENT_ARTIFACT` 节点，供后续会话在 L0/L1 阶段直接低成本命中。\n");

        String suggestedTitle = "Agent产物：" + (prompt.question().length() > 24
                ? prompt.question().substring(0, 24)
                : prompt.question());

        return new WikiLlmModels.WikiQueryAnswer(
                "deterministic",
                md.toString(),
                cited,
                suggestedTitle,
                0
        );
    }

    private static String extractFirstHex(String text) {
        if (text == null) {
            return "";
        }
        Matcher m = HEX_COLOR_PATTERN.matcher(text);
        return m.find() ? m.group().toUpperCase() : "";
    }
}
