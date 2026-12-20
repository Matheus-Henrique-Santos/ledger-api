package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.ApiClientService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * Autenticação por chave de API (Authorization: Bearer lg_…), sem sessão nem cookie.
 * Saúde, OpenAPI e Swagger UI são públicos. Exigem escopo admin: chaves de API, conciliação, limites, bloqueio e
 * lançamento manual/estorno (movimentar conta de cliente fora de /v1/transfers furaria limites e idempotência).
 * Rotas admin só de leitura casam por caminho, sem método, para HEAD/OPTIONS não escaparem da regra.
 */
@Configuration
class SecurityConfig {

    static final String ADMIN = "SCOPE_admin";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, ApiClientService clients) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, exception) -> problem(response, 401,
            "unauthorized", "envie uma chave de API válida em Authorization: Bearer lg_…");
        AccessDeniedHandler forbidden = (request, response, exception) -> problem(response, 403,
            "scope_required", "esta operação exige uma chave com escopo admin");

        http
            .csrf(csrf -> csrf.disable())
            .httpBasic(basic -> basic.disable())
            .formLogin(form -> form.disable())
            .logout(logout -> logout.disable())
            .requestCache(cache -> cache.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/error", "/actuator/health", "/actuator/health/**", "/actuator/info",
                    "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                .requestMatchers("/v1/reconciliation", "/v1/accounts/*/block", "/v1/accounts/*/unblock",
                    "/v1/entries/*/reversal", "/v1/api-keys", "/v1/api-keys/**").hasAuthority(ADMIN)
                .requestMatchers(HttpMethod.PUT, "/v1/accounts/*/limits").hasAuthority(ADMIN)
                .requestMatchers(HttpMethod.POST, "/v1/entries").hasAuthority(ADMIN)
                .anyRequest().authenticated())
            .addFilterBefore(new ApiKeyAuthenticationFilter(clients, unauthorized), AuthorizationFilter.class)
            .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden));
        return http.build();
    }

    /** Mesmo formato RFC 9457 dos demais erros da API. */
    static void problem(HttpServletResponse response, int status, String code, String detail) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/problem+json");
        if (status == 401) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        response.getWriter().write("""
            {"type":"about:blank","title":"%s","status":%d,"detail":"%s","code":"%s"}"""
            .formatted(code.replace('_', ' '), status, detail, code));
    }
}
