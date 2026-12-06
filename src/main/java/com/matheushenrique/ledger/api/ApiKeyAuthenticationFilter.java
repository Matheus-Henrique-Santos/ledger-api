package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.ApiClientService;
import com.matheushenrique.ledger.application.Caller;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lê Authorization: Bearer lg_… e coloca o cliente de API (Caller) no contexto de segurança.
 * Sem header segue anônimo (a autorização responde 401); header com chave inválida responde 401 aqui.
 * Não é um @Component de propósito: só existe dentro da cadeia do Spring Security.
 */
class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    private final ApiClientService clients;
    private final AuthenticationEntryPoint unauthorized;
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

    ApiKeyAuthenticationFilter(ApiClientService clients, AuthenticationEntryPoint unauthorized) {
        this.clients = clients;
        this.unauthorized = unauthorized;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || header.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        Optional<Caller> caller = header.regionMatches(true, 0, BEARER, 0, BEARER.length())
            ? clients.authenticate(header.substring(BEARER.length()).strip())
            : Optional.empty();
        if (caller.isEmpty()) {
            contexts.clearContext();
            unauthorized.commence(request, response, new BadCredentialsException("chave de API inválida"));
            return;
        }
        List<SimpleGrantedAuthority> authorities = caller.get().admin()
            ? List.of(new SimpleGrantedAuthority("SCOPE_ledger"), new SimpleGrantedAuthority(SecurityConfig.ADMIN))
            : List.of(new SimpleGrantedAuthority("SCOPE_ledger"));
        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(caller.get(), null, authorities));
        contexts.setContext(context);
        chain.doFilter(request, response);
    }
}
