package com.stooges.board;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

@Component
@Order(1)
public class SimpleAuthFilter implements Filter {

    @Value("${app.auth.enabled:false}")
    private boolean authEnabled;

    @Value("${app.auth.username:baylorbears}")
    private String expectedUser;

    @Value("${app.auth.password:baylorbears}")
    private String expectedPass;

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        if (!authEnabled) {
            chain.doFilter(req, res);
            return;
        }

        HttpServletRequest request = (HttpServletRequest) req;
        HttpServletResponse response = (HttpServletResponse) res;

        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.startsWith("Basic ")) {
            try {
                String base64Creds = authHeader.substring("Basic ".length()).trim();
                String decoded = new String(Base64.getDecoder().decode(base64Creds), StandardCharsets.UTF_8);
                String[] parts = decoded.split(":", 2);
                if (parts.length == 2
                        && expectedUser.equals(parts[0])
                        && expectedPass.equals(parts[1])) {
                    chain.doFilter(req, res);
                    return;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }

        response.setHeader("WWW-Authenticate", "Basic realm=\"StoogesOnFinance\"");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write("Authentication required for StoogesOnFinance.");
    }
}