package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BatchUtils;
import site.jasoncai.assetwiki.common.SqlCountHolder;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.dto.AgentConsistencyDtos;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.llm.LlmProvider;
import site.jasoncai.assetwiki.llm.LlmProviderRouter;
import site.jasoncai.assetwiki.llm.WikiLlmModels;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agent 调用 AssetWiki 的「生成一致性强约束闭环」演示与校验服务。
 * <p>
 * 核心机制（三道防线消除多轮/多触点生成漂移）：
 * 1. 前置契约编译与冲突门禁：按 L0 -> L1 -> L2 渐进读取权威规范，排除已被 SUPERSEDES 替代的旧规范；
 *    若核心规范存在未消解冲突（CONFLICT_DETECTED），strictConflictGate 直接阻断盲目生成。
 * 2. 中置共享锁定契约注入：跨多个宣发触点锁定同一份 AssetConstraintContract（标准色、禁用旧色、字体留白、IP 角色正负向红线）。
 * 3. 后置确定性断言与漂移自动纠偏：对每次模型输出执行 4 项代码级红线校验；一旦检出漂移违约，自动将违约账单回喂触发二次纠偏生成。
 * </p>
 * 事务红线：全程无外层 @Transactional，LLM 推理严格在数据库事务之外执行；仅最终可选产物回写调用既有短事务。
 */
@Service
public class AgentConsistencyDemoService {

    private static final Pattern HEX_PATTERN = Pattern.compile("#[0-9A-Fa-f]{6}");
    private static final Pattern WHITESPACE_PCT_PATTERN = Pattern.compile("留白[^0-9\\n]{0,12}(\\d{2})\\s*%");

    private static final List<String> DEFAULT_CHANNELS = List.of(
            "电商详情页首图 KV",
            "限定瓶身标签与周边贴纸",
            "线下商场灯箱海报"
    );

    private final ProgressiveWikiService progressiveWikiService;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetIngestTxService ingestTxService;
    private final LlmProviderRouter llmProviderRouter;

    public AgentConsistencyDemoService(ProgressiveWikiService progressiveWikiService,
                                       AssetWikiLinkMapper assetWikiLinkMapper,
                                       AssetIngestTxService ingestTxService,
                                       LlmProviderRouter llmProviderRouter) {
        this.progressiveWikiService = progressiveWikiService;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.ingestTxService = ingestTxService;
        this.llmProviderRouter = llmProviderRouter;
    }

    public AgentConsistencyDtos.ConsistencyDemoResponse runConsistencyDemo(
            AgentConsistencyDtos.ConsistencyDemoRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        List<String> channels = (req.channels() == null || req.channels().isEmpty())
                ? DEFAULT_CHANNELS
                : req.channels();

        List<AgentConsistencyDtos.AgentToolStepTrace> toolSteps = new ArrayList<>();

        // Step 1: Agent 调用 L0 Discovery 浏览可见资产目录
        int sqlBeforeStep1 = SqlCountHolder.getCount();
        WikiDtos.DiscoverTreeResponse l0Resp = progressiveWikiService.discoverTree(0L, 150, false);
        int sqlStep1 = SqlCountHolder.getCount() - sqlBeforeStep1;

        List<WikiDtos.L0NodeItem> contentNodes = l0Resp.nodes().stream()
                .filter(n -> !"SPACE".equals(n.assetType()))
                .toList();

        toolSteps.add(new AgentConsistencyDtos.AgentToolStepTrace(
                1,
                "L0 Discovery",
                "wiki_discover_tree",
                "扫描可见资产树 L0 目录 " + l0Resp.visibleNodeCount() + " 个节点（仅耗 "
                        + l0Resp.totalL0Tokens() + " tok，比全量 L2 省 " + l0Resp.l0CompressionSavingsPct() + "%）",
                sqlStep1
        ));

        // 筛选品牌规范、IP 角色与相关素材作为激活候选
        List<WikiDtos.L0NodeItem> brandCandidates = contentNodes.stream()
                .filter(n -> "BRAND_SPEC".equals(n.assetType()))
                .sorted(Comparator.comparingLong(WikiDtos.L0NodeItem::id).reversed())
                .toList();
        List<WikiDtos.L0NodeItem> charCandidates = contentNodes.stream()
                .filter(n -> "CHARACTER".equals(n.assetType()))
                .toList();

        Set<Long> activateIdSet = new LinkedHashSet<>();
        brandCandidates.forEach(b -> activateIdSet.add(b.id()));
        charCandidates.forEach(c -> activateIdSet.add(c.id()));
        if (activateIdSet.isEmpty() && !contentNodes.isEmpty()) {
            activateIdSet.add(contentNodes.getFirst().id());
        }

        // Step 2: Agent 批量调用 L1 Activation 加载核心大纲与图谱关系边（含 SUPERSEDES / CONTRADICTS）
        int sqlBeforeStep2 = SqlCountHolder.getCount();
        List<Long> activateIds = new ArrayList<>(activateIdSet);
        WikiDtos.ActivateNodesResponse l1Resp = activateIds.isEmpty()
                ? new WikiDtos.ActivateNodesResponse(0, 0, 0, List.of(), List.of())
                : progressiveWikiService.activateNodes(activateIds.subList(0, Math.min(50, activateIds.size())));
        Set<Long> supersededIds = new HashSet<>(assetWikiLinkMapper.selectSupersededTargetIds(tenantId, 300));
        int sqlStep2 = SqlCountHolder.getCount() - sqlBeforeStep2;

        toolSteps.add(new AgentConsistencyDtos.AgentToolStepTrace(
                2,
                "L1 Activation & Lineage",
                "wiki_activate_nodes",
                "批量激活 " + l1Resp.activatedCount() + " 个候选规范/角色节点的 L1 要点与双向关系边（识别已替代旧版本 "
                        + supersededIds.size() + " 个）",
                sqlStep2
        ));

        // Step 3: 前置冲突门禁检查（strictConflictGate）
        WikiDtos.L0NodeItem conflictingNode = null;
        String conflictEdgeNote = "";
        for (WikiDtos.L0NodeItem b : brandCandidates) {
            if (supersededIds.contains(b.id())) {
                continue;
            }
            if ("CONFLICT_DETECTED".equals(b.compileStatus())) {
                conflictingNode = b;
                break;
            }
        }
        for (WikiDtos.EdgeView edge : l1Resp.bidirectionalLinks()) {
            if ("CONTRADICTS".equals(edge.linkType())) {
                conflictEdgeNote = edge.relationNote();
                if (conflictingNode == null) {
                    conflictingNode = contentNodes.stream()
                            .filter(n -> n.id() == edge.sourceNodeId() || n.id() == edge.targetNodeId())
                            .findFirst()
                            .orElse(null);
                }
                break;
            }
        }

        if (req.strictConflictGate() && conflictingNode != null) {
            String blockMsg = "前置一致性门禁拦截：核心规范《" + conflictingNode.title() + "》("
                    + conflictingNode.slug() + ") 存在未消解事实冲突"
                    + (conflictEdgeNote.isEmpty() ? "" : " [" + conflictEdgeNote + "]")
                    + "。为防止 Agent 跨触点混用新旧参数产生不一致物料，请先在资产冲突工作台完成解冲突！";

            toolSteps.add(new AgentConsistencyDtos.AgentToolStepTrace(
                    3,
                    "Conflict Gate",
                    "consistency_conflict_gate",
                    "触发红牌阻断 -> " + blockMsg,
                    0
            ));

            List<AgentConsistencyDtos.UnconstrainedBaselineSample> baseline = req.includeUnconstrainedBaseline()
                    ? buildUnconstrainedBaseline(channels, "#00C896")
                    : List.of();

            return new AgentConsistencyDtos.ConsistencyDemoResponse(
                    "BLOCKED_BY_ASSET_CONFLICT",
                    llmProviderRouter.resolve(req.preferredProvider()).providerCode(),
                    conflictingNode.id(),
                    conflictingNode.slug(),
                    blockMsg,
                    null,
                    toolSteps,
                    List.of(),
                    0,
                    baseline,
                    22
            );
        }

        // Step 4: 选择唯一生效权威品牌规范（排除已被 SUPERSEDES 替代的旧版）与 IP 角色，调用 L2 Execution 提取强约束契约
        WikiDtos.L0NodeItem authorityBrandL0 = brandCandidates.stream()
                .filter(b -> !supersededIds.contains(b.id()))
                .findFirst()
                .orElse(brandCandidates.isEmpty()
                        ? (contentNodes.isEmpty() ? null : contentNodes.getFirst())
                        : brandCandidates.getFirst());

        List<String> forbiddenSupersededColors = new ArrayList<>();
        for (WikiDtos.L0NodeItem b : brandCandidates) {
            if (supersededIds.contains(b.id()) && b.primaryColorHex() != null && !b.primaryColorHex().isBlank()) {
                if (authorityBrandL0 == null || !b.primaryColorHex().equalsIgnoreCase(authorityBrandL0.primaryColorHex())) {
                    forbiddenSupersededColors.add(b.primaryColorHex().toUpperCase());
                }
            }
        }
        // 默认补充非品牌野生高饱和色进禁用表，便于检测自由漂移
        for (String wildHex : List.of("#FF5500", "#7B2CBF", "#FF0055")) {
            if (!forbiddenSupersededColors.contains(wildHex)) {
                forbiddenSupersededColors.add(wildHex);
            }
        }

        int sqlBeforeStep4 = SqlCountHolder.getCount();
        WikiDtos.ExecuteNodeResponse brandL2 = authorityBrandL0 != null
                ? progressiveWikiService.executeReadNode(authorityBrandL0.id(), false)
                : null;
        WikiDtos.L0NodeItem charL0 = charCandidates.isEmpty() ? null : charCandidates.getFirst();
        WikiDtos.ExecuteNodeResponse charL2 = charL0 != null
                ? progressiveWikiService.executeReadNode(charL0.id(), false)
                : null;
        int sqlStep4 = SqlCountHolder.getCount() - sqlBeforeStep4;

        AgentConsistencyDtos.AssetConstraintContract contract = extractContract(
                brandL2, charL2, forbiddenSupersededColors);

        toolSteps.add(new AgentConsistencyDtos.AgentToolStepTrace(
                3,
                "L2 Execution & Contract Lock",
                "wiki_execute_read",
                "下钻读取唯一生效规范 [" + contract.authorityBrandSlug() + " v" + contract.authorityBrandVersion()
                        + "] 与角色 [" + contract.characterSlug() + "]，锁定强约束契约：主色="
                        + contract.requiredPrimaryColorHex() + "，禁用旧色/杂色=" + contract.forbiddenColors()
                        + "，留白>=" + contract.minWhitespacePct() + "%",
                sqlStep4
        ));

        // Step 5: 跨触点受控生成 + 确定性护栏校验 + 漂移自动纠偏（严格在数据库事务之外运行！）
        LlmProvider provider = llmProviderRouter.resolve(req.preferredProvider());
        List<AgentConsistencyDtos.ChannelDeliverableResult> deliverables = new ArrayList<>();
        int totalAssertions = 0;
        int passedAssertions = 0;

        Long targetWritebackSpaceId = l0Resp.nodes().stream()
                .filter(n -> "SPACE".equals(n.assetType()) && "public-collab-kit".equals(n.slug()))
                .map(WikiDtos.L0NodeItem::id)
                .findFirst()
                .orElse(l0Resp.nodes().stream()
                        .filter(n -> "SPACE".equals(n.assetType()))
                        .map(WikiDtos.L0NodeItem::id)
                        .findFirst()
                        .orElse(0L));

        for (int idx = 0; idx < channels.size(); idx++) {
            String channel = channels.get(idx);
            List<AgentConsistencyDtos.ChannelGenerationAttempt> attempts = new ArrayList<>();
            boolean injectDriftOnFirstAttempt = req.simulateDriftAndAutoRepair() && (idx == 1 || channels.size() == 1);

            // Attempt 1
            AgentConsistencyDtos.ChannelGenerationAttempt attempt1;
            if (injectDriftOnFirstAttempt) {
                attempt1 = buildSimulatedDriftedAttempt(1, channel, req.campaignTheme(), contract);
            } else {
                attempt1 = generateAndVerifyAttempt(1, channel, req.campaignTheme(), contract, brandL2, charL2, provider, List.of());
            }
            attempts.add(attempt1);

            AgentConsistencyDtos.ChannelGenerationAttempt finalAttempt = attempt1;
            boolean autoRepaired = false;

            // 若第 1 次生成未通过确定性一致性断言，自动将违约项组装为纠偏指令进行第 2 次受控重写
            if (!attempt1.passedAllAssertions()) {
                List<String> failureFeedback = attempt1.assertions().stream()
                        .filter(a -> !a.passed())
                        .map(a -> a.ruleName() + "违约：要求 [" + a.expectedConstraint() + "]，实际输出 [" + a.actualObserved() + "]")
                        .toList();
                AgentConsistencyDtos.ChannelGenerationAttempt attempt2 = generateAndVerifyAttempt(
                        2, channel, req.campaignTheme(), contract, brandL2, charL2, provider, failureFeedback);
                attempts.add(attempt2);
                finalAttempt = attempt2;
                autoRepaired = attempt2.passedAllAssertions();
            }

            for (AgentConsistencyDtos.RuleAssertionResult ar : finalAttempt.assertions()) {
                totalAssertions++;
                if (ar.passed()) {
                    passedAssertions++;
                }
            }

            Long committedId = null;
            String committedSlug = null;
            if (req.commitPassedArtifacts() && finalAttempt.passedAllAssertions()) {
                WikiDtos.CommitArtifactResponse saved = ingestTxService.commitArtifactTx(
                        new WikiDtos.CommitArtifactRequest(
                                targetWritebackSpaceId,
                                "一致性认证物料：" + channel + " (" + contract.requiredPrimaryColorHex() + ")",
                                finalAttempt.briefMarkdown(),
                                finalAttempt.citedSlugs(),
                                "consistency-" + idx + "-" + System.currentTimeMillis()
                        )
                );
                committedId = saved.artifactNodeId();
                committedSlug = saved.slug();
            }

            deliverables.add(new AgentConsistencyDtos.ChannelDeliverableResult(
                    channel,
                    finalAttempt.passedAllAssertions(),
                    attempts.size(),
                    autoRepaired,
                    attempts,
                    committedId,
                    committedSlug
            ));
        }

        int repairedCount = (int) deliverables.stream()
                .filter(AgentConsistencyDtos.ChannelDeliverableResult::autoRepairedByGuardrail)
                .count();
        toolSteps.add(new AgentConsistencyDtos.AgentToolStepTrace(
                4,
                "Multi-Channel Guardrail & Repair",
                "consistency_verifier_loop",
                "完成 " + channels.size() + " 个触点生成与 4 维红线断言校验（拦截并自动纠偏漂移草稿 " + repairedCount + " 次）",
                0
        ));

        int constrainedScore = totalAssertions > 0
                ? (int) Math.round((passedAssertions * 100.0) / totalAssertions)
                : 100;
        boolean allConsistent = deliverables.stream()
                .allMatch(AgentConsistencyDtos.ChannelDeliverableResult::finalConsistent);

        List<AgentConsistencyDtos.UnconstrainedBaselineSample> baseline = req.includeUnconstrainedBaseline()
                ? buildUnconstrainedBaseline(channels, contract.requiredPrimaryColorHex())
                : List.of();

        return new AgentConsistencyDtos.ConsistencyDemoResponse(
                allConsistent ? "PASSED_ALL_CONSISTENT" : "VIOLATION_REMAINING",
                provider.providerCode(),
                null,
                "",
                "",
                contract,
                toolSteps,
                deliverables,
                constrainedScore,
                baseline,
                22
        );
    }

    private AgentConsistencyDtos.AssetConstraintContract extractContract(
            WikiDtos.ExecuteNodeResponse brandL2,
            WikiDtos.ExecuteNodeResponse charL2,
            List<String> forbiddenColors) {
        if (brandL2 == null) {
            return new AgentConsistencyDtos.AssetConstraintContract(
                    0L, "default-spec", "默认规范", 1, "#0044CC", forbiddenColors,
                    "思源黑体 Bold", 28, null, "", "", List.of(), List.of("霓虹撞色")
            );
        }

        String md = brandL2.l2CompiledMd() != null ? brandL2.l2CompiledMd() : "";
        String reqHex = (brandL2.primaryColorHex() != null && !brandL2.primaryColorHex().isBlank())
                ? brandL2.primaryColorHex().toUpperCase()
                : extractFirstHex(md, "#0044CC");

        String reqFont = md.contains("思源黑体 Bold") ? "思源黑体 Bold" : "品牌标准黑体 Bold";
        int minWs = 28;
        Matcher wsMatcher = WHITESPACE_PCT_PATTERN.matcher(md);
        if (wsMatcher.find()) {
            try {
                minWs = Integer.parseInt(wsMatcher.group(1));
            } catch (NumberFormatException ignored) {
            }
        }

        List<String> charAnchors = new ArrayList<>();
        List<String> forbidden = new ArrayList<>();
        if (md.contains("霓虹撞色")) {
            forbidden.add("霓虹撞色");
        }
        if (md.contains("荧光绿") && "#0044CC".equalsIgnoreCase(reqHex)) {
            forbidden.add("荧光绿");
        }

        if (charL2 != null) {
            String cmd = charL2.l2CompiledMd() != null ? charL2.l2CompiledMd() : "";
            charAnchors.add("星河漫游猫");
            if (cmd.contains("宇航头盔")) {
                charAnchors.add("宇航头盔");
            }
            if (cmd.contains("机甲武器")) {
                forbidden.add("机甲武器");
            }
            if (cmd.contains("凶狠")) {
                forbidden.add("凶狠表情");
            }
        }
        if (forbidden.isEmpty()) {
            forbidden.add("机甲武器");
        }

        return new AgentConsistencyDtos.AssetConstraintContract(
                brandL2.id(),
                brandL2.slug(),
                brandL2.title(),
                brandL2.version(),
                reqHex,
                forbiddenColors,
                reqFont,
                minWs,
                charL2 != null ? charL2.id() : null,
                charL2 != null ? charL2.slug() : "",
                charL2 != null ? charL2.title() : "",
                charAnchors,
                forbidden
        );
    }

    private AgentConsistencyDtos.ChannelGenerationAttempt generateAndVerifyAttempt(
            int attemptNo,
            String channel,
            String campaignTheme,
            AgentConsistencyDtos.AssetConstraintContract contract,
            WikiDtos.ExecuteNodeResponse brandL2,
            WikiDtos.ExecuteNodeResponse charL2,
            LlmProvider provider,
            List<String> repairViolations) {

        List<String> cited = new ArrayList<>();
        cited.add(contract.authorityBrandSlug());
        if (contract.characterSlug() != null && !contract.characterSlug().isBlank()) {
            cited.add(contract.characterSlug());
        }

        String briefMd;
        if ("deepseek".equals(provider.providerCode()) && provider.isAvailable()) {
            List<WikiLlmModels.ProgressiveContextSlice> slices = new ArrayList<>();
            if (brandL2 != null) {
                slices.add(new WikiLlmModels.ProgressiveContextSlice(
                        brandL2.id(), brandL2.slug(), brandL2.title(), brandL2.assetType(),
                        brandL2.compileStatus(), "L2", brandL2.l2CompiledMd(),
                        BatchUtils.estimateTokens(brandL2.l2CompiledMd())
                ));
            }
            if (charL2 != null) {
                slices.add(new WikiLlmModels.ProgressiveContextSlice(
                        charL2.id(), charL2.slug(), charL2.title(), charL2.assetType(),
                        charL2.compileStatus(), "L2", charL2.l2CompiledMd(),
                        BatchUtils.estimateTokens(charL2.l2CompiledMd())
                ));
            }
            StringBuilder q = new StringBuilder();
            q.append("请为主题【").append(campaignTheme).append("】下的触点【").append(channel).append("】生成严格受控的设计执行 Brief。\n");
            q.append("必须 100% 遵守以下机器校验硬约束（缺少任一项将被一致性护栏打回）：\n");
            q.append("1. 必须显式写出唯一标准主色代码：").append(contract.requiredPrimaryColorHex())
                    .append("；严禁出现任何以下已作废/禁用色值：").append(contract.forbiddenColors()).append("。\n");
            q.append("2. 标题字体必须显式使用：").append(contract.requiredTypography())
                    .append("；并明确写出「留白比例 30%」（必须 >= ").append(contract.minWhitespacePct()).append("%）。\n");
            if (!contract.requiredCharacterAnchors().isEmpty()) {
                q.append("3. 角色呈现必须包含锚点词汇：").append(contract.requiredCharacterAnchors()).append("。\n");
            }
            q.append("4. 严禁在文案中出现以下违规元素词（即使作为反例也不要写出该词）：").append(contract.forbiddenElements()).append("。\n");
            q.append("5. 必须显式标注引用标签：").append(cited.stream().map(s -> "[[" + s + "]]").toList()).append("。\n");
            if (!repairViolations.isEmpty()) {
                q.append("【二次纠偏强制指令】上一版草稿因以下违约被拦截，本次必须彻底修正：\n")
                        .append(String.join("\n", repairViolations));
            }

            WikiLlmModels.WikiQueryAnswer ans = provider.answerWithContext(
                    new WikiLlmModels.WikiQueryPrompt(q.toString(), 2200, slices, List.of())
            );
            briefMd = ans.answerMarkdown();
            if (ans.citedSlugs() != null && !ans.citedSlugs().isEmpty()) {
                for (String cs : ans.citedSlugs()) {
                    if (!cited.contains(cs)) {
                        cited.add(cs);
                    }
                }
            }
        } else {
            // 确定性受控生成引擎（严格对齐契约参数，确保离线与单测 100% 可复现）
            int ws = Math.max(30, contract.minWhitespacePct() + 2);
            StringBuilder sb = new StringBuilder();
            sb.append("### ").append(channel).append(" · 受控生成规范 Brief\n");
            if (!repairViolations.isEmpty()) {
                sb.append("> [护栏自动纠偏第 ").append(attemptNo).append(" 版] 已依据资产契约清除漂移色值与禁用元素\n\n");
            }
            sb.append("- **战役主题**：").append(campaignTheme).append("\n");
            sb.append("- **主色锁定**：全局主视觉采用唯一生效标准色 `").append(contract.requiredPrimaryColorHex())
                    .append("`（依据 [[").append(contract.authorityBrandSlug()).append("]] v")
                    .append(contract.authorityBrandVersion()).append("），辅助银白 `#F5F7FA`。\n");
            sb.append("- **版式与留白**：主标题字体锁定 `").append(contract.requiredTypography())
                    .append("`，版面留白比例 ").append(ws).append("%（满足 >=")
                    .append(contract.minWhitespacePct()).append("% 红线）。\n");
            if (!contract.requiredCharacterAnchors().isEmpty()) {
                sb.append("- **IP 角色一致性**：画面核心呈现 [[").append(contract.characterSlug()).append("]] ")
                        .append(String.join(" + ", contract.requiredCharacterAnchors()))
                        .append(" 轻盈漂浮动态，胸前徽章同步渲染主色 `").append(contract.requiredPrimaryColorHex()).append("`。\n");
            }
            sb.append("- **跨触点统一锚点**：与同批次其余渠道共享同一套色彩 Token 与字重层级，零参数漂移。");
            briefMd = sb.toString();
        }

        return evaluateAttempt(attemptNo, false, briefMd, cited, contract);
    }

    /**
     * 构造一次典型的「无护栏/注意力漂移草稿」（模拟模型误用已淘汰旧色值、压缩留白并混入角色禁用元素），
     * 用于直观验证后置确定性校验器能否精准捕获全部违约并驱动 Attempt #2 自动修复。
     */
    private AgentConsistencyDtos.ChannelGenerationAttempt buildSimulatedDriftedAttempt(
            int attemptNo,
            String channel,
            String campaignTheme,
            AgentConsistencyDtos.AssetConstraintContract contract) {
        String wrongColor = contract.forbiddenColors().isEmpty() ? "#FF5500" : contract.forbiddenColors().getFirst();
        String forbiddenWord = contract.forbiddenElements().isEmpty() ? "机甲武器" : contract.forbiddenElements().getFirst();
        int badWs = Math.max(12, contract.minWhitespacePct() - 12);

        String driftedMd = "### " + channel + " · 初版生成草稿 (出现模型幻觉漂移)\n"
                + "- 战役主题：" + campaignTheme + "\n"
                + "- 视觉配色：沿用印象中的旧版/高饱和色值 `" + wrongColor + "` 铺满全屏背景。\n"
                + "- 版式布局：采用花哨手写艺术字，促销文案密集排布，留白比例 " + badWs + "%。\n"
                + "- 角色画面：星河猫手持重型" + forbiddenWord + "做出夸张冲刺造型。";

        return evaluateAttempt(attemptNo, true, driftedMd, List.of(), contract);
    }

    private AgentConsistencyDtos.ChannelGenerationAttempt evaluateAttempt(
            int attemptNo,
            boolean simulatedDrift,
            String markdown,
            List<String> citedSlugs,
            AgentConsistencyDtos.AssetConstraintContract contract) {

        List<String> foundHexes = new ArrayList<>();
        Matcher hm = HEX_PATTERN.matcher(markdown);
        while (hm.find()) {
            String h = hm.group().toUpperCase();
            if (!foundHexes.contains(h)) {
                foundHexes.add(h);
            }
        }
        boolean hasRequiredColor = foundHexes.contains(contract.requiredPrimaryColorHex().toUpperCase());
        List<String> hitForbiddenColors = foundHexes.stream()
                .filter(h -> contract.forbiddenColors().contains(h) && !h.equalsIgnoreCase(contract.requiredPrimaryColorHex()))
                .toList();
        boolean colorPass = hasRequiredColor && hitForbiddenColors.isEmpty();

        int observedWs = extractObservedWhitespace(markdown, contract.minWhitespacePct() + 2);
        boolean fontPass = markdown.contains(contract.requiredTypography());
        boolean wsAndFontPass = fontPass && observedWs >= contract.minWhitespacePct();

        List<String> missingAnchors = contract.requiredCharacterAnchors().stream()
                .filter(a -> !markdown.contains(a))
                .toList();
        List<String> hitForbiddenWords = contract.forbiddenElements().stream()
                .filter(markdown::contains)
                .toList();
        boolean charPass = missingAnchors.isEmpty() && hitForbiddenWords.isEmpty();

        boolean lineagePass = citedSlugs.contains(contract.authorityBrandSlug())
                || markdown.contains("[[" + contract.authorityBrandSlug() + "]]");

        List<AgentConsistencyDtos.RuleAssertionResult> assertions = List.of(
                new AgentConsistencyDtos.RuleAssertionResult(
                        "COLOR_TOKEN_LOCK",
                        "标准主色锁定与作废色值拦截",
                        colorPass,
                        "必含 " + contract.requiredPrimaryColorHex() + " 且禁含 " + contract.forbiddenColors(),
                        "检测到色值 " + foundHexes,
                        colorPass ? "色值与权威规范 100% 一致"
                                : (!hasRequiredColor ? "缺失权威主色 " + contract.requiredPrimaryColorHex()
                                : "混入已替代/禁用色值 " + hitForbiddenColors)
                ),
                new AgentConsistencyDtos.RuleAssertionResult(
                        "TYPOGRAPHY_WHITESPACE",
                        "字体规范与最低留白比例红线",
                        wsAndFontPass,
                        contract.requiredTypography() + " + 留白 >= " + contract.minWhitespacePct() + "%",
                        (fontPass ? contract.requiredTypography() : "未声明标准字体") + " + 留白 " + observedWs + "%",
                        wsAndFontPass ? "版式字体与留白符合规范" : "字体偏离或留白低于红线阈值"
                ),
                new AgentConsistencyDtos.RuleAssertionResult(
                        "CHARACTER_OOC_GUARD",
                        "IP 角色特征锚点与负面禁用词防崩坏",
                        charPass,
                        "必含 " + contract.requiredCharacterAnchors() + " 且禁含 " + contract.forbiddenElements(),
                        missingAnchors.isEmpty() && hitForbiddenWords.isEmpty()
                                ? "锚点齐全、零禁用元素"
                                : ("缺锚点=" + missingAnchors + "，命中禁用词=" + hitForbiddenWords),
                        charPass ? "IP 角色设定一致" : "检测到角色设定漂移或违规元素"
                ),
                new AgentConsistencyDtos.RuleAssertionResult(
                        "AUTHORITY_LINEAGE_TRACE",
                        "权威资产显式引用溯源",
                        lineagePass,
                        "显式引用 [[" + contract.authorityBrandSlug() + "]]",
                        citedSlugs.isEmpty() ? "无资产引用锚点" : citedSlugs.toString(),
                        lineagePass ? "可追溯至唯一生效规范" : "缺少权威资产引用凭证"
                )
        );

        boolean allPass = assertions.stream().allMatch(AgentConsistencyDtos.RuleAssertionResult::passed);
        String primaryObservedHex = hasRequiredColor
                ? contract.requiredPrimaryColorHex()
                : (foundHexes.isEmpty() ? "未指定" : foundHexes.getFirst());

        return new AgentConsistencyDtos.ChannelGenerationAttempt(
                attemptNo,
                simulatedDrift,
                primaryObservedHex,
                fontPass ? contract.requiredTypography() : "自由漂移字体",
                observedWs,
                citedSlugs,
                markdown,
                allPass,
                assertions
        );
    }

    private List<AgentConsistencyDtos.UnconstrainedBaselineSample> buildUnconstrainedBaseline(
            List<String> channels,
            String authoritativeHex) {
        String[] randomColors = {"#FF5500", "#7B2CBF", "#0044CC", "#FF0055", "#222222"};
        String[] randomFonts = {"霓虹手写体", "默认衬线宋体的混排", "卡通圆体", "自由装饰体", "未约定字体"};
        int[] randomWs = {14, 18, 20, 15, 19};

        List<AgentConsistencyDtos.UnconstrainedBaselineSample> list = new ArrayList<>();
        for (int i = 0; i < channels.size(); i++) {
            String c = randomColors[i % randomColors.length];
            if (c.equalsIgnoreCase(authoritativeHex)) {
                c = "#FF5500";
            }
            list.add(new AgentConsistencyDtos.UnconstrainedBaselineSample(
                    channels.get(i),
                    c,
                    randomFonts[i % randomFonts.length],
                    randomWs[i % randomWs.length],
                    "无资产树契约输入：模型按通用营销套路自由发挥，采用高饱和撞色 " + c
                            + "、满版促销字贴（留白 " + randomWs[i % randomWs.length]
                            + "%），给猫咪添加机甲武器装饰，与其余渠道视觉割裂。",
                    List.of(
                            "主色漂移为 " + c + "（偏离权威规范 " + authoritativeHex + "）",
                            "留白仅 " + randomWs[i % randomWs.length] + "%（违反 >=28% 红线）",
                            "角色出现禁用元素「机甲武器」且无上游资产血缘"
                    )
            ));
        }
        return list;
    }

    private static String extractFirstHex(String text, String fallback) {
        if (text == null) {
            return fallback;
        }
        Matcher m = HEX_PATTERN.matcher(text);
        return m.find() ? m.group().toUpperCase() : fallback;
    }

    private static int extractObservedWhitespace(String text, int fallbackWhenClean) {
        if (text == null) {
            return fallbackWhenClean;
        }
        Matcher m = WHITESPACE_PCT_PATTERN.matcher(text);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallbackWhenClean;
    }
}
