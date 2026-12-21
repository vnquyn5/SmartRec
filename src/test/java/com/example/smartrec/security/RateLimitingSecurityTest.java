package com.example.smartrec.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.smartrec.config.SecurityConfig;
import com.example.smartrec.controller.AuthController;
import com.example.smartrec.controller.JobController;
import com.example.smartrec.controller.UploadController;
import com.example.smartrec.controller.UserController;
import com.example.smartrec.entity.User;
import com.example.smartrec.model.dto.AuthResponse;
import com.example.smartrec.model.dto.GoogleLoginRequest;
import com.example.smartrec.model.dto.LoginResponse;
import com.example.smartrec.model.dto.UserAuthResponse;
import com.example.smartrec.model.dto.UserProfileReponse;
import com.example.smartrec.repository.PublicShareLinkRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.AuthService;
import com.example.smartrec.service.FileService;
import com.example.smartrec.service.JobService;
import com.example.smartrec.service.UploadService;
import com.example.smartrec.service.UserService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.filter.CorsFilter;

/**
 * Chạy qua Security chain, JWT filter và controller thật. Service và repository được giả lập.
 */
@WebMvcTest(controllers = {AuthController.class, UserController.class, UploadController.class, JobController.class}, properties = {
        "app.cors.allowed-origins=" + RateLimitingSecurityTest.ORIGIN,
        "jwt.secret=" + RateLimitingSecurityTest.TEST_SIGNING_KEY,
        "smartrec.internal-token=" + RateLimitingSecurityTest.TEST_WORKER_TOKEN,
        "app.rate-limit.general-per-minute=25",
        "app.rate-limit.upload-per-minute=12", "app.rate-limit.worker-per-minute=12"
})
@Import({SecurityConfig.class, JwtService.class})
@MockBean({PublicShareLinkRepository.class, FileService.class})
class RateLimitingSecurityTest {

    static final String ORIGIN = "https://frontend.example.test";
    static final String TEST_SIGNING_KEY = "smartrec-test-only-rate-limiter-key-000";
    static final String TEST_WORKER_TOKEN = "test-only-worker-credential";
    private static final String EMAIL = "user@example.com";

    @Autowired private MockMvc mvc;
    @Autowired private FilterChainProxy security;
    @Autowired private ApplicationContext context;
    @MockBean private AuthService authService;
    @MockBean private UserService userService;
    @MockBean private UploadService uploadService;
    @MockBean private JobService jobService;
    @MockBean private UserRepository userRepository;

    @Test
    void registersTheLimiterOnceBeforeCorsJwtAndAuthorization() {
        var filters = security.getFilters("/api/auth/login");
        assertThat(filters.stream().filter(RateLimitingFilter.class::isInstance)).hasSize(1);
        assertThat(context.getBeansOfType(RateLimitingFilter.class)).isEmpty();
        assertThat(filters.stream().<Class<?>>map(Object::getClass).toList())
                .containsSubsequence(RateLimitingFilter.class, CorsFilter.class,
                        JwtAuthenticationFilter.class, AuthorizationFilter.class);
    }

    @Test
    void onlyStatusOnlyLivenessAndReadinessProbesAreAnonymous() throws Exception {
        mvc.perform(get("/actuator/health/liveness").with(ip("192.0.2.5")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/actuator/health/readiness").with(ip("192.0.2.6")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/actuator/health").with(ip("192.0.2.7")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/actuator/health/readiness").with(ip("192.0.2.8")))
                .andExpect(status().isForbidden());
    }

    @Test
    void capsPublicLoginAndIgnoresChangingForwardedHeadersFromDirectClients() throws Exception {
        when(authService.login(any())).thenReturn(LoginResponse.builder().email(EMAIL).build());
        for (int i = 1; i <= 25; i++) {
            mvc.perform(post("/api/auth/login").with(ip("192.0.2.10"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"email":"user@example.com","passWord":"TestFixture!"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.email").value(EMAIL));
        }

        mvc.perform(post("/api/auth/login").with(ip("192.0.2.10"))
                        .header("X-Forwarded-For", "198.51.100.12, 198.51.100.13")
                        .header("X-Real-IP", "198.51.100.14")
                        .header("Forwarded", "for=198.51.100.15")
                        .header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, containsString("Retry-After")))
                .andExpect(jsonPath("$.code").value("TOO_MANY_REQUESTS"))
                .andExpect(jsonPath("$.message").value("Bạn đã vượt quá giới hạn request. Vui lòng thử lại sau."))
                .andExpect(jsonPath("$.detail").isEmpty())
                .andExpect(jsonPath("$.timestamp").exists())
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.exception").doesNotExist())
                .andExpect(jsonPath("$.path").doesNotExist());
        verify(authService, times(25)).login(any());

        mvc.perform(post("/api/auth/register").with(ip("192.0.2.11"))
                        .header("X-Forwarded-For", "192.0.2.10")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email":"user@example.com","phone":"0901234567",
                                 "passWord":"TestFixture!","full_name":"Test User"}
                                """))
                .andExpect(status().isCreated());
        verify(authService).register(any());
        verifyNoMoreInteractions(authService);
    }

    @Test
    void googleLoginUsesTheFullApiContextPathAndReturnsSmartRecSession() throws Exception {
        UUID userId = UUID.fromString("be21be21-be21-4be2-8be2-be21be21be21");
        when(authService.googleLogin(any())).thenReturn(AuthResponse.builder()
                .message("Google login success")
                .status("SUCCESS")
                .accessToken("smartrec-access-token")
                .refreshToken("smartrec-refresh-token")
                .tokenType("Bearer")
                .expiresIn(86_400)
                .user(UserAuthResponse.builder()
                        .id(userId)
                        .email(EMAIL)
                        .fullName("SmartRec User")
                        .build())
                .build());

        mvc.perform(post("/api/v1/api/auth/google").contextPath("/api/v1").with(ip("192.0.2.12"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"idToken":"verified-google-id-token"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.accessToken").value("smartrec-access-token"))
                .andExpect(jsonPath("$.refreshToken").value("smartrec-refresh-token"))
                .andExpect(jsonPath("$.user.id").value(userId.toString()))
                .andExpect(jsonPath("$.user.email").value(EMAIL));

        verify(authService).googleLogin(org.mockito.ArgumentMatchers.argThat(
                (GoogleLoginRequest request) -> "verified-google-id-token".equals(request.getIdToken())));
    }

    @Test
    void allowedCorsPreflightsUseSeparateBoundedQuotaWithoutDrainingGeneral() throws Exception {
        String ip = "192.0.2.20";
        for (int i = 0; i < 25; i++) {
            mvc.perform(options("/api/user/me").with(ip(ip))
                            .header(HttpHeaders.ORIGIN, ORIGIN)
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,x-request-id"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN))
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, containsString("GET")))
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS, containsString("x-request-id")))
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_MAX_AGE, "60"));
        }
        mvc.perform(options("/api/user/me").with(ip(ip))
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,x-request-id"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN))
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, containsString("Retry-After")));

        // Valid preflights and ordinary requests use independent 25/minute buckets.
        for (int i = 0; i < 25; i++) {
            mvc.perform(get("/upload/status").with(ip(ip))).andExpect(status().isForbidden());
        }
        mvc.perform(get("/upload/status").with(ip(ip)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void disallowedCorsPreflightDoesNotUseDedicatedQuota() throws Exception {
        String ip = "192.0.2.21";
        for (int i = 0; i < 25; i++) {
            mvc.perform(get("/upload/status").with(ip(ip))).andExpect(status().isForbidden());
        }

        mvc.perform(options("/upload/chunk").with(ip(ip))
                        .header(HttpHeaders.ORIGIN, "https://not-allowed.example.test")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void authenticationAndAuthorizationErrorsKeepCorsHeaders() throws Exception {
        String ip = "192.0.2.22";
        mvc.perform(get("/upload/status").with(ip(ip)).header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN));

        mvc.perform(get("/upload/status").with(ip(ip))
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer malformed"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN));

        mvc.perform(get("/api/user/me").with(ip(ip)).header(HttpHeaders.ORIGIN, ORIGIN))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN));
        mvc.perform(put("/api/user/change-password").with(ip(ip))
                        .header(HttpHeaders.ORIGIN, ORIGIN)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN));
    }

    @Test
    void verifiedOwnersUseTheirOwnUploadQuotaWithoutReauthenticating() throws Exception {
        String authorization = ownerAuthorization();
        when(userService.getMyProfile()).thenReturn(UserProfileReponse.builder().email(EMAIL).build());
        mvc.perform(get("/api/user/me").with(ip("192.0.2.30")).header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(EMAIL));

        for (int i = 0; i < 25; i++) {
            mvc.perform(post("/upload/init").with(ip("192.0.2.31")).header(HttpHeaders.AUTHORIZATION, "Bearer malformed"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/upload/init").with(ip("192.0.2.31")).header(HttpHeaders.AUTHORIZATION, "Bearer malformed"))
                .andExpect(status().isTooManyRequests());
        mvc.perform(post("/upload/init").with(ip("192.0.2.31")).header(HttpHeaders.AUTHORIZATION, ownerToken(1L)))
                .andExpect(status().isTooManyRequests());

        // Quota chung trên cùng IP đã cạn. JWT hợp lệ vẫn được dùng quota upload riêng của test.
        for (int chunkIndex = 0; chunkIndex < 13; chunkIndex++) {
            mvc.perform(multipart("/upload/chunk").file(new MockMultipartFile("file", new byte[]{1}))
                            .param("uploadSessionId", "test-session").param("checksumMD5", "test-checksum")
                            .param("chunkIndex", Integer.toString(chunkIndex))
                            .with(ip("192.0.2.31")).header(HttpHeaders.AUTHORIZATION, authorization))
                    .andExpect(status().is(chunkIndex < 12 ? 200 : 429));
        }
        verify(uploadService, times(12)).uploadChunk(any());
        verifyNoMoreInteractions(uploadService);
        verify(userRepository, times(15)).findByEmail(EMAIL);
    }

    @Test
    void verifiedWorkerUsesItsOwnQuotaAndWrongTokensUseTheGeneralQuota() throws Exception {
        UUID jobId = UUID.randomUUID();
        UUID executionId = UUID.randomUUID();
        String job = "/jobs/" + jobId;
        String heartbeat = job + "/heartbeat";
        String callback = job + "/callback";
        String ip = "192.0.2.40";
        for (int i = 0; i < 25; i++) {
            mvc.perform(post(heartbeat).with(ip(ip)).header("X-Execution-Id", executionId)
                            .header("X-Internal-Token", "invalid-test-token"))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post(heartbeat).with(ip(ip)).header("X-Execution-Id", executionId))
                .andExpect(status().isTooManyRequests());
        mvc.perform(get("/actuator/health").with(ip(ip)).header("X-Internal-Token", TEST_WORKER_TOKEN))
                .andExpect(status().isTooManyRequests());

        // Đọc job, heartbeat và callback chia sẻ một quota worker khi token hợp lệ.
        mvc.perform(get(job).with(ip(ip)).header("X-Internal-Token", TEST_WORKER_TOKEN))
                .andExpect(status().isOk());
        for (int i = 0; i < 5; i++) {
            mvc.perform(post(heartbeat).with(ip(ip)).header("X-Execution-Id", executionId)
                            .header("X-Internal-Token", TEST_WORKER_TOKEN))
                    .andExpect(status().isOk());
        }
        for (int i = 0; i < 7; i++) {
            mvc.perform(post(callback).with(ip(ip)).header("X-Execution-Id", executionId)
                            .header("X-Internal-Token", TEST_WORKER_TOKEN)
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().is(i < 6 ? 200 : 429));
        }
        verify(jobService).getJob(jobId);
        verify(jobService, times(5)).workerHeartbeat(jobId, executionId);
        verify(jobService, times(6)).handleWorkerCallback(eq(jobId), any());
        verifyNoMoreInteractions(jobService);
    }

    private String ownerAuthorization() {
        User user = new User();
        user.setToken_version(0L);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        return ownerToken(0L);
    }

    private String ownerToken(long version) {
        return "Bearer " + Jwts.builder().setSubject(EMAIL).claim("tokenVersion", version)
                .claim("roles", List.of("ROLE_USER"))
                .setExpiration(Date.from(Instant.now().plusSeconds(120)))
                .signWith(Keys.hmacShaKeyFor(TEST_SIGNING_KEY.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static RequestPostProcessor ip(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }
}
