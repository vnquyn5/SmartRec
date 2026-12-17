package com.example.smartrec.config;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpHeaders;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import com.example.smartrec.security.JwtAuthenticationFilter;
import com.example.smartrec.security.RateLimitPolicy;
import com.example.smartrec.security.RateLimitingFilter;
import com.fasterxml.jackson.databind.ObjectMapper;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    @Value("${websocket.endpoint:/ws}")
    private String websocketEndpoint;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
    }

    @Bean 
    public PasswordEncoder PasswordEncoder(){
        return  new BCryptPasswordEncoder();

    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            @Qualifier("corsConfigurationSource") CorsConfigurationSource corsConfigurationSource,
            ObjectProvider<ObjectMapper> objectMappers, ObjectProvider<SttProperties> sttProperties,
            @Value("${smartrec.internal-token:}") String workerToken,
            @Value("${app.rate-limit.general-per-minute:25}") int generalCapacity,
            @Value("${app.rate-limit.cors-preflight-per-minute:25}") int corsPreflightCapacity,
            @Value("${app.rate-limit.upload-per-minute:600}") int uploadCapacity,
            @Value("${app.rate-limit.worker-per-minute:300}") int workerCapacity) throws Exception {
        var policy = new RateLimitPolicy(jwtAuthenticationFilter, sttProperties.getIfAvailable(),
                workerToken, generalCapacity, corsPreflightCapacity, uploadCapacity, workerCapacity);
        // Tạo filter tại đây để chỉ đăng ký trong Spring Security chain.
        var rateLimitingFilter = new RateLimitingFilter(
                objectMappers.getIfAvailable(() -> Jackson2ObjectMapperBuilder.json().build()),
                corsConfigurationSource, policy);
        http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.configurationSource(corsConfigurationSource))
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/auth/register","/api/auth/login","/api/auth/google","/api/auth/refresh-token").permitAll()
                // Chỉ lộ trạng thái liveness/readiness tổng hợp cho reverse proxy và container probes.
                .requestMatchers(HttpMethod.GET, "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                // Permit the transport handshake; STOMP CONNECT, SEND, and private subscriptions are checked separately.
                .requestMatchers(websocketEndpoint, websocketEndpoint + "/**").permitAll()
                // Guest bỏ qua JWT duy nhất trên share routes; các API meeting vẫn yêu cầu đăng nhập.
                .requestMatchers("/public/share/**").permitAll()
                .requestMatchers(HttpMethod.GET, "/jobs/*/snapshot").authenticated()
                .requestMatchers("/jobs/*/callback").permitAll()
                .requestMatchers(HttpMethod.POST, "/internal/jobs/*/ai-result").permitAll()
                .requestMatchers(HttpMethod.POST, "/internal/artifacts/register").permitAll()
                .requestMatchers(HttpMethod.POST, "/internal/stt/callback").permitAll()
                .requestMatchers(HttpMethod.POST, "/internal/ai-usage").permitAll()
                .requestMatchers(HttpMethod.POST, "/jobs/*/heartbeat").permitAll()
                .requestMatchers(HttpMethod.GET, "/jobs/dlq").authenticated()
                .requestMatchers(HttpMethod.GET, "/jobs/*").permitAll()
                // Governance authority is not part of the persisted authentication contract yet.
                // Keep both registry reads and management mutations fail-closed until Security WP.
                .requestMatchers("/admin/models", "/admin/models/**").denyAll()
                .requestMatchers("/admin/prompts", "/admin/prompts/**").denyAll()
                // Storage Admin remains denyAll from WP-01B.
                .requestMatchers("/admin/storage", "/admin/storage/**").denyAll()
                .requestMatchers(HttpMethod.POST, "/meetings/*/slides/metadata").permitAll()
                .requestMatchers(HttpMethod.GET, "/meetings/files/access").permitAll()
                .requestMatchers("/meetings/upload").authenticated()
                .requestMatchers("/meetings", "/meetings/**").authenticated()
                .requestMatchers("/folders", "/folders/**").authenticated()
                .requestMatchers("/upload/check-duplicate").authenticated()
                .requestMatchers("/upload/presign").authenticated()
                .requestMatchers("/upload/prepare").authenticated()
                .requestMatchers("/upload/complete").authenticated()
                .requestMatchers("/upload/discard").authenticated()
                .requestMatchers("/upload/init").authenticated()
                .requestMatchers("/upload/chunk").authenticated()
                .requestMatchers("/upload/merge").authenticated()
                .requestMatchers("/upload/pause").authenticated()
                .requestMatchers("/upload/resume").authenticated()
                .requestMatchers("/upload/cancel").authenticated()
                .requestMatchers("/jobs", "/jobs/**").authenticated()
                .requestMatchers("/api/user/me","/api/user/change-password").permitAll()
                .anyRequest().authenticated()
            )
            // Giới hạn preflight riêng trước CORS; request thường vẫn qua quota trước JWT và authorization.
            .addFilterBefore(rateLimitingFilter, CorsFilter.class)
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        
        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${app.cors.allowed-origins}") List<String> allowedOrigins) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(allowedOrigins);
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        // Browser cần header này để gửi grant passcode sau khi verify thành công.
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "Origin", "X-Request-Id", "X-Internal-Token", "X-Share-Access-Token"));
        // Cho frontend khác origin đọc thời điểm có thể thử lại sau 429.
        configuration.setExposedHeaders(List.of(
                HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.RETRY_AFTER));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(60L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        CorsConfiguration uploadConfiguration = new CorsConfiguration(configuration);
        source.registerCorsConfiguration("/upload/**", uploadConfiguration);
        source.registerCorsConfiguration("/meetings/upload", uploadConfiguration);
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
