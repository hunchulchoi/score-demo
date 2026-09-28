package com.wishket.scoredemo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * 데모 인증: 세션 기반 로그인. buyer-a/b는 BUYER, operator는 OPERATOR.
 * client-supplied buyerId는 절대 신뢰하지 않고 SecurityContext의 principal만 쓴다.
 * CSRF는 비활성 — 세션 쿠키 SameSite=Strict + 로컬 데모 API 전제(M3 운영 문서에 명시).
 */
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(SecurityConfig.DemoAccounts.class)
public class SecurityConfig {

    @ConfigurationProperties(prefix = "score.demo")
    public record DemoAccounts(
            String buyerAPassword,
            String buyerBPassword,
            String operatorPassword) {}

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http,
                                    SecurityContextRepository contextRepository)
            throws Exception {
        return http
                // CSRF: SameSite=Strict 쿠키 + cross-site 상태변경 요청 차단 필터로 완화.
                // (공유 사이트 도메인 배포/M4에서는 정식 CSRF 토큰으로 교체 필요)
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .addFilterBefore((req, res, chain) -> {
                    var r = (jakarta.servlet.http.HttpServletRequest) req;
                    var w = (jakarta.servlet.http.HttpServletResponse) res;
                    String fetchSite = r.getHeader("Sec-Fetch-Site");
                    if (r.getDispatcherType() == jakarta.servlet.DispatcherType.REQUEST
                            && "cross-site".equalsIgnoreCase(fetchSite)
                            && !"GET".equalsIgnoreCase(r.getMethod())
                            && !"HEAD".equalsIgnoreCase(r.getMethod())) {
                        // sendError는 /error 재디스패치 → 인가 재평가를 유발하므로 직접 응답
                        w.setStatus(HttpStatus.FORBIDDEN.value());
                        return;
                    }
                    chain.doFilter(req, res);
                }, org.springframework.security.web.authentication
                        .UsernamePasswordAuthenticationFilter.class)
                .securityContext(sc -> sc.securityContextRepository(contextRepository))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/auth/login", "/actuator/health",
                                "/actuator/health/**", "/actuator/info").permitAll()
                        // 시연 화면 정적 파일은 공개. Cafe24 데모 조회만 별도로 허용
                        .requestMatchers("/", "/index.html", "/app.js",
                                "/style.css", "/logo.svg", "/favicon.svg",
                                "/favicon.ico", "/cafe24.html",
                                "/cafe24-demo.js").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/demo/cafe24")
                                .permitAll()
                        // 로그아웃/me는 모든 인증 역할에 개방(OPERATOR도 로그아웃 가능)
                        // 카페24 OAuth 리다이렉트 — 인증 대신 단회용 state로 방어
                        // 카페24 웹훅 수신 — 세션 대신 resource.mall_id 검증
                        .requestMatchers("/oauth/cafe24/callback").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/cafe24/webhook/*")
                                .permitAll()
                        .requestMatchers("/api/auth/**", "/api/me").authenticated()
                        .requestMatchers("/api/admin/**").hasRole("OPERATOR")
                        .requestMatchers("/api/**").hasRole("BUYER")
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, e) ->
                                res.sendError(HttpStatus.UNAUTHORIZED.value()))
                        .accessDeniedHandler((req, res, e) ->
                                res.sendError(HttpStatus.FORBIDDEN.value())))
                .build();
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService userDetailsService(DemoAccounts accounts,
                                          PasswordEncoder encoder) {
        return new InMemoryUserDetailsManager(
                User.withUsername("buyer-a")
                        .password(encoder.encode(accounts.buyerAPassword()))
                        .roles("BUYER").build(),
                User.withUsername("buyer-b")
                        .password(encoder.encode(accounts.buyerBPassword()))
                        .roles("BUYER").build(),
                User.withUsername("operator")
                        .password(encoder.encode(accounts.operatorPassword()))
                        .roles("OPERATOR").build());
    }
}
