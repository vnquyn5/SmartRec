package com.example.smartrec.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;

/** Bao phủ phản hồi đúng hợp đồng, phản hồi chưa rõ trạng thái và lỗi HTTP/kết nối. */
class AiServiceHealthIndicatorTest {

    @Test
    void reportsUpForTheVerifiedAiHealthResponse() {
        RestTemplate restTemplate = restTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(requestTo("http://ai-engine/health"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        // Dữ liệu mẫu theo hợp đồng đã kiểm tra từ AI Engine.
                        "{\"status\":\"HEALTHY\",\"service\":\"smartrec-ai-engine\"}",
                        MediaType.APPLICATION_JSON));

        var health = new AiServiceHealthIndicator(restTemplate, "/health").health();

        assertEquals(Status.UP, health.getStatus());
        server.verify();
    }

    @Test
    void reportsUnknownForAResponseOutsideTheVerifiedContract() {
        RestTemplate restTemplate = restTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(requestTo("http://ai-engine/health"))
                // Thiếu service nên backend không được tự coi đây là phản hồi hợp lệ.
                .andRespond(withSuccess("{\"status\":\"HEALTHY\"}", MediaType.APPLICATION_JSON));

        var health = new AiServiceHealthIndicator(restTemplate, "/health").health();

        assertEquals(Status.UNKNOWN, health.getStatus());
        server.verify();
    }

    @Test
    void reportsDownForAnHttpError() {
        RestTemplate restTemplate = restTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(requestTo("http://ai-engine/health"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        var health = new AiServiceHealthIndicator(restTemplate, "/health").health();

        assertEquals(Status.DOWN, health.getStatus());
        server.verify();
    }

    @Test
    void reportsDownForAConnectionOrReadTimeout() {
        RestTemplate restTemplate = mock(RestTemplate.class);
        when(restTemplate.getForEntity(eq("/health"), eq(Map.class)))
                .thenThrow(new ResourceAccessException("timeout"));

        var health = new AiServiceHealthIndicator(restTemplate, "/health").health();

        assertEquals(Status.DOWN, health.getStatus());
    }

    private RestTemplate restTemplate() {
        RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(
                new DefaultUriBuilderFactory("http://ai-engine"));
        return restTemplate;
    }
}
