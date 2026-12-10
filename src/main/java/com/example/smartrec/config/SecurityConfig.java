package com.example.smartrec.config;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.http.HttpMethod;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.example.smartrec.security.JwtAuthenticationFilter;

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
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .cors(org.springframework.security.config.Customizer.withDefaults())
            .formLogin(form -> form.disable())
            .httpBasic(basic -> basic.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/auth/register","/api/auth/login","/api/auth/google","/api/auth/refresh-token").permitAll()
                // Permit the transport handshake; STOMP CONNECT, SEND, and private subscriptions are checked separately.
                .requestMatchers(websocketEndpoint, websocketEndpoint + "/**").permitAll()
                // Guest bỏ qua JWT duy nhất trên share routes; các API meeting vẫn yêu cầu đăng nhập.
                .requestMatchers("/public/share/**").permitAll()
                .requestMatchers(HttpMethod.GET, "/jobs/*/snapshot").authenticated()
                .requestMatchers("/jobs/*/callback").permitAll()
                .requestMatchers(HttpMethod.POST, "/internal/jobs/*/ai-result").permitAll()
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
        configuration.setExposedHeaders(List.of("Authorization", "Content-Disposition"));
        configuration.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
