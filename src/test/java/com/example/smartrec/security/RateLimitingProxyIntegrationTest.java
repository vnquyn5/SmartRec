package com.example.smartrec.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.example.smartrec.config.SecurityConfig;
import com.example.smartrec.repository.UserRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Gửi HTTP qua Tomcat nhúng để kiểm tra cấu hình tin cậy proxy trên kết nối thực.
 */
class RateLimitingProxyIntegrationTest {

    @ParameterizedTest(name = "Trusted peer {0}, changed client receives {1}")
    @CsvSource({"127[.]0[.]0[.]1, 200", "192[.]0[.]2[.]99, 429"})
    void tomcatUsesForwardingOnlyForAnAllowlistedPeer(String internalProxies, int secondClientStatus)
            throws Exception {
        try (var context = new SpringApplicationBuilder(ProxyTestApplication.class).run(
                "--server.address=127.0.0.1", "--server.port=0", "--server.servlet.context-path=/api/v1",
                "--app.rate-limit.general-per-minute=10",
                "--app.cors.allowed-origins=https://frontend.example.test",
                "--server.forward-headers-strategy=native", "--server.tomcat.remoteip.remote-ip-header=X-Forwarded-For",
                "--server.tomcat.remoteip.internal-proxies=" + internalProxies,
                // This test isolates proxy handling; do not import production health groups whose
                // DB/Redis/MinIO/worker contributors are intentionally excluded below.
                "--management.endpoint.health.group.liveness.include=livenessState",
                "--management.endpoint.health.group.readiness.include=readinessState",
                "--management.endpoint.health.group.worker.include=livenessState")) {
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            URI route = URI.create("http://127.0.0.1:" + port + "/api/v1/public/share/rate-limit-test");
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

            // Đổi phần đầu của X-Forwarded-For nhưng giữ nguyên địa chỉ client do proxy chuyển tiếp.
            for (int i = 1; i <= 10; i++) {
                assertThat(request(client, route, "198.51.100." + i + ", 192.0.2.1")).isEqualTo(200);
            }
            assertThat(request(client, route, "198.51.100.11, 192.0.2.1")).isEqualTo(429);
            assertThat(request(client, route, "198.51.100.11, 192.0.2.2")).isEqualTo(secondClientStatus);
        }
    }

    private static int request(HttpClient client, URI route, String forwarded) throws Exception {
        var request = HttpRequest.newBuilder(route).timeout(Duration.ofSeconds(5))
                .header("X-Forwarded-For", forwarded).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            JpaRepositoriesAutoConfiguration.class, RedisAutoConfiguration.class,
            RedisRepositoriesAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @Import(SecurityConfig.class)
    static class ProxyTestApplication {

        @Bean
        JwtAuthenticationFilter jwtAuthenticationFilter() {
            return new JwtAuthenticationFilter(mock(JwtService.class), mock(UserRepository.class));
        }
        @Bean
        RouterFunction<ServerResponse> rateLimitCheck() {
            return RouterFunctions.route().GET("/public/share/rate-limit-test", request -> ServerResponse.ok().build())
                    .build();
        }
    }
}
