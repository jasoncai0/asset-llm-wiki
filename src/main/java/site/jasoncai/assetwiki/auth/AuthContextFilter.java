package site.jasoncai.assetwiki.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import site.jasoncai.assetwiki.common.SqlCountHolder;

import java.io.IOException;
import java.util.UUID;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthContextFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuthContextFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String incomingTrace = request.getHeader("X-Trace-Id");
        String traceId = (incomingTrace != null && !incomingTrace.isBlank() && incomingTrace.length() <= 64)
                ? incomingTrace.trim()
                : UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        MDC.put("traceId", traceId);
        SqlCountHolder.reset();
        long startNs = System.nanoTime();

        try {
            String principalHeader = request.getHeader("X-Demo-Principal");
            PrincipalContext.AuthPrincipal principal = PrincipalContext.resolvePreset(principalHeader);
            PrincipalContext.set(principal);
            response.setHeader("X-Trace-Id", traceId);

            filterChain.doFilter(request, response);
        } finally {
            int sqlCount = SqlCountHolder.getCount();
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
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
