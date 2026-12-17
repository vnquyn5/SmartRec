package com.example.smartrec.security;

import com.example.smartrec.config.SttProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Chọn quota theo tuyến và thông tin xác thực. Controller và service vẫn kiểm tra quyền thực hiện nghiệp vụ.
 */
public final class RateLimitPolicy {

    // Chỉ các tuyến upload và phương thức HTTP được liệt kê mới đủ điều kiện dùng quota riêng.
    private static final List<PathPattern> UPLOAD_POSTS = paths("/upload/check-duplicate", "/upload/presign",
            "/upload/prepare", "/upload/complete", "/upload/discard", "/upload/init", "/upload/chunk",
            "/upload/merge", "/upload/pause", "/upload/resume", "/upload/cancel", "/meetings/upload");
    private static final PathPattern UPLOAD_STATUS = pattern("/upload/status");
    // Yêu cầu UUID trên tuyến đọc job để các tuyến tĩnh như /jobs/dlq dùng quota chung.
    private static final PathPattern WORKER_JOB_STATUS = pattern(
            "/jobs/{id:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}}");
    private static final List<PathPattern> WORKER_TRIMMED_TOKEN = paths(
            "/jobs/{id}/callback", "/jobs/{id}/heartbeat", "/internal/jobs/{id}/ai-result");
    private static final List<PathPattern> WORKER_EXACT_TOKEN = paths(
            "/internal/ai-usage", "/internal/artifacts/register", "/meetings/{id}/slides/metadata");
    private static final PathPattern STT_CALLBACK = pattern("/internal/stt/callback");

    // Mức mặc định; Spring inject cấu hình app.rate-limit.general-per-minute vào policy.
    static final Quota GENERAL = new Quota(25);
    static final Quota DEFAULT_CORS_PREFLIGHT = new Quota(25);

    private final JwtAuthenticationFilter jwtFilter;
    private final SttProperties sttProperties;
    private final String workerToken;
    private final Quota general;
    private final Quota corsPreflight;
    private final Quota upload;
    private final Quota worker;

    public RateLimitPolicy(JwtAuthenticationFilter jwtFilter, SttProperties sttProperties, String workerToken,
            int generalCapacity, int corsPreflightCapacity, int uploadCapacity, int workerCapacity) {
        if (generalCapacity < 1 || corsPreflightCapacity < 1 || uploadCapacity < 1 || workerCapacity < 1) {
            throw new IllegalArgumentException("Rate limit capacities must be positive");
        }
        this.jwtFilter = jwtFilter;
        this.sttProperties = sttProperties;
        this.workerToken = workerToken;
        this.general = new Quota(generalCapacity);
        this.corsPreflight = new Quota(corsPreflightCapacity);
        this.upload = new Quota(uploadCapacity);
        this.worker = new Quota(workerCapacity);
    }

    Quota corsPreflightQuota() {
        return corsPreflight;
    }

    Quota select(HttpServletRequest request) {
        // So khớp đường dẫn bên trong ứng dụng, bỏ phần context path như /api/v1.
        PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
        String method = request.getMethod();
        boolean post = "POST".equals(method);
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        boolean uploadRequest = (post && matches(UPLOAD_POSTS, path)) || (read && UPLOAD_STATUS.matches(path));
        // Yêu cầu JWT owner hợp lệ; Guest và token sai dùng quota chung.
        if (uploadRequest && jwtFilter.prepareVerifiedOwner(request)) {
            return upload;
        }
        if (hasWorkerCredential(request.getHeader("X-Internal-Token"), path, post, read)) {
            return worker;
        }
        // Áp dụng cho request thường và preflight không hợp lệ/không được phép.
        return general;
    }

    private boolean hasWorkerCredential(String presented, PathContainer path, boolean post, boolean read) {
        if (presented == null || presented.isBlank()) {
            return false;
        }
        // Dùng cùng nguồn token và quy tắc khoảng trắng với controller của từng tuyến.
        if (read && WORKER_JOB_STATUS.matches(path)) {
            return tokenMatches(presented.trim(), workerToken);
        }
        if (!post) {
            return false;
        }
        if (STT_CALLBACK.matches(path)) {
            // Callback STT đọc token từ cấu hình AI Engine của STT.
            return sttProperties != null && tokenMatches(presented, sttProperties.getAiEngine().getInternalToken());
        }
        if (matches(WORKER_TRIMMED_TOKEN, path)) {
            return tokenMatches(presented.trim(), workerToken);
        }
        return matches(WORKER_EXACT_TOKEN, path) && tokenMatches(presented, workerToken);
    }

    private static boolean tokenMatches(String presented, String expected) {
        // Token cấu hình rỗng không cấp quota riêng. So sánh byte bằng MessageDigest.isEqual.
        return expected != null && !expected.isBlank() && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean matches(List<PathPattern> patterns, PathContainer path) {
        return patterns.stream().anyMatch(pattern -> pattern.matches(path));
    }

    private static List<PathPattern> paths(String... patterns) {
        return Arrays.stream(patterns).map(RateLimitPolicy::pattern).toList();
    }

    private static PathPattern pattern(String path) {
        return PathPatternParser.defaultInstance.parse(path);
    }

    // Mỗi nhóm là một phần của khóa bucket, kể cả khi cấu hình hai nhóm có cùng dung lượng.
    static final class Quota {
        final int capacity;

        private Quota(int capacity) {
            this.capacity = capacity;
        }
    }
}
