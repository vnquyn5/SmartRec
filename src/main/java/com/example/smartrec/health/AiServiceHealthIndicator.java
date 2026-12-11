package com.example.smartrec.health;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

/**
 * Kiểm tra AI Engine theo phản hồi của GET /health đã được backend xác minh.
 * Phản hồi không khớp cấu trúc đã biết sẽ không được suy diễn thành trạng thái UP.
 */
@Component("aiHealthIndicator")
public class AiServiceHealthIndicator implements HealthIndicator {

    // Hợp đồng giao tiếp (contract) đã xác minh: GET /health trả status=HEALTHY và service=smartrec-ai-engine.
    // Hợp đồng hiện tại không có trạng thái GPU; GPU được kiểm tra riêng và giữ UNKNOWN.
    private static final String EXPECTED_SERVICE = "smartrec-ai-engine";
    private static final String EXPECTED_STATUS = "HEALTHY";

    private final RestTemplate restTemplate;
    private final String healthPath;

    /**
     * Tạo HTTP client riêng cho kiểm tra tình trạng để thời gian chờ ngắn không làm thay đổi
     * thời gian chờ của các yêu cầu AI xử lý tác vụ vốn có thể chạy lâu hơn.
     */
    @Autowired
    public AiServiceHealthIndicator(
            RestTemplateBuilder builder,
            @Value("${smartrec.ai-engine.base-url:http://localhost:8000}") String baseUrl,
            @Value("${smartrec.ai-engine.health-path:/health}") String healthPath,
            @Value("${smartrec.ai-engine.health-connect-timeout:3000}") int connectTimeout,
            @Value("${smartrec.ai-engine.health-read-timeout:3000}") int readTimeout) {
        this(builder.rootUri(baseUrl)
                .setConnectTimeout(Duration.ofMillis(connectTimeout))
                .setReadTimeout(Duration.ofMillis(readTimeout))
                .build(), healthPath);
    }

    /** Giới hạn package-private để unit test có thể truyền HTTP client giả lập. */
    AiServiceHealthIndicator(RestTemplate restTemplate, String healthPath) {
        this.restTemplate = restTemplate;
        this.healthPath = healthPath;
    }

    @Override
    public Health health() {
        try {
            // Chỉ xác nhận UP khi HTTP thành công và cả hai trường khớp hợp đồng đã biết.
            ResponseEntity<Map> response = restTemplate.getForEntity(healthPath, Map.class);
            Map<?, ?> body = response.getBody();

            if (response.getStatusCode().is2xxSuccessful()
                    && body != null
                    && EXPECTED_STATUS.equals(body.get("status"))
                    && EXPECTED_SERVICE.equals(body.get("service"))) {
                return Health.up().build();
            }

            // HTTP có thể thành công nhưng phản hồi chưa đủ dữ liệu để kết luận trạng thái dịch vụ.
            return Health.unknown()
                    .withDetail("reason", "AI Service health response did not match its verified contract")
                    .build();
        } catch (ResourceAccessException | HttpStatusCodeException exception) {
            // Mất kết nối, quá thời gian chờ hoặc HTTP 4xx/5xx đều biểu thị AI Service chưa sẵn sàng.
            return Health.down()
                    .withDetail("reason", "AI Service did not return a successful health response")
                    .build();
        } catch (RestClientException exception) {
            // Lỗi đọc hoặc chuyển đổi phản hồi không được suy diễn thành UP hay DOWN.
            return Health.unknown()
                    .withDetail("reason", "AI Service health response could not be interpreted")
                    .build();
        }
    }
}
