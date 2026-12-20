package com.cedarridge.golden.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * API key -> tenant. The tenant is derived only from the credential, never from a request
 * parameter, so a caller cannot ask for another tenant's data.
 */
@Component
@Order(1)
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String TENANT_ATTR = "golden.tenant";
    private static final String HEADER = "X-API-Key";

    private final Map<String, String> tenantsByKey = new HashMap<>();
    private final String publicStatusTenant;

    public ApiKeyAuthFilter(@Value("${app.api-keys}") String apiKeys,
                            @Value("${app.public-status-tenant:}") String publicStatusTenant) {
        this.publicStatusTenant = publicStatusTenant.isBlank() ? null : publicStatusTenant.trim();
        for (String pair : apiKeys.split(",")) {
            String[] parts = pair.trim().split(":", 2);
            if (parts.length == 2 && !parts[0].isBlank() && !parts[1].isBlank()) {
                tenantsByKey.put(parts[0].trim(), parts[1].trim());
            }
        }
        if (tenantsByKey.isEmpty()) {
            throw new IllegalStateException("app.api-keys must define at least one key:tenant pair");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !(path.startsWith("/v1/") || path.startsWith("/admin"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String presented = request.getHeader(HEADER);
        String tenant = resolve(presented);
        // The status view holds aggregate counts only, so reviewers can open it in a browser without a key.
        if (presented == null && publicStatusTenant != null && isPublicStatusRequest(request)) {
            tenant = publicStatusTenant;
        }
        if (tenant == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"missing or invalid X-API-Key\"}");
            return;
        }
        request.setAttribute(TENANT_ATTR, tenant);
        chain.doFilter(request, response);
    }

    private static boolean isPublicStatusRequest(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) && "/admin/status".equals(request.getRequestURI());
    }

    private String resolve(String presented) {
        if (presented == null) {
            return null;
        }
        byte[] given = presented.getBytes(StandardCharsets.UTF_8);
        String match = null;
        for (Map.Entry<String, String> e : tenantsByKey.entrySet()) {
            if (MessageDigest.isEqual(given, e.getKey().getBytes(StandardCharsets.UTF_8))) {
                match = e.getValue();
            }
        }
        return match;
    }
}
