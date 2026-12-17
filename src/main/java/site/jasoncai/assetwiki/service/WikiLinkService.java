package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import site.jasoncai.assetwiki.auth.PrincipalContext;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;
import site.jasoncai.assetwiki.domain.AssetNodeEntity;
import site.jasoncai.assetwiki.domain.AssetType;
import site.jasoncai.assetwiki.domain.AssetWikiLinkEntity;
import site.jasoncai.assetwiki.domain.AssetWikiLogEntity;
import site.jasoncai.assetwiki.domain.LinkType;
import site.jasoncai.assetwiki.domain.PermBit;
import site.jasoncai.assetwiki.dto.WikiDtos;
import site.jasoncai.assetwiki.mapper.AssetNodeMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLinkMapper;
import site.jasoncai.assetwiki.mapper.AssetWikiLogMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 手动关系边服务：只维护 asset_wiki_link，不触发编译状态机。
 * 冲突/陈旧状态仍由编译器判定；手动 CONTRADICTS 边只作为图谱标注展示。
 */
@Service
public class WikiLinkService {

    private final AssetNodeMapper assetNodeMapper;
    private final AssetWikiLinkMapper assetWikiLinkMapper;
    private final AssetWikiLogMapper assetWikiLogMapper;
    private final PermissionTreeGuard permissionTreeGuard;

    public WikiLinkService(AssetNodeMapper assetNodeMapper,
                           AssetWikiLinkMapper assetWikiLinkMapper,
                           AssetWikiLogMapper assetWikiLogMapper,
                           PermissionTreeGuard permissionTreeGuard) {
        this.assetNodeMapper = assetNodeMapper;
        this.assetWikiLinkMapper = assetWikiLinkMapper;
        this.assetWikiLogMapper = assetWikiLogMapper;
        this.permissionTreeGuard = permissionTreeGuard;
    }

    @Transactional(rollbackFor = Exception.class)
    public WikiDtos.CreateLinkResponse createLink(WikiDtos.CreateLinkRequest req) {
        PrincipalContext.AuthPrincipal principal = PrincipalContext.required();
        long tenantId = principal.tenantId();
        long sourceId = req.sourceNodeId();
        long targetId = req.targetNodeId();

        if (sourceId == targetId) {
            throw new BizException(ErrorCode.BAD_REQUEST, "不能给节点创建指向自身的关系边");
        }

        List<AssetNodeEntity> nodes = assetNodeMapper.selectByIds(tenantId, List.of(sourceId, targetId));
        if (nodes.size() != 2) {
            throw new BizException(ErrorCode.NOT_FOUND, "源节点或目标节点不存在");
        }
        Map<Long, AssetNodeEntity> nodeById = new HashMap<>(4);
        for (AssetNodeEntity node : nodes) {
            nodeById.put(node.getId(), node);
        }
        AssetNodeEntity source = nodeById.get(sourceId);
        AssetNodeEntity target = nodeById.get(targetId);
        if (source == null || target == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "源节点或目标节点不存在");
        }
        if (isSpace(source) || isSpace(target)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "目录节点不能建立关系边");
        }

        PermissionTreeGuard.GrantSnapshot grants = permissionTreeGuard.loadSnapshot(principal);
        grants.requireAccess(source, PermBit.WRITE_INGEST);
        grants.requireAccess(target, PermBit.DISCOVER_L0_L1);

        LinkType linkType = LinkType.fromNameCode(req.linkType());
        if (linkType == null) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "linkType 必须是 REFERENCES、DERIVED_FROM、CONTRADICTS 或 SUPERSEDES");
        }

        AssetWikiLinkEntity existing = assetWikiLinkMapper.selectActiveBySourceTargetType(
                tenantId, sourceId, targetId, linkType.getCode());
        if (existing != null) {
            return toResponse(existing, linkType, true);
        }

        String note = req.relationNote() == null ? "" : req.relationNote().trim();
        if (note.isEmpty()) {
            note = linkType.getLabel();
        }
        if (note.length() > 255) {
            throw new BizException(ErrorCode.BAD_REQUEST, "relationNote length <= 255");
        }

        AssetWikiLinkEntity link = new AssetWikiLinkEntity();
        link.setTenantId(tenantId);
        link.setSourceNodeId(sourceId);
        link.setTargetNodeId(targetId);
        link.setLinkType(linkType.getCode());
        link.setRelationNote(note);
        link.setCreatedBy("user:" + principal.userId());
        assetWikiLinkMapper.insertIgnoreLink(link);

        // INSERT IGNORE 可能被唯一键吞掉，按自然键回查拿到真实 id，避免返回 0
        AssetWikiLinkEntity created = assetWikiLinkMapper.selectActiveBySourceTargetType(
                tenantId, sourceId, targetId, linkType.getCode());
        if (created == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "关系边写入失败");
        }

        AssetWikiLogEntity logEntity = new AssetWikiLogEntity();
        logEntity.setTenantId(tenantId);
        logEntity.setNodeId(sourceId);
        logEntity.setActionType(6);
        logEntity.setActor("user:" + principal.userId());
        logEntity.setSummary("手动添加关系 " + linkType.getNameCode() + "："
                + source.getSlug() + " -> " + target.getSlug() + "；" + note);
        assetWikiLogMapper.insertLog(logEntity);

        return toResponse(created, linkType, false);
    }

    private static WikiDtos.CreateLinkResponse toResponse(AssetWikiLinkEntity link,
                                                          LinkType linkType,
                                                          boolean duplicated) {
        return new WikiDtos.CreateLinkResponse(
                link.getId(),
                link.getSourceNodeId(),
                link.getTargetNodeId(),
                linkType.getNameCode(),
                linkType.getLabel(),
                link.getRelationNote(),
                duplicated
        );
    }

    private static boolean isSpace(AssetNodeEntity node) {
        return node.getAssetType() != null && node.getAssetType() == AssetType.SPACE.getCode();
    }
}
