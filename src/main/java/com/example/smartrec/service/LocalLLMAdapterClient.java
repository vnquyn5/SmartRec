package com.example.smartrec.service;

import java.net.URI;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonProcessingException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import com.example.smartrec.config.AIEngineConfig;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.InternalLLMContracts.GenerateRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.GenerateResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.PrepareRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.PrepareResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.ValidateRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.ValidateResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.ModelConfigReloadRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.ModelConfigReloadResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.PromptTestRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.PromptTestResponse;
import com.example.smartrec.model.dto.InternalLLMContracts.CustomTaskRequest;
import com.example.smartrec.model.dto.InternalLLMContracts.CustomTaskResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;


@Service
public class LocalLLMAdapterClient {
    private static final Pattern SAFE_ERROR_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,95}");

    private final AIEngineConfig config;
    private final RestTemplate aiEngineRestTemplate;
    private final ObjectMapper objectMapper;

    public LocalLLMAdapterClient(
            AIEngineConfig config,
            @Qualifier("aiEngineRestTemplate") RestTemplate aiEngineRestTemplate,
            ObjectMapper objectMapper) {
        this.config = config;
        this.aiEngineRestTemplate = aiEngineRestTemplate;
        this.objectMapper = objectMapper;
    }

    public PrepareResponse prepare(PrepareRequest request) {
        return post(config.getPreparePath(), request, PrepareResponse.class, false);
    }

    public GenerateResponse generate(GenerateRequest request) {
        return post(config.getGeneratePath(), request, GenerateResponse.class, true);
    }

    public ValidateResponse validateFallback(ValidateRequest request) {
        return post(config.getValidatePath(), request, ValidateResponse.class, false);
    }

    /** Called only by an authorized BE governance service once its authority contract exists. */
    public ModelConfigReloadResponse reloadModelConfiguration(ModelConfigReloadRequest request) {
        return post(config.getReloadPath(), request, ModelConfigReloadResponse.class, false);
    }

    public PromptTestResponse testPrompt(PromptTestRequest request) {
        return post(config.getPromptTestPath(), request, PromptTestResponse.class, false);
    }

    /** Executes a bounded user report/template task through the authenticated local inference route. */
    public CustomTaskResponse generateCustomTask(CustomTaskRequest request) {
        String path = config.getCustomTaskPath();
        if (path == null || path.isBlank()) {
            throw new BusinessException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_CUSTOM_TASK_NOT_CONFIGURED", "Internal custom AI task route is not configured");
        }
        return post(path, request, CustomTaskResponse.class, true);
    }

    private <T> T post(String path, Object body, Class<T> responseType, boolean inferenceRequest) {
        if (config.getBaseUrl() == null || config.getBaseUrl().isBlank()
                || config.getInternalToken() == null || config.getInternalToken().isBlank()
                || path == null || !path.startsWith("/")) {
            throw new BusinessException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_ENGINE_NOT_CONFIGURED", "Internal AI Engine configuration is incomplete");
        }

        URI baseUri;
        try {
            baseUri = URI.create(config.getBaseUrl().replaceAll("/+$", ""));
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_ENGINE_CONFIGURATION_INVALID", "Internal AI Engine URL is invalid");
        }
        if (!("http".equalsIgnoreCase(baseUri.getScheme()) || "https".equalsIgnoreCase(baseUri.getScheme()))
                || baseUri.getHost() == null || baseUri.getUserInfo() != null || baseUri.getQuery() != null
                || baseUri.getFragment() != null
                || (baseUri.getPath() != null && !baseUri.getPath().isEmpty() && !"/".equals(baseUri.getPath()))) {
            throw new BusinessException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_ENGINE_CONFIGURATION_INVALID", "Internal AI Engine URL is invalid");
        }

        URI uri;
        try {
            uri = URI.create(baseUri.toString() + path);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_ENGINE_CONFIGURATION_INVALID", "Internal AI Engine URL is invalid");
        }
        if (uri.getQuery() != null || uri.getFragment() != null) {
            throw new BusinessException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "AI_ENGINE_CONFIGURATION_INVALID", "Internal AI Engine URL is invalid");
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Internal-Token", config.getInternalToken());
        try {
            ResponseEntity<T> response = aiEngineRestTemplate.exchange(
                    uri, HttpMethod.POST, new HttpEntity<>(body, headers), responseType);
            if (response.getBody() == null) {
                throw new AdapterException("LOCAL_ADAPTER_INVALID_RESPONSE", false);
            }
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            String code = responseCode(ex);
            boolean modelOutputFailure = inferenceRequest && isGeneratedOutputFailure(code, ex);
            boolean eligible = inferenceRequest && (modelOutputFailure
                    || (hasStructuredErrorCode(ex) && isProviderFailureFallbackEligible(
                            code, ex.getStatusCode().value())));
            throw new AdapterException(code, eligible, modelOutputFailure, ex.getStatusCode().value(), ex);
        } catch (ResourceAccessException ex) {
            throw new AdapterException(
                    inferenceRequest ? "LOCAL_ADAPTER_UNAVAILABLE" : "AI_ENGINE_UNAVAILABLE",
                    inferenceRequest,
                    ex);
        } catch (RestClientException ex) {
            // Response extraction/decoding failures are ambiguous: the remote service
            // may have returned an unclassified security rejection. Do not send that
            // request to another provider based on a transport status alone.
            throw new AdapterException("LOCAL_ADAPTER_INVALID_RESPONSE", false, ex);
        }
    }

    private String responseCode(HttpStatusCodeException exception) {
        String structuredCode = structuredResponseCode(exception);
        if (structuredCode != null) {
            return structuredCode;
        }
        int status = exception.getStatusCode().value();
        return switch (status) {
            case 400 -> "AI_ENGINE_BAD_REQUEST";
            case 401, 403 -> "AI_ENGINE_UNAUTHORIZED";
            case 409 -> "AI_ENGINE_CONFLICT";
            case 422 -> "AI_ENGINE_VALIDATION_FAILED";
            case 502 -> "AI_ENGINE_BAD_GATEWAY";
            // A bare 503/504 cannot distinguish model unavailability from a
            // guardrail, auth, or other security failure.
            case 503, 504 -> "AI_ENGINE_UNCLASSIFIED_FAILURE";
            default -> "LOCAL_ADAPTER_REJECTED";
        };
    }

    private String structuredResponseCode(HttpStatusCodeException exception) {
        try {
            JsonNode body = objectMapper.readTree(exception.getResponseBodyAsString());
            JsonNode detail = body.path("detail");
            JsonNode code = detail.isObject() ? detail.path("code") : body.path("code");
            if ((!code.isTextual() || code.asText().isBlank()) && body.isObject()) {
                code = body.path("code");
            }
            if (code.isTextual() && SAFE_ERROR_CODE.matcher(code.asText()).matches()) {
                return code.asText();
            }
        } catch (JsonProcessingException ignored) {
            // Response bodies are untrusted. An unparseable body is not fallback approval.
        }
        return null;
    }

    private boolean hasStructuredErrorCode(HttpStatusCodeException exception) {
        return structuredResponseCode(exception) != null;
    }

    private boolean isProviderFailureFallbackEligible(String code, int status) {
        return switch (code) {
            case "LOCAL_MODEL_TIMEOUT", "LOCAL_MODEL_UNAVAILABLE" -> status == 503;
            case "LOCAL_MODEL_INVALID_RESPONSE", "LOCAL_MODEL_TRUNCATED" -> status == 502;
            default -> false;
        };
    }

    private boolean isGeneratedOutputFailure(String code, HttpStatusCodeException exception) {
        if (!("EVIDENCE_CONSISTENCY_ERROR".equals(code)
                || "SOURCE_REFERENCE_ERROR".equals(code)
                || "JSON_PARSE_ERROR".equals(code)
                || "SCHEMA_VALIDATION_ERROR".equals(code)
                || "LOCAL_MODEL_TIMEOUT".equals(code)
                || "LOCAL_MODEL_UNAVAILABLE".equals(code)
                || "LOCAL_MODEL_INVALID_RESPONSE".equals(code)
                || "LOCAL_MODEL_TRUNCATED".equals(code)
                || "LOCAL_MODEL_NOT_CONFIGURED".equals(code))
                || (exception.getStatusCode().value() != 502
                    && exception.getStatusCode().value() != 503)) {
            return false;
        }
        try {
            JsonNode detail = objectMapper.readTree(exception.getResponseBodyAsString()).path("detail");
            return "MODEL_OUTPUT".equals(detail.path("origin").asText());
        } catch (JsonProcessingException ignored) {
            return false;
        }
    }

    public static class AdapterException extends RuntimeException {
        private final String code;
        private final boolean fallbackEligible;
        private final boolean modelOutputValidationFailure;
        private final Integer upstreamStatus;

        public AdapterException(String code, boolean fallbackEligible) {
            this(code, fallbackEligible, false, null, null);
        }

        public AdapterException(String code, boolean fallbackEligible, Throwable cause) {
            this(code, fallbackEligible, false, null, cause);
        }

        public AdapterException(
                String code,
                boolean fallbackEligible,
                boolean modelOutputValidationFailure,
                Throwable cause) {
            this(code, fallbackEligible, modelOutputValidationFailure, null, cause);
        }

        public AdapterException(
                String code,
                boolean fallbackEligible,
                boolean modelOutputValidationFailure,
                Integer upstreamStatus,
                Throwable cause) {
            super(code, cause);
            this.code = code;
            this.fallbackEligible = fallbackEligible;
            this.modelOutputValidationFailure = modelOutputValidationFailure;
            this.upstreamStatus = upstreamStatus;
        }

        public String getCode() {
            return code;
        }

        public boolean isFallbackEligible() {
            return fallbackEligible;
        }

        public boolean isModelOutputValidationFailure() {
            return modelOutputValidationFailure;
        }

        public Integer getUpstreamStatus() {
            return upstreamStatus;
        }
    }
}
