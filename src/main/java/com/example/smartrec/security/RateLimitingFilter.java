package com.example.smartrec.security;

import com.example.smartrec.exception.ErrorResponseDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.net.InetAddresses;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Function;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Giới hạn request theo địa chỉ IP và nhóm quota trong một tiến trình Java.
 * Mỗi bucket bắt đầu đầy, trừ một token cho mỗi request và nạp lại theo chu kỳ một phút.
 */
public final class RateLimitingFilter extends OncePerRequestFilter {

    private static final Duration REFILL_PERIOD = Duration.ofMinutes(1);
    // Hai phút không truy cập đủ để bucket đã được nạp đầy trước khi bị dọn.
    private static final long IDLE_TIMEOUT_NANOS = REFILL_PERIOD.multipliedBy(2).toNanos();
    private static final long NANOS_PER_SECOND = Duration.ofSeconds(1).toNanos();
    private static final int MAX_BUCKETS = 100_000;

    private final ObjectMapper objectMapper;
    private final CorsConfigurationSource corsConfigurationSource;
    private final Function<HttpServletRequest, RateLimitPolicy.Quota> selectQuota;
    private final RateLimitPolicy.Quota corsPreflightQuota;
    private final TimeMeter timeMeter;
    private final int maxBuckets;
    // Tham số true xếp bucket ít được truy cập gần đây nhất ở đầu bảng.
    private final LinkedHashMap<BucketKey, ClientBucket> buckets = new LinkedHashMap<>(16, 0.75f, true);

    private final DefaultCorsProcessor errorCorsProcessor = new DefaultCorsProcessor() {
        @Override
        protected void rejectRequest(ServerHttpResponse response) {
            // Giữ mã lỗi của rate limit. Origin bị từ chối sẽ không có header cho phép đọc response.
        }
    };

    public RateLimitingFilter(ObjectMapper objectMapper, CorsConfigurationSource corsConfigurationSource,
            RateLimitPolicy policy) {
        this(objectMapper, corsConfigurationSource, policy::select, policy.corsPreflightQuota(),
                TimeMeter.SYSTEM_NANOTIME, MAX_BUCKETS);
    }

    // Cho test điều khiển thời gian nạp token và số bucket mà không phải chờ đồng hồ thật.
    RateLimitingFilter(ObjectMapper objectMapper, CorsConfigurationSource corsConfigurationSource,
            Function<HttpServletRequest, RateLimitPolicy.Quota> selectQuota, TimeMeter timeMeter, int maxBuckets) {
        this(objectMapper, corsConfigurationSource, selectQuota, RateLimitPolicy.DEFAULT_CORS_PREFLIGHT,
                timeMeter, maxBuckets);
    }

    RateLimitingFilter(ObjectMapper objectMapper, CorsConfigurationSource corsConfigurationSource,
            Function<HttpServletRequest, RateLimitPolicy.Quota> selectQuota,
            RateLimitPolicy.Quota corsPreflightQuota, TimeMeter timeMeter, int maxBuckets) {
        this.objectMapper = objectMapper;
        this.corsConfigurationSource = corsConfigurationSource;
        this.selectQuota = selectQuota;
        this.corsPreflightQuota = corsPreflightQuota;
        this.timeMeter = timeMeter;
        this.maxBuckets = maxBuckets;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        // Chỉ preflight được CORS cho phép mới dùng bucket riêng; request thường và preflight sai vẫn dùng policy.
        var quota = isAllowedCorsPreflight(request) ? corsPreflightQuota : selectQuota.apply(request);
        ConsumptionProbe probe = consume(new BucketKey(clientIp(request), quota));
        if (probe == null) {
            writeError(request, response, HttpStatus.SERVICE_UNAVAILABLE, "Vui lòng thử lại sau.");
        } else if (probe.isConsumed()) {
            filterChain.doFilter(request, response);
        } else {
            // Làm tròn lên theo giây để client không thử lại trước lúc Bucket4j nạp token.
            long retryAfter = (probe.getNanosToWaitForRefill() + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND;
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter));
            writeError(request, response, HttpStatus.TOO_MANY_REQUESTS,
                    "Bạn đã vượt quá giới hạn request. Vui lòng thử lại sau.");
        }
    }

    private boolean isAllowedCorsPreflight(HttpServletRequest request) {
        if (!CorsUtils.isPreFlightRequest(request) || corsConfigurationSource == null) {
            return false;
        }
        HttpMethod requestedMethod;
        try {
            requestedMethod = HttpMethod.valueOf(request.getHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD));
        } catch (IllegalArgumentException | NullPointerException ex) {
            return false;
        }
        CorsConfiguration configuration = corsConfigurationSource.getCorsConfiguration(request);
        if (configuration == null
                || configuration.checkOrigin(request.getHeader(HttpHeaders.ORIGIN)) == null
                || configuration.checkHttpMethod(requestedMethod) == null) {
            return false;
        }

        String requestedHeaders = request.getHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS);
        List<String> headers = requestedHeaders == null || requestedHeaders.isBlank()
                ? List.of()
                : Arrays.stream(requestedHeaders.split(",")).map(String::trim).filter(value -> !value.isEmpty()).toList();
        return configuration.checkHeaders(headers) != null;
    }

    private static String clientIp(HttpServletRequest request) {
        // Lấy IP kết nối từ servlet. Tomcat chỉ ghi đè IP này khi cấu hình tin cậy proxy gửi header.
        String remoteAddress = request.getRemoteAddr();
        try {
            // Chuẩn hóa các cách viết tương đương của IPv6 và IPv4 ánh xạ trong IPv6, không tra DNS.
            return InetAddresses.toAddrString(InetAddresses.forString(remoteAddress));
        } catch (IllegalArgumentException ex) {
            return remoteAddress;
        }
    }

    // Khóa thao tác dọn, tạo và trừ token để tránh tạo hai bucket cho một cặp IP và nhóm.
    private synchronized ConsumptionProbe consume(BucketKey key) {
        // Dọn từ bucket lâu nhất và dừng ngay khi gặp bucket còn hoạt động.
        long now = timeMeter.currentTimeNanos();
        var entries = buckets.values().iterator();
        while (entries.hasNext() && now - entries.next().lastAccessNanos() >= IDLE_TIMEOUT_NANOS) {
            entries.remove();
        }

        ClientBucket client = buckets.get(key);
        if (client == null && buckets.size() >= maxBuckets) {
            // Trả 503 khi cần bucket mới mà bảng đã đầy. Bucket đang dùng giữ nguyên số token còn lại.
            return null;
        }
        int capacity = key.quota().capacity;
        // Nạp toàn bộ quota theo từng chu kỳ. Đồng hồ dùng chung để đo thời gian nạp và thời gian rảnh.
        Bucket bucket = client == null
                ? Bucket.builder().withCustomTimePrecision(timeMeter)
                        .addLimit(limit -> limit.capacity(capacity).refillIntervally(capacity, REFILL_PERIOD))
                        .build()
                : client.bucket();
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
        buckets.put(key, new ClientBucket(bucket, timeMeter.currentTimeNanos()));
        return probe;
    }

    private void writeError(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String message)
            throws IOException {
        // Response bị chặn trước CorsFilter, nên áp dụng lại cấu hình CORS của tuyến tại đây.
        errorCorsProcessor.processRequest(corsConfigurationSource.getCorsConfiguration(request), request, response);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        objectMapper.writeValue(response.getOutputStream(),
                new ErrorResponseDTO(status.name(), message, List.of(), LocalDateTime.now()));
    }

    private record ClientBucket(Bucket bucket, long lastAccessNanos) {
    }

    private record BucketKey(String ip, RateLimitPolicy.Quota quota) {
    }
}
