package com.couponrush.global.config;

import com.couponrush.auth.internal.InternalApiProperties;
import com.couponrush.auth.internal.InternalServiceAuthenticationFilter;
import com.couponrush.auth.jwt.JsonAccessDeniedHandler;
import com.couponrush.auth.jwt.JsonAuthenticationEntryPoint;
import com.couponrush.auth.jwt.JwtAuthenticationFilter;
import com.couponrush.auth.jwt.JwtTokenProvider;
import com.couponrush.auth.oauth2.CustomOAuth2UserService;
import com.couponrush.auth.oauth2.OAuth2LoginFailureHandler;
import com.couponrush.auth.oauth2.OAuth2LoginSuccessHandler;
import com.couponrush.auth.token.AccessTokenBlacklist;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * - 기본은 '전부 인증 필요'. 공개 경로만 명시적으로 연다 (실수로 열리는 API 방지)
 * - JWT 기반이라 세션/CSRF/폼로그인은 끈다
 *   (OAuth2 인가 요청의 state 보관에만 세션을 잠깐 쓰고, 성공 핸들러에서 정리한다.
 *    refresh/logout 의 쿠키는 SameSite=Strict 로 CSRF 를 막는다)
 * - 로그인 진입: GET /oauth2/authorization/{kakao|naver|google}
 * - 보호된 API: Authorization: Bearer {access token} → JwtAuthenticationFilter 가 검증
 * - 서비스 간 내부 API(/internal/**): X-Internal-Token → InternalServiceAuthenticationFilter (사용자 JWT 로는 403)
 */
@Configuration
public class SecurityConfig {

    private final CustomOAuth2UserService customOAuth2UserService;
    private final OAuth2LoginSuccessHandler successHandler;
    private final OAuth2LoginFailureHandler failureHandler;
    private final JsonAuthenticationEntryPoint authenticationEntryPoint;
    private final JwtTokenProvider jwtTokenProvider;
    private final AccessTokenBlacklist accessTokenBlacklist;
    private final JsonAccessDeniedHandler accessDeniedHandler;
    private final InternalApiProperties internalApiProperties;

    public SecurityConfig(CustomOAuth2UserService customOAuth2UserService,
                          OAuth2LoginSuccessHandler successHandler,
                          OAuth2LoginFailureHandler failureHandler,
                          JsonAuthenticationEntryPoint authenticationEntryPoint,
                          JwtTokenProvider jwtTokenProvider,
                          AccessTokenBlacklist accessTokenBlacklist,
                          JsonAccessDeniedHandler accessDeniedHandler,
                          InternalApiProperties internalApiProperties) {
        this.customOAuth2UserService = customOAuth2UserService;
        this.successHandler = successHandler;
        this.failureHandler = failureHandler;
        this.authenticationEntryPoint = authenticationEntryPoint;
        this.jwtTokenProvider = jwtTokenProvider;
        this.accessTokenBlacklist = accessTokenBlacklist;
        this.accessDeniedHandler = accessDeniedHandler;
        this.internalApiProperties = internalApiProperties;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // actuator (10-1): 이 보안 설정은 서비스 포트 8080 과 관리 포트 9080 모두에 걸린다.
                        //   /actuator/health·/actuator/prometheus 는 관리 포트에만 있다 — 서비스 포트로 오면 열어 줘도 404.
                        //   관리 포트는 밖(게이트웨이·Service)에 연결되지 않아서 인증 대신 "닿을 수 있는 곳"으로 막는다
                        //   (Prometheus 는 토큰을 들고 오지 않는다).
                        //   /livez·/readyz 는 서비스 포트의 Kubernetes probe 용 — 상태(UP/DOWN)만 나간다
                        .requestMatchers("/actuator/health/**", "/actuator/prometheus", "/livez", "/readyz").permitAll()
                        // access token 이 만료된 상태에서 호출하는 API 라 인증 없이 허용 (refresh token 쿠키로 검증)
                        .requestMatchers(HttpMethod.POST, "/api/auth/refresh").permitAll()
                        // 쿠폰 정보(남은 수량)는 로그인 전에도 이벤트 페이지에서 볼 수 있게 공개
                        .requestMatchers(HttpMethod.GET, "/api/coupons", "/api/coupons/*").permitAll()
                        // 자연어 검색도 목록처럼 공개 (한도는 회원별 / 비로그인 IP별, LLM 을 못 쓰면 키워드 검색)
                        .requestMatchers(HttpMethod.POST, "/api/coupons/search").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/coupons/search/*").permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        // 서비스 간 호출 전용. 사용자(USER/ADMIN)는 들어올 수 없다 — 경로로 받은 사용자 ID 를 그대로 믿는 API 라서
                        .requestMatchers("/internal/**").hasRole(InternalServiceAuthenticationFilter.ROLE)
                        .anyRequest().authenticated())
                .oauth2Login(oauth2 -> oauth2
                        .userInfoEndpoint(userInfo -> userInfo.userService(customOAuth2UserService))
                        .successHandler(successHandler)
                        .failureHandler(failureHandler))
                .addFilterBefore(new JwtAuthenticationFilter(jwtTokenProvider, accessTokenBlacklist),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new InternalServiceAuthenticationFilter(internalApiProperties), JwtAuthenticationFilter.class)
                // API 서버이므로 미인증 요청은 로그인 페이지 리다이렉트(302)가 아니라 401 JSON 으로 응답
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .build();
    }
}
