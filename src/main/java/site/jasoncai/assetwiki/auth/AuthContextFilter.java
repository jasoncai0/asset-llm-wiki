package site.jasoncai.assetwiki.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import site.jasoncai.assetwiki.common.SqlCountHolder;

import java.io.IOException;
import java.util.UUID;

/**
 * 请求上下文过滤器：解析演示身份写入 ThreadLocal，生成 traceId，并统计本次请求的 SQL 条数与耗时。
 * finally 中清理 ThreadLocal/MDC，避免线程池复用时串租户或泄漏 traceId。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthContextFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthContextFilter.class);

    private final boolean allowDemoDefaultPrincipal;

    public AuthContextFilter(
            @Value("${asset-wiki.auth.allow-demo-default-principal:true}") boolean allowDemoDefaultPrincipal) {
        this.allowDemoDefaultPrincipal = allowDemoDefaultPrincipal;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 优先复用调用方传入的 traceId；未传时生成本地短 ID，并限制长度避免日志被撑爆
        String incomingTrace = request.getHeader("X-Trace-Id");
        String traceId = (incomingTrace != null && !incomingTrace.isBlank() && incomingTrace.length() <= 64)
                ? incomingTrace.trim()
                : UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        MDC.put("traceId", traceId);
        SqlCountHolder.reset();
        long startNs = System.nanoTime();

        try {
            // 演示环境用请求头选择预置身份；生产环境关闭 allow-demo-default-principal 实现 fail-closed
            String principalHeader = request.getHeader("X-Demo-Principal");
            PrincipalContext.AuthPrincipal principal = PrincipalContext.resolvePreset(principalHeader, allowDemoDefaultPrincipal);
            PrincipalContext.set(principal);
            response.setHeader("X-Trace-Id", traceId);

            filterChain.doFilter(request, response);
        } finally {
            int sqlCount = SqlCountHolder.getCount();
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            // 仅记录 API/MCP 请求；清理动作放在 finally 中，异常路径也不会残留上下文
            if (request.getRequestURI().startsWith("/api/") || request.getRequestURI().startsWith("/mcp")) {
                PrincipalContext.AuthPrincipal p = null;
                try {
                    p = PrincipalContext.required();
                } catch (Exception ignored) {
                }
                log.info("req method={} uri={} status={} tenant={} user={} sqlCount={} costMs={} traceId={}",
                        request.getMethod(),
                        request.getRequestURI(),
                        response.getStatus(),
                        p != null ? p.tenantId() : -1,
                        p != null ? p.userId() : "anon",
                        sqlCount,
                        elapsedMs,
                        traceId);
            }
            PrincipalContext.clear();
            SqlCountHolder.clear();
            MDC.remove("traceId");
        }
    }
}
