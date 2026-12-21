package com.example.smartrec.health;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.smartrec.config.SecurityConfig;
import com.example.smartrec.entity.User;
import com.example.smartrec.repository.PublicShareLinkRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.security.JwtAuthenticationFilter;
import com.example.smartrec.security.JwtService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import javax.sql.DataSource;

/** Kiểm tra bảo mật, trạng thái tổng hợp và cách endpoint health trả component status. */
@SpringBootTest(
        classes = HealthEndpointSecurityTest.HealthTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "server.servlet.context-path=/api/v1",
                "jwt.secret=smartrec-health-test-key-at-least-32-bytes",
                "minio.bucket-name=test-media",
                "minio.slide-bucket-name=test-slides",
                "app.cors.allowed-origins=http://localhost",
                "spring.sql.init.mode=never",
                "management.endpoints.web.exposure.include=health",
                "management.endpoint.health.probes.enabled=true",
                "management.endpoint.health.group.liveness.include=livenessState",
                "management.endpoint.health.group.readiness.include=readinessState,db,redis,minio",
                "management.endpoint.health.group.worker.include=workerControl",
                "management.endpoint.health.show-components=always",
                "management.endpoint.health.show-details=never",
                "management.endpoint.health.status.order=down,out-of-service,unknown,up",
                "management.endpoint.health.status.http-mapping.down=503",
                "management.endpoint.health.status.http-mapping.out-of-service=503",
                "management.endpoint.health.status.http-mapping.unknown=503",
                "management.endpoint.health.status.http-mapping.up=200",
                "management.health.diskspace.enabled=false",
                "management.health.ping.enabled=false",
                "management.health.redis.enabled=false"
        })
class HealthEndpointSecurityTest {

    private static final String EMAIL = "health-check@example.test";
    private static final String JWT_SECRET = "smartrec-health-test-key-at-least-32-bytes";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MinioClient minioClient;

    @Autowired
    private Connection databaseConnection;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        // Gắn Spring Security thật của ứng dụng vào MockMvc để kiểm tra JWT trên endpoint Actuator.
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .build();

        org.mockito.Mockito.reset(minioClient);
        org.mockito.Mockito.when(minioClient.bucketExists(org.mockito.ArgumentMatchers.any(BucketExistsArgs.class)))
                .thenReturn(true, true);
        org.mockito.Mockito.when(databaseConnection.isValid(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(true);

        User user = new User();
        user.setToken_version(0L);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
    }

    @Test
    void healthEndpointRequiresAuthentication() throws Exception {
        // Endpoint health vẫn tuân theo quy tắc anyRequest().authenticated() hiện có của ứng dụng.
        mockMvc.perform(get("/api/v1/actuator/health").contextPath("/api/v1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void livenessReadinessAndWorkerObservationHaveSeparateContracts() throws Exception {
        mockMvc.perform(get("/api/v1/actuator/health/liveness")
                        .contextPath("/api/v1")
                        .header("Authorization", "Bearer " + ownerToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/api/v1/actuator/health/readiness")
                        .contextPath("/api/v1")
                        .header("Authorization", "Bearer " + ownerToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.ai").doesNotExist());

        mockMvc.perform(get("/api/v1/actuator/health/worker")
                        .contextPath("/api/v1")
                        .header("Authorization", "Bearer " + ownerToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.workerControl.status").value("UP"));
    }

    @Test
    void workerObservationHealthGroupRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/actuator/health/worker").contextPath("/api/v1"))
                .andExpect(status().isForbidden());
    }

    @Test
    void authenticatedResponseShowsComponentStatusButNoDetails() throws Exception {
        // GPU UNKNOWN làm trạng thái tổng hợp UNKNOWN (HTTP 503), dù các thành phần giả lập đều UP.
        mockMvc.perform(get("/api/v1/actuator/health")
                        .contextPath("/api/v1")
                        .header("Authorization", "Bearer " + ownerToken()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.components.db.status").value("UP"))
                .andExpect(jsonPath("$.components.redis.status").value("UP"))
                .andExpect(jsonPath("$.components.minio.status").value("UP"))
                .andExpect(jsonPath("$.components.ai.status").value("UP"))
                .andExpect(jsonPath("$.components.gpu.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.components.gpu.details").doesNotExist())
                .andExpect(jsonPath("$.components.ping").doesNotExist());
    }

    @Test
    void downRequiredComponentSetsAggregateDownAndReturns503() throws Exception {
        // DOWN của DB được ưu tiên hơn UNKNOWN của GPU theo thứ tự trạng thái trong cấu hình.
        org.mockito.Mockito.when(databaseConnection.isValid(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(false);

        mockMvc.perform(get("/api/v1/actuator/health")
                        .contextPath("/api/v1")
                        .header("Authorization", "Bearer " + ownerToken()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"))
                .andExpect(jsonPath("$.components.db.status").value("DOWN"))
                .andExpect(jsonPath("$.components.gpu.status").value("UNKNOWN"));
    }

    private String ownerToken() {
        Date now = new Date();
        return Jwts.builder()
                .setSubject(EMAIL)
                .claim("tokenVersion", 0L)
                .claim("roles", List.of("ROLE_USER"))
                .setIssuedAt(now)
                .setExpiration(new Date(now.getTime() + 60_000))
                .signWith(Keys.hmacShaKeyFor(JWT_SECRET.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    // Tắt autoconfiguration cần hạ tầng thật; các bean giả lập bên dưới thay thế những dependency đó.
    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            JpaRepositoriesAutoConfiguration.class,
            RedisAutoConfiguration.class,
            RedisRepositoriesAutoConfiguration.class,
            UserDetailsServiceAutoConfiguration.class
    })
    @Import({SecurityConfig.class, JwtAuthenticationFilter.class, JwtService.class,
            MinioHealthIndicator.class, GpuHealthIndicator.class,
            TestHealthConfiguration.class})
    static class HealthTestApplication {
    }

    // Các dịch vụ ngoài tiến trình được giả lập để kiểm thử không cần DB, Redis, MinIO hoặc AI đang chạy.
    @TestConfiguration
    static class TestHealthConfiguration {

        @Bean
        UserRepository userRepository() {
            return org.mockito.Mockito.mock(UserRepository.class);
        }

        @Bean
        PublicShareLinkRepository publicShareLinkRepository() {
            return org.mockito.Mockito.mock(PublicShareLinkRepository.class);
        }

        @Bean
        Connection healthTestConnection() throws Exception {
            // Actuator dùng Connection.isValid() để xác định trạng thái DB; test có thể ép UP hoặc DOWN.
            Connection connection = org.mockito.Mockito.mock(Connection.class);
            DatabaseMetaData metadata = org.mockito.Mockito.mock(DatabaseMetaData.class);
            org.mockito.Mockito.when(connection.isValid(org.mockito.ArgumentMatchers.anyInt())).thenReturn(true);
            org.mockito.Mockito.when(connection.getMetaData()).thenReturn(metadata);
            org.mockito.Mockito.when(metadata.getDatabaseProductName()).thenReturn("PostgreSQL");
            return connection;
        }

        @Bean
        DataSource dataSource(Connection healthTestConnection) throws Exception {
            DataSource dataSource = org.mockito.Mockito.mock(DataSource.class);
            org.mockito.Mockito.when(dataSource.getConnection()).thenReturn(healthTestConnection);
            return dataSource;
        }

        @Bean("redisHealthIndicator")
        HealthIndicator redisHealthIndicator() {
            // Giả lập Redis UP để test tập trung vào cách endpoint tổng hợp trạng thái.
            return () -> Health.up().build();
        }

        @Bean("aiHealthIndicator")
        HealthIndicator aiHealthIndicator() {
            // Hợp đồng HTTP của AI được kiểm tra riêng trong AiServiceHealthIndicatorTest.
            return () -> Health.up().build();
        }

        @Bean("minioClient")
        MinioClient minioClient() {
            return org.mockito.Mockito.mock(MinioClient.class);
        }

        @Bean("workerControlHealthIndicator")
        HealthIndicator workerControlHealthIndicator() {
            // Worker endpoint HTTP/contract behavior is independently mocked in WorkerControlHealthIndicatorTest.
            return () -> Health.up().build();
        }
    }
}
