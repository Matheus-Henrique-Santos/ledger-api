package com.matheushenrique.ledger.api;

import com.matheushenrique.ledger.application.ApiClientService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Autenticação por chave de API (Authorization: Bearer lg_…), sem sessão nem cookie.
 * Saúde, OpenAPI e Swagger UI são públicos. Exigem escopo admin: chaves de API, conciliação, limites, bloqueio e
 * lançamento manual/estorno (movimentar conta de cliente fora de /v1/transfers furaria limites e idempotência).
 * Rotas admin só de leitura casam por caminho, sem método, para HEAD/OPTIONS não escaparem da regra.
 * A porta de gestão (profile metrics: /actuator/prometheus) não pede chave: é interna, como o METRICS_ADDR dos
 * outros serviços, e só é aberta quando é mesmo outra porta, nunca na da API. Nela só saúde, info e Prometheus
 * passam: se alguém expuser env, heapdump ou loggers por variável de ambiente, continuam fechados.
 */
@Configuration
class SecurityConfig {

    static final String ADMIN = "SCOPE_admin";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, ApiClientService clients, Environment env) throws Exception {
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
                .requestMatchers(managementEndpoint(env)).permitAll()
                .requestMatchers(managementPort(env)).denyAll()
                .requestMatchers("/livez", "/readyz", "/error", "/actuator/health", "/actuator/health/**",
                    "/actuator/info",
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

    /**
     * Pedido que chegou na porta de gestão. As portas são lidas na hora (local.*.port), porque com porta 0 só se
     * conhecem depois de o servidor subir. Mesma porta da API (sem o profile metrics) nunca casa.
     */
    static RequestMatcher managementPort(Environment env) {
        return request -> {
            Integer management = env.getProperty("local.management.port", Integer.class);
            Integer server = env.getProperty("local.server.port", Integer.class);
            return management != null && management > 0 && !management.equals(server)
                && request.getLocalPort() == management;
        };
    }

    /** Saúde, info ou Prometheus chegando pela porta de gestão. */
    static RequestMatcher managementEndpoint(Environment env) {
        RequestMatcher port = managementPort(env);
        return request -> {
            String path = request.getRequestURI();
            return port.matches(request) && (path.equals("/actuator/prometheus") || path.equals("/actuator/info")
                || path.equals("/actuator/health") || path.startsWith("/actuator/health/"));
        };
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
