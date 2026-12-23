package site.jasoncai.assetwiki.auth;

import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;

import java.util.List;
import java.util.Map;

/**
 * 演示身份与租户上下文：ThreadLocal 保存当前请求的 AuthPrincipal。
 * 三个预置身份分别覆盖租户 100 全空间管理员、租户 100 受限外包、租户 200 租户隔离验证。
 */
public final class PrincipalContext {

    public record AuthPrincipal(
            String principalKey,
            long tenantId,
            String userId,
            String displayName,
            List<String> roles
    ) {
    }

    private static final Map<String, AuthPrincipal> PRESET_PRINCIPALS = Map.of(
            "lovart-owner", new AuthPrincipal(
                    "lovart-owner",
                    100L,
                    "u_brand_owner",
                    "星河品牌主理人 (Tenant 100 全空间管理)",
                    List.of("ROLE_BRAND_OWNER")
            ),
            "lovart-contractor", new AuthPrincipal(
                    "lovart-contractor",
                    100L,
                    "u_ext_designer",
                    "外包视觉设计师 (仅授权公开素材与联名子目录)",
                    List.of("ROLE_CONTRACTOR")
            ),
            "other-tenant", new AuthPrincipal(
                    "other-tenant",
                    200L,
                    "u_other_admin",
                    "外部租户管理员 (Tenant 200 物理逻辑隔离验证)",
                    List.of("ROLE_TENANT_ADMIN")
            )
    );

    private static final ThreadLocal<AuthPrincipal> CURRENT = new ThreadLocal<>();

    private PrincipalContext() {
    }

    public static AuthPrincipal resolvePreset(String key) {
        return resolvePreset(key, true);
    }

    public static AuthPrincipal resolvePreset(String key, boolean allowDefaultDemoPrincipal) {
        if (key == null || key.isBlank()) {
            if (!allowDefaultDemoPrincipal) {
                throw new BizException(ErrorCode.UNAUTHORIZED, "Missing authentication principal header");
            }
            // 仅在显式开启演示默认身份时回落租户 100 品牌主理人；生产环境配置为 false 强制 fail-closed
            return PRESET_PRINCIPALS.get("lovart-owner");
        }
        AuthPrincipal found = PRESET_PRINCIPALS.get(key.trim());
        // 未知身份直接返回 401，不做隐式降级，避免越权
        if (found == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "Unknown authentication principal token");
        }
        return found;
    }

    public static List<AuthPrincipal> listPresets() {
        return List.of(
                PRESET_PRINCIPALS.get("lovart-owner"),
                PRESET_PRINCIPALS.get("lovart-contractor"),
                PRESET_PRINCIPALS.get("other-tenant")
        );
    }

    public static void set(AuthPrincipal principal) {
        CURRENT.set(principal);
    }

    public static AuthPrincipal required() {
        AuthPrincipal p = CURRENT.get();
        if (p == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return p;
    }

    public static void clear() {
        CURRENT.remove();
    }
}
